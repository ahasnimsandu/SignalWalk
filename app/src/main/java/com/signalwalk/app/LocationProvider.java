package com.signalwalk.app;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

final class LocationProvider {
    private static final String TAG = "LocationProvider";
    private final Context ctx;
    private final LocationManager lm;
    private Listener listener;
    private final Handler h = new Handler(Looper.getMainLooper());
    private BestLocation best = new BestLocation();

    interface Listener {
        void onBearing(float bearingDeg, float speedMs);
    }

    LocationProvider(Context ctx) {
        this.ctx = ctx;
        this.lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
    }

    void setListener(Listener l) {
        this.listener = l;
        start();
    }

    private void start() {
        try {
            if (listener == null) return;
            // GPS for bearing when moving
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        500, 5f, locListener, Looper.getMainLooper());
            }
            // Network as fallback for coarse bearing
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        1000, 10f, locListener, Looper.getMainLooper());
            }
        } catch (SecurityException e) {
            Log.w(TAG, "location permission missing", e);
        }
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

    /** Stop location updates and return the best location seen. */
    Location getBest() {
        return best.loc;
    }

    // ---------------------------------------------------------------- best-location tracker

    private static final class BestLocation {
        Location loc;
        long ageMs;

        void update(Location loc) {
            if (this.loc == null || loc.getAccuracy() < this.loc.getAccuracy()) {
                this.loc = loc;
                this.ageMs = System.currentTimeMillis();
            }
        }
    }
}
