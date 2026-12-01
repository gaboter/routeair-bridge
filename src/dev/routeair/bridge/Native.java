package dev.routeair.bridge;

final class Native {
    static { System.loadLibrary("bridge"); }
    static native String open(int fd, int iface, int alt, int ep);
    static native int start();
    static native void stop();
    static native String release();
    static native void write(short[] data, int frames);
    static native void setTone(boolean on);
    static native void setVolume(int pct);
    static native void setLatencyMs(int ms);
    static native String status();
}
