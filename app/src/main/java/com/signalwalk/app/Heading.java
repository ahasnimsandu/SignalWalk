package com.signalwalk.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

public final class Heading {
    private static final String TAG = "Heading";
    private static final int UPDATE_MS = 300;

    private final Context ctx;
    private final SensorManager sm;
    private final SensorEventListener listener;
    private final AtomicReference<Float> bearing = new AtomicReference<>(Float.NaN);
    private final AtomicReference<Float> accuracy = new AtomicReference<>(Float.NaN);
    private final AtomicReference<String> source = new AtomicReference<>("none");
    private final Handler h = new Handler(Looper.getMainLooper());
    private Runnable poll;

    public Heading(Context ctx) {
        this.ctx = ctx;
        this.sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        this.listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent e) {
                if (e.sensor.getType() == Sensor.TYPE_ORIENTATION) {
                    bearing.set(e.values[0]);
                    accuracy.set(e.values[2]); // orientation accuracy (if present)
                } else if (e.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                    // crude: we don't fuse, just treat as available
                }
                // TYPE_GPS_LED does not exist on the platform; ignore any
                // placeholder references. GPS bearing arrives through
                // LocationProvider, not a raw sensor type.
            }
            @Override
            public void onAccuracyChanged(Sensor s, int a) {
                // ignore
            }
        };

        // also listen for GPS location bearing updates
        LocationProvider locProvider = new LocationProvider(ctx);
        locProvider.setListener(new LocationProvider.Listener() {
            @Override
            public void onBearing(float bearingDeg, float speedMs) {
                // prefer GPS bearing when moving > 0.5 m/s
                if (speedMs > 0.5f) {
                    Heading.this.bearing.set(bearingDeg);
                    source.set("gps");
                }
            }
        });
    }

    public float bearingDeg() {
        float b = bearing.get();
        if (Float.isNaN(b)) return Float.NaN;
        // normalize 0..360
        b = b % 360f;
        if (b < 0) b += 360f;
        return b;
    }

    public float accuracyDeg() {
        return accuracy.get();
    }

    public String source() {
        return source.get();
    }

    /** Start listening if there is an orientation or position sensor. */
    public void start() {
        Sensor orient = sm.getDefaultSensor(Sensor.TYPE_ORIENTATION);
        if (orient != null) {
            sm.registerListener(listener, orient, SensorManager.SENSOR_DELAY_UI);
            source.set("orientation");
        }

        // GPS bearing is started by LocationProvider internally
    }

    /** Stop listening. */
    public void stop() {
        sm.unregisterListener(listener);
        // LocationProvider stops itself on its own
    }

    // ---------------------------------------------------------------- compass UI helpers

    /**
     * Convert a heading in degrees to a human direction label.
     */
    public static String directionLabel(float deg) {
        if (Float.isNaN(deg)) return "\u2014";
        String[] dirs = {"N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"};
        int idx = Math.round(deg / 22.5f) % 16;
        if (idx < 0) idx += 16;
        return dirs[idx];
    }

    /**
     * A short compass indicator for the UI, e.g. "↑ N".
     */
    public static String arrowLabel(float deg) {
        if (Float.isNaN(deg)) return "\u2014";
        String dir = directionLabel(deg);
        return "\u2191 " + dir;
    }

    /**
     * Signed shortest rotation from {@code from} to {@code to}, in -180..180.
     */
    public static float delta(float from, float to) {
        float d = (to - from) % 360f;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }

    /**
     * Is the signal strong enough that we should not urge the user to move?
     */
    public static boolean shouldStay(float rssi) {
        // -65 dBm and better is fine on LTE; keep the user still
        return rssi >= -65;
    }

    /**
     * Compass suggestion string for the given signal level and current heading.
     */
    public static String suggestion(float rssi, float currentHeadingDeg) {
        if (Float.isNaN(rssi) || rssi >= -65) {
            return "Signal is fine \u2014 stay or keep moving";
        }
        if (Float.isNaN(currentHeadingDeg)) {
            return "Move around and watch the number improve";
        }
        // Pick the opposite of where signal is worst: heuristic \u2014 rotate
        // 180\u00b0 from the current heading; the user can then fine-tune.
        float target = (currentHeadingDeg + 180f) % 360f;
        String dir = directionLabel(target);
        return "Try moving " + dir + " (" + (int) target + "\u00b0)";
    }
}
