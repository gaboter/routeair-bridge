// Userspace UAC1 driver for GuliKit Route Air (0d8c:0014) over Linux usbfs.
// Streams 44.1 kHz / 16-bit / stereo PCM to isochronous OUT endpoint 0x02.
#include <jni.h>
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <time.h>
#include <linux/usbdevice_fs.h>
#include <linux/usb/ch9.h>
#include <android/log.h>

#define TAG "RouteAirBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define RATE 44100
#define CH 2
#define BYTES_PER_FRAME 4
#define PKTS_PER_URB 4
#define NUM_URBS 5
#define MAX_PKT 200

static int g_fd = -1;
static int g_iface = 1, g_alt = 1, g_ep = 0x02;
static pthread_t g_thread;
static atomic_int g_running = 0;
static atomic_int g_tone = 0;
static atomic_int g_gain_q15 = 32768; // linear gain, Q15 (32768 = 0 dB)
static atomic_long g_urbs_done = 0, g_urb_errors = 0, g_underruns = 0, g_frames_sent = 0;
static atomic_int g_last_status = 0;
static double g_phase = 0;
static unsigned g_acc = 0; // fractional frames accumulator (tenths)

// ---- ring buffer (SPSC) of interleaved stereo int16 frames ----
#define RB_FRAMES (RATE)  // 1 second
static int16_t g_rb[RB_FRAMES * CH];
static atomic_uint g_rb_w = 0, g_rb_r = 0;
static atomic_int g_target_frames = RATE * 10 / 1000; // safety margin, adjustable from the UI

static unsigned rb_fill(void) { return atomic_load(&g_rb_w) - atomic_load(&g_rb_r); }

static void rb_write(const int16_t *src, unsigned frames) {
    unsigned w = atomic_load(&g_rb_w), r = atomic_load(&g_rb_r);
    unsigned space = RB_FRAMES - (w - r);
    if (frames > space) { // overflow: drop oldest
        atomic_store(&g_rb_r, r + (frames - space));
    }
    for (unsigned i = 0; i < frames; i++) {
        unsigned idx = (w + i) % RB_FRAMES;
        g_rb[idx * 2] = src[i * 2];
        g_rb[idx * 2 + 1] = src[i * 2 + 1];
    }
    atomic_store(&g_rb_w, w + frames);
}

// Latency control. Captured audio arrives in bursts (~21 ms), so the fill level saw-tooths.
// "target" is the safety margin kept at the bottom of that saw-tooth: once per second the lowest
// fill seen is compared with the target and any excess is dropped. After an underrun we wait
// (play silence) until the buffer is refilled to the target.
static int g_prefill = 1;
static unsigned g_minfill = 0xFFFFFFFF, g_calls = 0;

static void rb_read(int16_t *dst, unsigned frames) {
    unsigned r = atomic_load(&g_rb_r), w = atomic_load(&g_rb_w);
    unsigned fill = w - r;
    unsigned target = (unsigned)atomic_load(&g_target_frames);
    if (fill > RB_FRAMES / 2) { r = w - target; fill = target; } // hard cap
    if (g_prefill) {
        if (fill < target + frames) { memset(dst, 0, frames * BYTES_PER_FRAME); return; }
        g_prefill = 0; g_minfill = 0xFFFFFFFF; g_calls = 0;
    }
    if (fill < g_minfill) g_minfill = fill;
    if (++g_calls >= 250) { // ~1 s at 4 ms per URB
        unsigned margin = RATE * 2 / 1000;
        if (g_minfill > target + margin) {
            unsigned drop = g_minfill - target;
            if (drop > fill) drop = fill;
            r += drop; fill -= drop;
        }
        g_minfill = 0xFFFFFFFF; g_calls = 0;
    }
    unsigned n = frames < fill ? frames : fill;
    for (unsigned i = 0; i < n; i++) {
        unsigned idx = (r + i) % RB_FRAMES;
        dst[i * 2] = g_rb[idx * 2];
        dst[i * 2 + 1] = g_rb[idx * 2 + 1];
    }
    if (n < frames) {
        memset(dst + n * 2, 0, (frames - n) * BYTES_PER_FRAME);
        atomic_fetch_add(&g_underruns, 1);
        g_prefill = 1;
    }
    atomic_store(&g_rb_r, r + n);
}

// ---- URB management ----
struct urb_slot {
    struct usbdevfs_urb *urb;
    uint8_t *buf;
};
static struct urb_slot g_urbs[NUM_URBS];

static void fill_urb(struct urb_slot *s) {
    struct usbdevfs_urb *u = s->urb;
    int16_t *out = (int16_t *)s->buf;
    unsigned total_frames = 0;
    for (int p = 0; p < PKTS_PER_URB; p++) {
        g_acc += 441; // 44.1 frames per 1 ms frame, in tenths
        unsigned fr = g_acc / 10;
        g_acc %= 10;
        u->iso_frame_desc[p].length = fr * BYTES_PER_FRAME;
        u->iso_frame_desc[p].actual_length = 0;
        u->iso_frame_desc[p].status = 0;
        total_frames += fr;
    }
    if (atomic_load(&g_tone)) {
        for (unsigned i = 0; i < total_frames; i++) {
            int16_t v = (int16_t)(sin(g_phase) * 8000);
            g_phase += 2 * M_PI * 440.0 / RATE;
            if (g_phase > 2 * M_PI) g_phase -= 2 * M_PI;
            out[i * 2] = v; out[i * 2 + 1] = v;
        }
    } else {
        rb_read(out, total_frames);
    }
    int g = atomic_load(&g_gain_q15);
    if (g != 32768) {
        for (unsigned i = 0; i < total_frames * 2; i++) out[i] = (int16_t)(((int)out[i] * g) >> 15);
    }
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char)g_ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->buffer = s->buf;
    u->buffer_length = (int)(total_frames * BYTES_PER_FRAME);
    u->number_of_packets = PKTS_PER_URB;
    u->usercontext = s;
    u->status = 0;
    u->actual_length = 0;
    u->error_count = 0;
    u->start_frame = 0;
    atomic_fetch_add(&g_frames_sent, total_frames);
}

static int submit(struct urb_slot *s) {
    if (ioctl(g_fd, USBDEVFS_SUBMITURB, s->urb) < 0) {
        int e = errno;
        LOGE("SUBMITURB failed: errno=%d (%s)", e, strerror(e));
        return -e;
    }
    return 0;
}

static void *stream_thread(void *arg) {
    (void)arg;
    int consecutive_err = 0;
    for (int i = 0; i < NUM_URBS; i++) {
        fill_urb(&g_urbs[i]);
        int r = submit(&g_urbs[i]);
        if (r < 0) { atomic_store(&g_last_status, r); atomic_store(&g_running, 0); return NULL; }
    }
    LOGI("streaming started");
    while (atomic_load(&g_running)) {
        struct usbdevfs_urb *done = NULL;
        if (ioctl(g_fd, USBDEVFS_REAPURB, &done) < 0) {
            int e = errno;
            if (e == EINTR) continue;
            LOGE("REAPURB failed: errno=%d (%s)", e, strerror(e));
            atomic_store(&g_last_status, -e);
            break;
        }
        struct urb_slot *s = (struct urb_slot *)done->usercontext;
        atomic_fetch_add(&g_urbs_done, 1);
        if (done->status != 0) {
            atomic_fetch_add(&g_urb_errors, 1);
            atomic_store(&g_last_status, done->status);
            if (++consecutive_err < 5 || consecutive_err % 500 == 0)
                LOGE("URB status=%d (%s) err_count=%d", done->status, strerror(-done->status), done->error_count);
            if (done->status == -ENODEV || done->status == -ESHUTDOWN) break;
        } else {
            consecutive_err = 0;
        }
        if (!atomic_load(&g_running)) break;
        fill_urb(s);
        if (submit(s) < 0) break;
    }
    // discard outstanding URBs
    for (int i = 0; i < NUM_URBS; i++) ioctl(g_fd, USBDEVFS_DISCARDURB, g_urbs[i].urb);
    for (int i = 0; i < NUM_URBS; i++) {
        struct usbdevfs_urb *d = NULL;
        if (ioctl(g_fd, USBDEVFS_REAPURBNDELAY, &d) < 0) break;
    }
    atomic_store(&g_running, 0);
    LOGI("streaming stopped");
    return NULL;
}

static int ctrl(int reqtype, int req, int value, int index, uint8_t *data, int len) {
    struct usbdevfs_ctrltransfer ct = {
        .bRequestType = (uint8_t)reqtype, .bRequest = (uint8_t)req,
        .wValue = (uint16_t)value, .wIndex = (uint16_t)index,
        .wLength = (uint16_t)len, .timeout = 1000, .data = data };
    int r = ioctl(g_fd, USBDEVFS_CONTROL, &ct);
    return r < 0 ? -errno : r;
}

static void sleep_ms(int ms) { struct timespec t = { ms / 1000, (ms % 1000) * 1000000L }; nanosleep(&t, NULL); }

static char g_report[4096];
static void rep(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void rep(const char *fmt, ...) {
    char line[512];
    va_list ap; va_start(ap, fmt); vsnprintf(line, sizeof line, fmt, ap); va_end(ap);
    LOGI("%s", line);
    size_t l = strlen(g_report);
    snprintf(g_report + l, sizeof(g_report) - l, "%s\n", line);
}

// Try to switch the streaming interface to the audio alt setting, with several fallbacks.
static int set_alt(int attempt_mode) {
    struct usbdevfs_setinterface si = { .interface = (unsigned)g_iface, .altsetting = 0 };
    int r;
    if (attempt_mode >= 1) {
        r = ioctl(g_fd, USBDEVFS_SETINTERFACE, &si);
        rep("SETINTERFACE alt0: %s", r < 0 ? strerror(errno) : "ok");
        sleep_ms(20);
    }
    if (attempt_mode >= 2) {
        unsigned int ep = (unsigned)g_ep;
        r = ioctl(g_fd, USBDEVFS_CLEAR_HALT, &ep);
        rep("CLEAR_HALT ep 0x%02x: %s", g_ep, r < 0 ? strerror(errno) : "ok");
        sleep_ms(20);
    }
    si.altsetting = (unsigned)g_alt;
    r = ioctl(g_fd, USBDEVFS_SETINTERFACE, &si);
    if (r < 0) { int e = errno; rep("SETINTERFACE alt%d: FAILED errno=%d (%s)", g_alt, e, strerror(e)); return -e; }
    rep("SETINTERFACE alt%d: ok", g_alt);
    return 0;
}

JNIEXPORT jstring JNICALL
Java_dev_routeair_bridge_Native_open(JNIEnv *env, jclass cls, jint fd, jint iface, jint alt, jint ep) {
    (void)cls;
    g_report[0] = 0;
    g_fd = fd; g_iface = iface; g_alt = alt; g_ep = ep;

    // Probe: standard GET_STATUS and class GET_CUR mute on feature unit 5
    uint8_t buf[8] = {0};
    int r = ctrl(0x80, 0x00, 0, 0, buf, 2);
    rep("GET_STATUS(device): %s", r < 0 ? strerror(-r) : "ok");
    r = ctrl(0xA1, 0x81, 0x0100, 0x0500, buf, 1);
    rep("GET_CUR mute FU5: %s%s", r < 0 ? strerror(-r) : "ok, value=", r < 0 ? "" : (buf[0] ? "1" : "0"));
    r = ctrl(0xA1, 0x82, 0x0201, 0x0500, buf, 2);
    rep("GET_MIN volume FU5 ch1: %s", r < 0 ? strerror(-r) : "ok");

    // Claim the streaming interface (Java already detached the kernel driver with force=true).
    unsigned int ifn = (unsigned)iface;
    r = ioctl(g_fd, USBDEVFS_CLAIMINTERFACE, &ifn);
    rep("CLAIMINTERFACE %d: %s", iface, r < 0 ? strerror(errno) : "ok");

    int ok = -1;
    for (int mode = 0; mode <= 2 && ok != 0; mode++) {
        rep("-- set_alt attempt mode %d", mode);
        ok = set_alt(mode);
        if (ok != 0) sleep_ms(100);
    }
    if (ok != 0) {
        rep("Trying USB RESET then retry");
        r = ioctl(g_fd, USBDEVFS_RESET, 0);
        rep("RESET: %s", r < 0 ? strerror(errno) : "ok");
        sleep_ms(500);
        struct usbdevfs_ioctl dc = { .ifno = iface, .ioctl_code = USBDEVFS_DISCONNECT, .data = NULL };
        ioctl(g_fd, USBDEVFS_IOCTL, &dc);
        r = ioctl(g_fd, USBDEVFS_CLAIMINTERFACE, &ifn);
        rep("re-CLAIM: %s", r < 0 ? strerror(errno) : "ok");
        ok = set_alt(1);
    }
    rep(ok == 0 ? "READY" : "FAILED to enable streaming interface");
    return (*env)->NewStringUTF(env, g_report);
}

JNIEXPORT jint JNICALL
Java_dev_routeair_bridge_Native_start(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (atomic_load(&g_running)) return 0;
    size_t sz = sizeof(struct usbdevfs_urb) + PKTS_PER_URB * sizeof(struct usbdevfs_iso_packet_desc);
    for (int i = 0; i < NUM_URBS; i++) {
        if (!g_urbs[i].urb) {
            g_urbs[i].urb = calloc(1, sz);
            g_urbs[i].buf = calloc(1, PKTS_PER_URB * MAX_PKT);
        }
    }
    atomic_store(&g_rb_r, 0); atomic_store(&g_rb_w, 0);
    g_prefill = 1;
    atomic_store(&g_running, 1);
    atomic_store(&g_last_status, 0);
    pthread_create(&g_thread, NULL, stream_thread, NULL);
    return 0;
}

JNIEXPORT void JNICALL
Java_dev_routeair_bridge_Native_stop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (!atomic_load(&g_running)) return;
    atomic_store(&g_running, 0);
    pthread_join(g_thread, NULL);
    struct usbdevfs_setinterface si = { .interface = (unsigned)g_iface, .altsetting = 0 };
    ioctl(g_fd, USBDEVFS_SETINTERFACE, &si);
}

// Give the streaming interface back to the kernel's snd-usb-audio so Android's own audio path can use it.
JNIEXPORT jstring JNICALL
Java_dev_routeair_bridge_Native_release(JNIEnv *env, jclass cls) {
    (void)cls;
    g_report[0] = 0;
    if (atomic_load(&g_running)) { atomic_store(&g_running, 0); pthread_join(g_thread, NULL); }
    if (g_fd >= 0) {
        struct usbdevfs_setinterface si = { .interface = (unsigned)g_iface, .altsetting = 0 };
        int r = ioctl(g_fd, USBDEVFS_SETINTERFACE, &si);
        rep("SETINTERFACE alt0: %s", r < 0 ? strerror(errno) : "ok");
        unsigned int ifn = (unsigned)g_iface;
        r = ioctl(g_fd, USBDEVFS_RELEASEINTERFACE, &ifn);
        rep("RELEASEINTERFACE: %s", r < 0 ? strerror(errno) : "ok");
        struct usbdevfs_ioctl c = { .ifno = g_iface, .ioctl_code = USBDEVFS_CONNECT, .data = NULL };
        r = ioctl(g_fd, USBDEVFS_IOCTL, &c);
        rep("kernel driver reattach: %s", r < 0 ? strerror(errno) : "ok");
    }
    return (*env)->NewStringUTF(env, g_report);
}

JNIEXPORT void JNICALL
Java_dev_routeair_bridge_Native_write(JNIEnv *env, jclass cls, jshortArray data, jint frames) {
    (void)cls;
    jshort *p = (*env)->GetShortArrayElements(env, data, NULL);
    rb_write((const int16_t *)p, (unsigned)frames);
    (*env)->ReleaseShortArrayElements(env, data, p, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_dev_routeair_bridge_Native_setTone(JNIEnv *env, jclass cls, jboolean on) {
    (void)env; (void)cls; atomic_store(&g_tone, on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_dev_routeair_bridge_Native_setVolume(JNIEnv *env, jclass cls, jint pct) {
    (void)env; (void)cls;
    // Perceptual curve: 100 % = 0 dB, each 1 % = -0.5 dB, 0 % = mute.
    if (pct <= 0) { atomic_store(&g_gain_q15, 0); return; }
    if (pct > 100) pct = 100;
    double g = pow(10.0, (pct - 100) * 0.5 / 20.0);
    atomic_store(&g_gain_q15, (int)(g * 32768.0 + 0.5));
}

JNIEXPORT void JNICALL
Java_dev_routeair_bridge_Native_setLatencyMs(JNIEnv *env, jclass cls, jint ms) {
    (void)env; (void)cls; atomic_store(&g_target_frames, RATE * ms / 1000);
}

JNIEXPORT jstring JNICALL
Java_dev_routeair_bridge_Native_status(JNIEnv *env, jclass cls) {
    (void)cls;
    char s[256];
    snprintf(s, sizeof s, "running=%d urbs=%ld errors=%ld last=%d underruns=%ld buf=%ums target=%dms",
             atomic_load(&g_running), atomic_load(&g_urbs_done), atomic_load(&g_urb_errors),
             atomic_load(&g_last_status), atomic_load(&g_underruns), rb_fill() * 1000 / RATE,
             atomic_load(&g_target_frames) * 1000 / RATE);
    return (*env)->NewStringUTF(env, s);
}
