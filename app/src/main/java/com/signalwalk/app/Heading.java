package com.signalwalk.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Compass heading, from the strongest source the phone offers.
 *
 * <p>Order of preference:
 * <ol>
 *   <li>the fused rotation vector, which is already sensor-fused and is the
 *       only source that stays steady in a hand-held phone;</li>
 *   <li>an accelerometer plus magnetometer rotation matrix, for phones with no
 *       rotation vector;</li>
 *   <li>the legacy orientation sensor, as a last resort.</li>
 * </ol>
 *
 * <p>GNSS course-over-ground is used only while the user is moving fast enough
 * to have a course at all. Nothing runs until {@link #start()}, and {@link
 * #stop()} releases both the sensors and the location updates.
 */
public final class Heading {
    private static final String TAG = "Heading";

    /** A fix must be this fast (m/s) before its course counts as a heading. */
    private static final float GPS_MIN_SPEED = 1.2f;

    private final Context ctx;
    private final SensorManager sm;

    private final AtomicReference<Float> bearing = new AtomicReference<>(Float.NaN);
    private final AtomicReference<Float> accuracy = new AtomicReference<>(Float.NaN);
    private final AtomicReference<String> source = new AtomicReference<>("none");

    private final float[] rotMatrix = new float[9];
    private final float[] orientation = new float[3];
    private final float[] gravity = new float[3];
    private final float[] geomag = new float[3];

    private boolean haveGravity;
    private boolean haveGeomag;
    private boolean useRotationVector;
    private boolean started;

    private LocationProvider loc;

    private final SensorEventListener listener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            if (e == null || e.sensor == null || e.values == null) return;
            int type = e.sensor.getType();

            if (type == Sensor.TYPE_ROTATION_VECTOR) {
                try {
                    SensorManager.getRotationMatrixFromVector(rotMatrix, e.values);
                    SensorManager.getOrientation(rotMatrix, orientation);
                    setBearing(radToDeg(orientation[0]), "compass");
                } catch (Throwable t) {
                    Log.w(TAG, "rotation vector failed", t);
                }
                return;
            }

            if (type == Sensor.TYPE_ACCELEROMETER) {
                // Low-pass, so a bump or a shake does not swing the needle.
                for (int i = 0; i < 3; i++) {
                    gravity[i] = gravity[i] * 0.82f + e.values[i] * 0.18f;
                }
                haveGravity = true;
                fuseVectors();
                return;
            }

            if (type == Sensor.TYPE_MAGNETIC_FIELD) {
                for (int i = 0; i < 3; i++) {
                    geomag[i] = geomag[i] * 0.72f + e.values[i] * 0.28f;
                }
                haveGeomag = true;
                fuseVectors();
                return;
            }

            if (type == Sensor.TYPE_ORIENTATION) {
                // Deprecated, but the only source left on some old phones.
                setBearing(e.values[0], "orientation");
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int value) {
            if (sensor == null) return;
            switch (value) {
                case SensorManager.SENSOR_STATUS_ACCURACY_HIGH:
                    accuracy.set(5f);
                    break;
                case SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM:
                    accuracy.set(12f);
                    break;
                case SensorManager.SENSOR_STATUS_ACCURACY_LOW:
                    accuracy.set(25f);
                    break;
                case SensorManager.SENSOR_STATUS_UNRELIABLE:
                    accuracy.set(Float.NaN);
                    break;
                default:
                    break;
            }
        }
    };

    public Heading(Context ctx) {
        this.ctx = ctx;
        SensorManager manager = null;
        try {
            manager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "no sensor service", t);
        }
        this.sm = manager;
    }

    // ------------------------------------------------------------ state

    public float bearingDeg() {
        Float b = bearing.get();
        if (b == null || b.isNaN()) return Float.NaN;
        float v = b % 360f;
        if (v < 0f) v += 360f;
        return v;
    }

    public float accuracyDeg() {
        Float a = accuracy.get();
        return a == null ? Float.NaN : a;
    }

    public String source() {
        return source.get();
    }

    public boolean available() {
        return !Float.isNaN(bearingDeg());
    }

    /** Best position seen since start(), or null without permission or a fix. */
    public android.location.Location lastLocation() {
        return loc == null ? null : loc.getBest();
    }

    // ------------------------------------------------------------ lifecycle

    /** Register the best available sensors and start location updates. */
    public void start() {
        if (started) return;
        started = true;

        if (sm != null) {
            Sensor rv = null;
            try {
                rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            } catch (Throwable t) {
                Log.w(TAG, "rotation sensor lookup failed", t);
            }
            if (rv != null) {
                try {
                    useRotationVector = sm.registerListener(listener, rv,
                            SensorManager.SENSOR_DELAY_GAME);
                } catch (Throwable t) {
                    useRotationVector = false;
                }
            }
            if (!useRotationVector) {
                Sensor accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                Sensor mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
                if (accel != null) {
                    sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_GAME);
                }
                if (mag != null) {
                    sm.registerListener(listener, mag, SensorManager.SENSOR_DELAY_GAME);
                }
                if (accel == null || mag == null) {
                    Sensor orient = sm.getDefaultSensor(Sensor.TYPE_ORIENTATION);
                    if (orient != null) {
                        sm.registerListener(listener, orient, SensorManager.SENSOR_DELAY_GAME);
                    }
                }
            }
        }

        if (loc == null) {
            loc = new LocationProvider(ctx);
            loc.setListener(new LocationProvider.Listener() {
                @Override
                public void onBearing(float bearingDeg, float speedMs) {
                    if (Float.isNaN(bearingDeg)) return;
                    if (speedMs < GPS_MIN_SPEED) return; // a still fix has no course
                    // GPS leads only when the compass is missing or unsure.
                    if (Float.isNaN(Heading.this.bearingDeg())
                            || Float.isNaN(accuracyDeg())
                            || accuracyDeg() > 30f) {
                        setBearing(bearingDeg, "gps");
                    }
                }
            });
        }
        loc.start();
    }

    /** Release the sensors and stop location updates. */
    public void stop() {
        if (!started) return;
        started = false;
        if (sm != null) {
            try {
                sm.unregisterListener(listener);
            } catch (Throwable t) {
                Log.w(TAG, "unregister failed", t);
            }
        }
        if (loc != null) loc.stop();
    }

    // ------------------------------------------------------------ internals

    private void fuseVectors() {
        if (useRotationVector || !haveGravity || !haveGeomag) return;
        try {
            if (SensorManager.getRotationMatrix(rotMatrix, null, gravity, geomag)) {
                SensorManager.getOrientation(rotMatrix, orientation);
                setBearing(radToDeg(orientation[0]), "compass");
            }
        } catch (Throwable t) {
            Log.w(TAG, "vector fusion failed", t);
        }
    }

    private void setBearing(float deg, String from) {
        if (Float.isNaN(deg)) return;
        float v = deg % 360f;
        if (v < 0f) v += 360f;
        bearing.set(v);
        source.set(from);
    }

    private static float radToDeg(float rad) {
        float deg = (float) Math.toDegrees(rad);
        return deg < 0f ? deg + 360f : deg;
    }

    // ------------------------------------------------------------ UI helpers

    /** Convert a heading in degrees to a 16-point compass label. */
    public static String directionLabel(float deg) {
        if (Float.isNaN(deg)) return "\u2014";
        String[] dirs = {"N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"};
        int idx = Math.round(deg / 22.5f) % 16;
        if (idx < 0) idx += 16;
        return dirs[idx];
    }

    /** Short compass indicator for the UI, for example "N 34°". */
    public static String arrowLabel(float deg) {
        if (Float.isNaN(deg)) return "\u2014";
        return directionLabel(deg) + " " + Math.round(deg) + "\u00b0";
    }

    /** Signed shortest rotation from {@code from} to {@code to}, in -180..180. */
    public static float delta(float from, float to) {
        float d = (to - from) % 360f;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }

    /** True when the signal is strong enough that the user can stay put. */
    public static boolean shouldStay(float rssi) {
        return rssi >= -65;
    }

    /** One-line suggestion for the given level and heading. */
    public static String suggestion(float rssi, float currentHeadingDeg) {
        if (Float.isNaN(rssi) || rssi >= -65) {
            return "Signal is fine \u2014 stay or keep moving";
        }
        if (Float.isNaN(currentHeadingDeg)) {
            return "Move around and watch the number improve";
        }
        float target = (currentHeadingDeg + 180f) % 360f;
        return "Try moving " + directionLabel(target) + " (" + (int) target + "\u00b0)";
    }
}
