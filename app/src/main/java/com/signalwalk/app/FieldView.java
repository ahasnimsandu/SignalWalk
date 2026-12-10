package com.signalwalk.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * The measured field, as a small polar chart.
 *
 * <p>One spoke per heading bucket: the further out the point, the stronger the
 * level measured while facing that way. North is up. A single sharp lobe means
 * one clear direction to walk; a near-circle means the room is flat and turning
 * gains nothing.
 *
 * <p>Only measured slices are drawn. Gaps between two measured headings are
 * filled by a straight interpolation, so the outline stays one closed shape
 * instead of jumping across the hole.
 */
public final class FieldView extends View {

    private static final int N = SignalMap.BUCKETS;
    private static final float MIN_SPAN_DB = 6f;

    private final float[] raw = new float[N];
    private final float[] target = new float[N];
    private final float[] shaped = new float[N];
    private final float[] shown = new float[N];
    private final boolean[] valid = new boolean[N];

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();

    private Palette palette = Palette.dark();
    private int accent = 0xFFFFFFFF;
    private float density;
    private long lastMs;
    private float reveal;
    private boolean hasAny;

    public FieldView(Context context) {
        this(context, null);
    }

    public FieldView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    void setPalette(Palette pal) {
        if (pal == null) return;
        palette = pal;
        invalidate();
    }

    void setAccent(int color) {
        if (color == accent) return;
        accent = color;
        invalidate();
    }

    /** Pull the current table out of the map and re-scale it. */
    void update(SignalMap map) {
        if (map == null) return;
        map.copySlices(raw);

        float min = Float.POSITIVE_INFINITY;
        float max = Float.NEGATIVE_INFINITY;
        boolean any = false;
        for (int i = 0; i < N; i++) {
            float v = raw[i];
            valid[i] = !Float.isNaN(v);
            if (!valid[i]) continue;
            any = true;
            if (v < min) min = v;
            if (v > max) max = v;
        }

        if (!any) {
            hasAny = false;
            postInvalidateOnAnimation();
            return;
        }
        hasAny = true;

        // A flat field still needs a visible ring, so keep a small span.
        if (max - min < MIN_SPAN_DB) {
            float mid = (max + min) * 0.5f;
            min = mid - MIN_SPAN_DB * 0.5f;
            max = mid + MIN_SPAN_DB * 0.5f;
        }

        for (int i = 0; i < N; i++) {
            if (!valid[i]) continue;
            float t = (raw[i] - min) / (max - min);
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            target[i] = t;
        }
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 8f || h <= 8f) return;

        long now = SystemClock.uptimeMillis();
        if (lastMs == 0L) lastMs = now;
        float dt = (now - lastMs) / 1000f;
        lastMs = now;
        if (dt < 0f) dt = 0f;
        if (dt > 0.05f) dt = 0.05f;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float R = Math.min(w, h) * 0.5f - 3f * density;
        if (R <= 4f) return;

        reveal += (1f - reveal) * (1f - (float) Math.exp(-6.0 * dt));
        boolean moving = reveal < 0.995f;

        // Grid: three faint rings, so a flat field still reads as a chart.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.8f * density);
        p.setColor(Palette.alpha(palette.hairline, 220));
        for (int i = 1; i <= 3; i++) {
            float r = R * (0.92f * i / 3f);
            c.drawCircle(cx, cy, r, p);
        }

        // North tick.
        p.setStrokeWidth(1.4f * density);
        p.setColor(Palette.alpha(palette.dim, 170));
        c.drawLine(cx, cy - R, cx, cy - R * 0.86f, p);

        if (!hasAny) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Palette.alpha(palette.dim, 120));
            c.drawCircle(cx, cy, 1.8f * density, p);
            return;
        }

        fillGaps();

        if (shapeReady()) {
            // Ease the outline so a new sample nudges it rather than snapping.
            // The view then sleeps once settled, so a still screen costs nothing.
            boolean settling = false;
            for (int i = 0; i < N; i++) {
                float d = shaped[i] - shown[i];
                shown[i] += d * (1f - (float) Math.exp(-6.0 * dt));
                if (Math.abs(d) > 0.002f) settling = true;
            }
            buildPath(cx, cy, R);
            if (settling) moving = true;

            p.setStyle(Paint.Style.FILL);
            p.setColor(Palette.alpha(accent, (int) (30 * reveal)));
            c.drawPath(shape, p);

            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.6f * density);
            p.setColor(Palette.alpha(accent, (int) (215 * reveal)));
            c.drawPath(shape, p);

            // The peak slice, with the same slow pulse as the dial.
            int peak = peakIndex();
            if (peak >= 0) {
                float a = (float) Math.toRadians(peak * (360.0 / N) - 90.0);
                float rr = R * 0.92f * shown[peak];
                float px = cx + (float) Math.cos(a) * rr;
                float py = cy + (float) Math.sin(a) * rr;
                p.setStyle(Paint.Style.FILL);
                p.setColor(Palette.alpha(accent, (int) (55 * reveal)));
                c.drawCircle(px, py, 5.2f * density, p);
                p.setColor(Palette.alpha(accent, (int) (235 * reveal)));
                c.drawCircle(px, py, 2.2f * density, p);
            }
        }

        if (moving) postInvalidateOnAnimation();
    }

    /** Straight-line fill across unmeasured slices, so the outline closes. */
    private void fillGaps() {
        int first = -1;
        for (int i = 0; i < N; i++) {
            if (valid[i]) {
                first = i;
                break;
            }
        }
        for (int i = 0; i < N; i++) {
            if (valid[i]) {
                shaped[i] = target[i];
                continue;
            }
            int prev = -1;
            int next = -1;
            for (int k = 1; k <= N; k++) {
                int j = (i - k + N * 2) % N;
                if (valid[j]) {
                    prev = j;
                    break;
                }
            }
            for (int k = 1; k <= N; k++) {
                int j = (i + k) % N;
                if (valid[j]) {
                    next = j;
                    break;
                }
            }
            if (prev < 0 || next < 0 || first < 0) {
                shaped[i] = first < 0 ? 0.4f : target[first];
                continue;
            }
            int back = (i - prev + N) % N;
            int ahead = (next - i + N) % N;
            float f = back / (float) Math.max(1, back + ahead);
            shaped[i] = target[prev] + (target[next] - target[prev]) * f;
        }
    }

    private int peakIndex() {
        int best = -1;
        float value = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < N; i++) {
            if (!valid[i]) continue;
            if (target[i] > value) {
                value = target[i];
                best = i;
            }
        }
        return best;
    }

    private boolean shapeReady() {
        int n = 0;
        for (int i = 0; i < N; i++) {
            if (valid[i]) n++;
        }
        return n >= 3;
    }

    private void buildPath(float cx, float cy, float R) {
        shape.reset();
        float base = 0.14f;
        float span = 0.78f;
        for (int i = 0; i <= N; i++) {
            int k = i % N;
            float a = (float) Math.toRadians(k * (360.0 / N) - 90.0);
            float rr = R * (base + span * shown[k]) * reveal;
            float x = cx + (float) Math.cos(a) * rr;
            float y = cy + (float) Math.sin(a) * rr;
            if (i == 0) shape.moveTo(x, y);
            else shape.lineTo(x, y);
        }
        shape.close();
    }
}
