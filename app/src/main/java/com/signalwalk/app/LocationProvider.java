package com.signalwalk.app;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

/**
 * Watches GNSS and network position so the dial can fall back to a
 * course-over-ground bearing when the compass is missing or unsure.
 *
 * <p>Updates run only between {@link #start()} and {@link #stop()}, which the
 * Activity owns, so nothing keeps the location radio busy in the background.
 */
final class LocationProvider {
    private static final String TAG = "LocationProvider";

    private final LocationManager lm;
    private Listener listener;
    private boolean started;
    private BestLocation best = new BestLocation();

    interface Listener {
        void onBearing(float bearingDeg, float speedMs);
    }

    LocationProvider(Context ctx) {
        LocationManager manager = null;
        try {
            manager = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "no location service", t);
        }
        this.lm = manager;
    }

    void setListener(Listener l) {
        this.listener = l;
    }

    /** Begin position updates. Safe to call twice. */
    void start() {
        if (lm == null || listener == null || started) return;
        started = true;
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        500, 5f, locListener, Looper.getMainLooper());
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        1000, 10f, locListener, Looper.getMainLooper());
            }
        } catch (SecurityException e) {
            Log.w(TAG, "location permission missing", e);
        } catch (Exception e) {
            Log.w(TAG, "location updates refused", e);
        }
    }

    /** Stop position updates and drop the cached fix. */
    void stop() {
        if (lm == null || !started) return;
        started = false;
        try {
            lm.removeUpdates(locListener);
        } catch (Exception e) {
            Log.w(TAG, "removeUpdates failed", e);
        }
        best = new BestLocation();
    }

    private final LocationListener locListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            best.update(loc);
            if (listener != null) {
                float bearing = loc.hasBearing() ? loc.getBearing() : Float.NaN;
                float speed = loc.hasSpeed() ? loc.getSpeed() : 0f;
                listener.onBearing(bearing, speed);
            }
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    /** Best location seen so far, or null. */
    Location getBest() {
        return best.loc;
    }

    private static final class BestLocation {
        Location loc;

        void update(Location loc) {
            if (this.loc == null || loc.getAccuracy() < this.loc.getAccuracy()) {
                this.loc = loc;
            }
        }
    }
}
