package com.signalwalk.app;

import android.location.Location;

/**
 * Turns a walk into a direction to the transmitter.
 *
 * <p>A phone has one antenna and no bearing to the tower, so the only honest way
 * to find one is to measure: stand still, turn, and record the level at every
 * heading. That is what this class stores — a ring of 24 headings, each holding
 * a smoothed peak of the level seen there, with a slow decay so a reading from
 * two minutes ago stops steering the needle today.
 *
 * <p>From that table it answers four questions:
 * <ul>
 *   <li>which way is the strongest heading (a power-weighted circular mean over
 *       the buckets near the peak, so the answer does not snap to 15° steps);</li>
 *   <li>how sure that answer is (how deep the dip is elsewhere);</li>
 *   <li>how much a walk is worth at all (the spread of the whole table);</li>
 *   <li>where the best measured spot was, when the phone has a position, so a
 *       long walk can be guided back to it.</li>
 * </ul>
 *
 * <p>When the phone changes serving cell the field changes with it, so the
 * owner resets the map; averaging two towers would point at neither.
 */
final class SignalMap {

    static final int BUCKETS = 24;
    private static final float WINDOW_DB = 5f;
    private static final int MIN_SAMPLES = 8;
    private static final float FORGET_DB = 0.04f;
    private static final int FORGET_EVERY = 90;
    private static final float SPOT_MIN_MOVE_M = 6f;

    private final float[] peak = new float[BUCKETS];
    private final int[] hits = new int[BUCKETS];
    private int total;

    private double spotLat = Double.NaN;
    private double spotLon = Double.NaN;
    private float spotDbm = Float.NEGATIVE_INFINITY;
    private long spotAt;

    private final float[] distanceOut = new float[2];

    SignalMap() {
        reset();
    }

    void reset() {
        for (int i = 0; i < BUCKETS; i++) {
            peak[i] = Float.NEGATIVE_INFINITY;
            hits[i] = 0;
        }
        total = 0;
        spotLat = Double.NaN;
        spotLon = Double.NaN;
        spotDbm = Float.NEGATIVE_INFINITY;
        spotAt = 0L;
    }

    /**
     * Add one sample.
     *
     * @param lat latitude in degrees, or NaN when there is no fix
     * @param lon longitude in degrees, or NaN when there is no fix
     */
    void observe(float headingDeg, float dbm, double lat, double lon, long nowMs) {
        if (Float.isNaN(headingDeg) || Float.isNaN(dbm)) return;

        int b = bucketOf(headingDeg);
        if (peak[b] == Float.NEGATIVE_INFINITY) {
            peak[b] = dbm;
        } else {
            peak[b] = peak[b] + (dbm - peak[b]) * 0.20f;
        }
        hits[b]++;
        total++;

        // A slow decay keeps an old part of the turn from outvoting the new one.
        if (total % FORGET_EVERY == 0) {
            for (int i = 0; i < BUCKETS; i++) {
                if (peak[i] != Float.NEGATIVE_INFINITY) peak[i] -= FORGET_DB;
            }
        }

        noteSpot(dbm, lat, lon, nowMs);
    }

    private void noteSpot(float dbm, double lat, double lon, long nowMs) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) return;
        if (Math.abs(lat) < 0.0001 && Math.abs(lon) < 0.0001) return;

        if (spotAt == 0L) {
            spotLat = lat;
            spotLon = lon;
            spotDbm = dbm;
            spotAt = nowMs;
            return;
        }
        // Only a stronger reading, or a point within 1.5 dB of the best, counts;
        // otherwise a good spot would be overwritten by every later weak sample
        // as the user walks away.
        if (dbm < spotDbm - 1.5f) return;
        Location.distanceBetween(spotLat, spotLon, lat, lon, distanceOut);
        if (distanceOut[0] < SPOT_MIN_MOVE_M && dbm <= spotDbm) return;

        spotLat = lat;
        spotLon = lon;
        spotDbm = dbm;
        spotAt = nowMs;
    }

    // ------------------------------------------------------------ answers

    /** Enough of the circle has been measured to give an answer. */
    boolean hasData() {
        return total >= MIN_SAMPLES;
    }

    int sampleCount() {
        return total;
    }

    /**
     * Difference between the best and the worst heading, in dB, from the
     * decayed table. Measured per heading, so one spike does not define it.
     */
    float spread() {
        if (!hasData()) return 0f;
        float max = Float.NEGATIVE_INFINITY;
        float min = Float.POSITIVE_INFINITY;
        for (int i = 0; i < BUCKETS; i++) {
            if (peak[i] == Float.NEGATIVE_INFINITY) continue;
            if (peak[i] > max) max = peak[i];
            if (peak[i] < min) min = peak[i];
        }
        if (max == Float.NEGATIVE_INFINITY || min == Float.POSITIVE_INFINITY) return 0f;
        return max - min;
    }

    /** Copy the peak of each heading out for drawing; NaN where unmeasured. */
    void copySlices(float[] out) {
        if (out == null) return;
        int n = Math.min(out.length, BUCKETS);
        for (int i = 0; i < n; i++) out[i] = peak[i];
    }

    /** 0..1, from how far below the peak the rest of the circle sits. */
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

    /** Absolute bearing with the strongest measured level, or NaN. */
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
            double weight = Math.pow(10.0, -below / 10.0) * (1.0 + hits[i] * 0.04);
            double angle = Math.toRadians(i * (360.0 / BUCKETS));
            sx += Math.cos(angle) * weight;
            sy += Math.sin(angle) * weight;
        }
        if (sx == 0.0 && sy == 0.0) return Float.NaN;

        double deg = Math.toDegrees(Math.atan2(sy, sx));
        return (float) ((deg + 360.0) % 360.0);
    }

    // ------------------------------------------------------------ best spot

    boolean hasSpot() {
        return spotAt > 0L && !Double.isNaN(spotLat);
    }

    long spotAgeMs(long nowMs) {
        return spotAt == 0L ? -1L : nowMs - spotAt;
    }

    /** Metres to the best measured spot, or NaN. */
    float spotDistance(float lat, float lon) {
        if (!hasSpot() || Float.isNaN(lat) || Float.isNaN(lon)) return Float.NaN;
        Location.distanceBetween(lat, lon, spotLat, spotLon, distanceOut);
        return distanceOut[0];
    }

    /** Absolute bearing to the best measured spot, or NaN. */
    float spotBearing(float lat, float lon) {
        if (!hasSpot() || Float.isNaN(lat) || Float.isNaN(lon)) return Float.NaN;
        Location.distanceBetween(lat, lon, spotLat, spotLon, distanceOut);
        return (distanceOut[1] + 360f) % 360f;
    }

    // ------------------------------------------------------------ helpers

    private static int bucketOf(float deg) {
        float d = deg % 360f;
        if (d < 0f) d += 360f;
        int b = Math.round(d / (360f / BUCKETS)) % BUCKETS;
        if (b < 0) b += BUCKETS;
        return b;
    }
}
