package com.signalwalk.app;

/**
 * Remembers the strongest signal seen at each compass heading, so the dial can
 * point at the direction that actually measured best instead of guessing.
 *
 * <p>Sixteen buckets cover the circle. Each bucket keeps a smoothed peak; the
 * best bearing is a power-weighted circular mean over the buckets within
 * {@link #WINDOW_DB} of the maximum, which keeps the needle from jumping
 * between bucket centres.
 */
final class DirectionSurvey {

    static final int BUCKETS = 16;
    private static final float WINDOW_DB = 6f;
    private static final int MIN_SAMPLES = 6;

    private final float[] peak = new float[BUCKETS];
    private final int[] hits = new int[BUCKETS];
    private int total;

    DirectionSurvey() {
        for (int i = 0; i < BUCKETS; i++) peak[i] = Float.NEGATIVE_INFINITY;
    }

    void observe(float headingDeg, float dbm) {
        if (Float.isNaN(headingDeg) || Float.isNaN(dbm)) return;
        int b = bucketOf(headingDeg);
        if (peak[b] == Float.NEGATIVE_INFINITY) {
            peak[b] = dbm;
        } else {
            peak[b] = peak[b] + (dbm - peak[b]) * 0.18f;
        }
        hits[b]++;
        total++;

        // Age the map slowly so a survey of the old spot stops dominating.
        if (total % 240 == 0) {
            for (int i = 0; i < BUCKETS; i++) {
                if (peak[i] != Float.NEGATIVE_INFINITY) peak[i] -= 1.5f;
            }
        }
    }

    boolean hasData() {
        return total >= MIN_SAMPLES;
    }

    int sampleCount() {
        return total;
    }

    float confidence() {
        if (!hasData()) return 0f;
        float max = Float.NEGATIVE_INFINITY;
        float min = Float.POSITIVE_INFINITY;
        for (int i = 0; i < BUCKETS; i++) {
            if (peak[i] == Float.NEGATIVE_INFINITY) continue;
            if (peak[i] > max) max = peak[i];
            if (peak[i] < min) min = peak[i];
        }
        if (min == Float.POSITIVE_INFINITY || max == Float.NEGATIVE_INFINITY) return 0f;
        float span = max - min;
        if (span > 12f) span = 12f;
        return span / 12f;
    }

    /** Absolute bearing with the strongest measured signal, or NaN. */
    float bestBearing() {
        if (!hasData()) return Float.NaN;

        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < BUCKETS; i++) {
            if (peak[i] > max) max = peak[i];
        }
        if (max == Float.NEGATIVE_INFINITY) return Float.NaN;

        double sx = 0.0;
        double sy = 0.0;
        for (int i = 0; i < BUCKETS; i++) {
            if (peak[i] == Float.NEGATIVE_INFINITY) continue;
            float below = max - peak[i];
            if (below > WINDOW_DB) continue;
            double weight = Math.pow(10.0, -below / 10.0) * (1.0 + hits[i] * 0.05);
            double angle = Math.toRadians(i * (360.0 / BUCKETS));
            sx += Math.cos(angle) * weight;
            sy += Math.sin(angle) * weight;
        }
        if (sx == 0.0 && sy == 0.0) return Float.NaN;

        double deg = Math.toDegrees(Math.atan2(sy, sx));
        return (float) ((deg + 360.0) % 360.0);
    }

    void reset() {
        for (int i = 0; i < BUCKETS; i++) {
            peak[i] = Float.NEGATIVE_INFINITY;
            hits[i] = 0;
        }
        total = 0;
    }

    private static int bucketOf(float deg) {
        float d = deg % 360f;
        if (d < 0f) d += 360f;
        int b = Math.round(d / (360f / BUCKETS)) % BUCKETS;
        if (b < 0) b += BUCKETS;
        return b;
    }
}
