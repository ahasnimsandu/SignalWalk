package com.signalwalk.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * The last minute of signal, as a line.
 *
 * <p>A single number tells you where you are; a line tells you where you have
 * been, which is what a person walking a room actually needs. The trace scrolls
 * left as samples arrive, keeps a soft fill under it, and marks the best point
 * of the visible window with a quiet dot.
 *
 * <p>Samples are stored in a fixed ring, so memory is constant and no
 * allocation happens while drawing.
 */
public final class HistoryView extends View {

    private static final int CAP = 120;
    private static final float MIN_DB_SPAN = 8f;

    private final float[] values = new float[CAP];
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path area = new Path();

    private int head;
    private int count;
    private int accent = 0xFFFFFFFF;
    private Palette palette;
    private LinearGradient fillShader;
    private float density;

    public HistoryView(Context context) {
        this(context, null);
    }

    public HistoryView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(1.8f * density);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        fill.setStyle(Paint.Style.FILL);
        dot.setStyle(Paint.Style.FILL);
        palette = Palette.dark();
    }

    void setPalette(Palette palette) {
        this.palette = palette;
        fillShader = null;
        invalidate();
    }

    void setAccent(int color) {
        if (color == accent) return;
        accent = color;
        fillShader = null;
        invalidate();
    }

    /** Add one level. NaN is stored as a gap, so the line breaks rather than lies. */
    void push(float dbm) {
        values[head] = dbm;
        head = (head + 1) % CAP;
        if (count < CAP) count++;
        invalidate();
    }

    void clear() {
        head = 0;
        count = 0;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (count < 2) return;

        float w = getWidth();
        float h = getHeight();
        float padTop = 4f * density;
        float padBottom = 4f * density;
        if (w <= 4f || h <= 4f) return;

        float min = Float.POSITIVE_INFINITY;
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            float v = values[(head - count + i + CAP * 2) % CAP];
            if (Float.isNaN(v)) continue;
            if (v < min) min = v;
            if (v > max) max = v;
        }
        if (min == Float.POSITIVE_INFINITY) return;

        // Keep a small span so a flat line does not flatten against the edges.
        if (max - min < MIN_DB_SPAN) {
            float mid = (max + min) * 0.5f;
            max = mid + MIN_DB_SPAN * 0.5f;
            min = mid - MIN_DB_SPAN * 0.5f;
        }

        float usable = h - padTop - padBottom;
        float step = w / Math.max(1, CAP - 1);

        path.reset();
        area.reset();
        boolean started = false;
        float bestX = Float.NaN;
        float bestY = 0f;
        float bestV = Float.NEGATIVE_INFINITY;

        for (int i = 0; i < count; i++) {
            float v = values[(head - count + i + CAP * 2) % CAP];
            if (Float.isNaN(v)) {
                started = false;
                continue;
            }
            float x = w - (count - 1 - i) * step;
            float t = (v - min) / (max - min);
            float y = padTop + usable * (1f - t);

            if (!started) {
                path.moveTo(x, y);
                area.moveTo(x, h);
                area.lineTo(x, y);
                started = true;
            } else {
                path.lineTo(x, y);
                area.lineTo(x, y);
            }
            if (v > bestV) {
                bestV = v;
                bestX = x;
                bestY = y;
            }
        }
        area.lineTo(w, h);
        area.close();

        if (fillShader == null) {
            fillShader = new LinearGradient(0f, 0f, 0f, h,
                    Palette.alpha(accent, 44), Palette.alpha(accent, 0),
                    Shader.TileMode.CLAMP);
        }
        fill.setShader(fillShader);
        c.drawPath(area, fill);
        fill.setShader(null);

        line.setColor(Palette.alpha(accent, 225));
        c.drawPath(path, line);

        if (!Float.isNaN(bestX)) {
            dot.setColor(Palette.alpha(accent, 60));
            c.drawCircle(bestX, bestY, 5.2f * density, dot);
            dot.setColor(Palette.alpha(accent, 235));
            c.drawCircle(bestX, bestY, 2.1f * density, dot);
        }

        // Baseline hairline, so an empty stretch reads as zero, not as missing.
        if (palette != null) {
            dot.setColor(Palette.alpha(palette.hairline, 200));
            dot.setStyle(Paint.Style.FILL);
            c.drawRect(0f, h - 0.7f * density, w, h, dot);
        }
    }
}
