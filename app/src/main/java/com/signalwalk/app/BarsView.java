package com.signalwalk.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Five-slot signal meter.
 *
 * <p>Each slot owns a spring, so a jump from one bar to five sends the slots up
 * in a quick cascade and a drop collapses from the top down instead of the whole
 * meter jumping at once. The leading slot keeps a bright cap and a held peak
 * line that sinks back after a beat, which reads as "this was the highest we
 * saw" rather than a static bar chart.
 */
public final class BarsView extends View {

    private static final int COUNT = 5;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Spring[] slots = new Spring[COUNT];

    private float levelTarget;
    private float density;
    private long lastMs;

    private int accentTarget = 0xFFFFFFFF;
    private int accentNow = 0xFFFFFFFF;

    private float peak = -1f;
    private long peakAt;
    private float energy;
    private Palette palette = Palette.dark();

    public BarsView(Context context) {
        this(context, null);
    }

    public BarsView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < COUNT; i++) {
            // Later slots are a touch stiffer so the cascade resolves together.
            slots[i] = new Spring(11.5f + i * 1.6f, 0.74f);
            slots[i].snap(0f);
        }
    }

    public void setLevel(float level) {
        if (level < 0f) level = 0f;
        if (level > COUNT) level = COUNT;
        if (Math.abs(level - levelTarget) > 0.001f) {
            if (level > levelTarget) energy = 1f;
            levelTarget = level;
            for (int i = 0; i < COUNT; i++) {
                float target = levelTarget - i;
                if (target < 0f) target = 0f;
                if (target > 1f) target = 1f;
                slots[i].target = target;
            }
            if (level > peak) {
                peak = level;
                peakAt = SystemClock.uptimeMillis();
            }
            postInvalidateOnAnimation();
        }
    }

    void setPalette(Palette pal) {
        if (pal == null) return;
        palette = pal;
        postInvalidateOnAnimation();
    }

    public void setAccent(int color) {
        if (color != accentTarget) {
            accentTarget = color;
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        if (lastMs == 0L) lastMs = now;
        float dt = (now - lastMs) / 1000f;
        lastMs = now;
        if (dt < 0f) dt = 0f;
        if (dt > 0.05f) dt = 0.05f;

        accentNow = blend(accentNow, accentTarget, 1f - (float) Math.exp(-9.0 * dt));
        energy *= (float) Math.exp(-4.2 * dt);

        boolean moving = false;
        for (int i = 0; i < COUNT; i++) {
            slots[i].step(dt);
            if (slots[i].isMoving(0.0015f)) moving = true;
        }

        // Held peak sinks slowly once it has been read.
        if (peak > levelTarget + 0.05f && now - peakAt > 700) {
            peak -= dt * 1.6f;
            if (peak < 0f) peak = 0f;
            moving = true;
        }

        float gap = 5f * density;
        float w = (getWidth() - gap * (COUNT - 1)) / COUNT;
        float h = getHeight();
        float radius = 2.5f * density;

        p.setStyle(Paint.Style.FILL);

        for (int i = 0; i < COUNT; i++) {
            float left = i * (w + gap);
            float slot = h * (0.40f + 0.60f * (i / (float) (COUNT - 1)));
            float top = h - slot;

            p.setColor(Palette.alpha(palette.dark ? 0xFFFFFFFF : 0xFF10131A, 22));
            r.set(left, top, left + w, h);
            c.drawRoundRect(r, radius, radius, p);

            float frac = slots[i].pos;
            if (frac <= 0.004f) continue;
            if (frac > 1f) frac = 1f;

            float fh = slot * frac;

            // soft body
            p.setColor(withAlpha(accentNow, 235));
            r.set(left, h - fh, left + w, h);
            c.drawRoundRect(r, radius, radius, p);

            // light leak above the leading edge, brighter right after a rise
            if (i == COUNT - 1 || slots[i + 1].pos < 0.02f) {
                int leak = (int) (34 + 70 * energy);
                p.setColor(withAlpha(accentNow, leak));
                r.set(left + w * 0.10f, h - fh - 5f * density, left + w * 0.90f, h - fh);
                c.drawRoundRect(r, radius, radius, p);

                p.setColor(0x8CFFFFFF);
                r.set(left + w * 0.18f, h - fh, left + w * 0.82f, h - fh + 1.6f * density);
                c.drawRoundRect(r, radius, radius, p);
            }
        }

        // held peak line
        if (peak > 0.05f) {
            float index = peak - 1f;
            if (index < 0f) index = 0f;
            if (index > COUNT - 1f) index = COUNT - 1f;
            int slotIndex = (int) index;
            float local = index - slotIndex;
            if (local <= 0.001f) local = 1f; // sits on top of the previous slot
            float slot = h * (0.40f + 0.60f * (slotIndex / (float) (COUNT - 1)));
            float y = h - slot * local;
            if (y < 0f) y = 0f;
            float left = slotIndex * (w + gap);
            p.setColor(withAlpha(palette.dark ? 0xFFFFFFFF : 0xFF10131A, 46));
            r.set(left, y, left + w, y + 1.2f * density);
            c.drawRoundRect(r, radius, radius, p);
        }

        if (moving) postInvalidateOnAnimation();
    }

    private static int withAlpha(int color, int alpha) {
        if (alpha < 0) alpha = 0;
        if (alpha > 255) alpha = 255;
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private static int blend(int a, int b, float t) {
        if (t <= 0f) return a;
        if (t >= 1f) return b;
        int aa = (a >>> 24) & 0xFF;
        int ar = (a >> 16) & 0xFF;
        int ag = (a >> 8) & 0xFF;
        int ab = a & 0xFF;
        int ba = (b >>> 24) & 0xFF;
        int br = (b >> 16) & 0xFF;
        int bg = (b >> 8) & 0xFF;
        int bb = b & 0xFF;
        return ((int) (aa + (ba - aa) * t) << 24)
                | ((int) (ar + (br - ar) * t) << 16)
                | ((int) (ag + (bg - ag) * t) << 8)
                | (int) (ab + (bb - ab) * t);
    }
}
