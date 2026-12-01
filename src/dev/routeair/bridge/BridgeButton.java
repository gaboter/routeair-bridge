package dev.routeair.bridge;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Big round button: tablet → headphones. Idle it is calm and grey; while bridging, sound
 * "packets" flow along the arrow and soft rings pulse out of the headphones.
 */
public class BridgeButton extends View {
    static final int ACCENT = 0xFF1DB9A0;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();
    private boolean on, enabledLook = true;
    private float t;          // animation phase 0..1
    private float blend;      // 0 = idle look, 1 = active look
    private final ValueAnimator loop = ValueAnimator.ofFloat(0f, 1f);
    private ValueAnimator blendAnim;

    public BridgeButton(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        ring.setStyle(Paint.Style.STROKE);
        loop.setDuration(1600);
        loop.setRepeatCount(ValueAnimator.INFINITE);
        loop.setInterpolator(new LinearInterpolator());
        loop.addUpdateListener(a -> { t = (float) a.getAnimatedValue(); invalidate(); });
        setClickable(true);
        setFocusable(true);
        setContentDescription("Перенести звук планшета в наушники");
    }

    void setActive(boolean active) {
        if (active == on) return;
        on = active;
        if (blendAnim != null) blendAnim.cancel();
        blendAnim = ValueAnimator.ofFloat(blend, on ? 1f : 0f);
        blendAnim.setDuration(350);
        blendAnim.addUpdateListener(a -> { blend = (float) a.getAnimatedValue(); invalidate(); });
        blendAnim.start();
        if (on) { if (!loop.isStarted()) loop.start(); } else loop.cancel();
        setContentDescription(on ? "Остановить перенос звука" : "Перенести звук планшета в наушники");
    }

    void setAvailable(boolean available) { enabledLook = available; setEnabled(available); invalidate(); }

    @Override protected void onMeasure(int w, int h) {
        int size = Math.min(MeasureSpec.getSize(w), MeasureSpec.getSize(h));
        if (MeasureSpec.getMode(h) == MeasureSpec.UNSPECIFIED) size = MeasureSpec.getSize(w);
        setMeasuredDimension(size, size);
    }

    @Override protected void onDetachedFromWindow() { loop.cancel(); super.onDetachedFromWindow(); }

    private static int mix(int a, int b, float f) {
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255, aa = a >>> 24;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255, ba = b >>> 24;
        return ((int) (aa + (ba - aa) * f) << 24) | ((int) (ar + (br - ar) * f) << 16)
                | ((int) (ag + (bg - ag) * f) << 8) | (int) (ab + (bb - ab) * f);
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), cx = w / 2f, cy = w / 2f, R = w * 0.40f;
        float u = w / 100f; // drawing unit

        // pulse rings around the disc while active
        if (blend > 0f) {
            for (int i = 0; i < 2; i++) {
                float p = (t + i * 0.5f) % 1f;
                ring.setStrokeWidth(u * 0.8f);
                ring.setColor((ACCENT & 0x00FFFFFF) | ((int) (90 * (1 - p) * blend) << 24));
                c.drawCircle(cx, cy, R + p * u * 9, ring);
            }
        }

        // disc
        int disc = mix(0xFF2B2F36, 0xFF143F39, blend);
        if (!enabledLook) disc = 0xFF24272C;
        fill.setColor(disc);
        c.drawCircle(cx, cy, R, fill);
        stroke.setStrokeWidth(u * 0.6f);
        stroke.setColor(mix(0xFF3A3F47, ACCENT, blend));
        c.drawCircle(cx, cy, R, stroke);

        int ink = enabledLook ? mix(0xFFB7BDC6, 0xFFFFFFFF, blend) : 0xFF5C626B;
        int accent = enabledLook ? mix(0xFF8A9099, ACCENT, blend) : 0xFF5C626B;

        // tablet (left)
        float tx = cx - u * 20, ty = cy;
        stroke.setStrokeWidth(u * 2.2f);
        stroke.setColor(ink);
        r.set(tx - u * 8, ty - u * 11, tx + u * 8, ty + u * 11);
        c.drawRoundRect(r, u * 2.5f, u * 2.5f, stroke);
        fill.setColor(ink);
        c.drawCircle(tx, ty + u * 8, u * 1.0f, fill);

        // headphones (right)
        float hx = cx + u * 20, hy = cy + u * 2;
        path.reset();
        r.set(hx - u * 10, hy - u * 12, hx + u * 10, hy + u * 8);
        path.addArc(r, 180, 180);
        c.drawPath(path, stroke);
        r.set(hx - u * 11.5f, hy - u * 1, hx - u * 6.5f, hy + u * 9);
        c.drawRoundRect(r, u * 2, u * 2, fill);
        r.set(hx + u * 6.5f, hy - u * 1, hx + u * 11.5f, hy + u * 9);
        c.drawRoundRect(r, u * 2, u * 2, fill);

        // arrow (middle)
        float ax0 = cx - u * 8, ax1 = cx + u * 6, ay = cy;
        stroke.setColor(accent);
        stroke.setStrokeWidth(u * 2f);
        if (blend < 1f) {
            stroke.setAlpha((int) (255 * (1 - blend)));
            c.drawLine(ax0, ay, ax1, ay, stroke);
            stroke.setAlpha(255);
        }
        path.reset();
        path.moveTo(ax1 - u * 3.5f, ay - u * 3.5f);
        path.lineTo(ax1, ay);
        path.lineTo(ax1 - u * 3.5f, ay + u * 3.5f);
        c.drawPath(path, stroke);

        // flowing sound packets along the arrow while active
        if (blend > 0f) {
            for (int i = 0; i < 3; i++) {
                float p = (t + i / 3f) % 1f;
                float x = ax0 + (ax1 - u * 2 - ax0) * p;
                float a = (float) Math.sin(Math.PI * p);
                fill.setColor((ACCENT & 0x00FFFFFF) | ((int) (255 * a * blend) << 24));
                c.drawCircle(x, ay, u * (1.2f + a * 0.6f), fill);
            }
            // sound waves next to the headphones
            for (int i = 0; i < 2; i++) {
                float p = (t * 2 + i * 0.5f) % 1f;
                ring.setStrokeWidth(u * 1.2f);
                ring.setColor((ACCENT & 0x00FFFFFF) | ((int) (200 * (1 - p) * blend) << 24));
                float rad = u * (13 + p * 5);
                r.set(hx - rad, hy - rad + u * 2, hx + rad, hy + rad + u * 2);
                c.drawArc(r, -30, 60, false, ring);
            }
        }
        fill.setAlpha(255);
    }
}
