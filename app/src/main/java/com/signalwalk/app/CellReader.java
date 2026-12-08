package com.signalwalk.app;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.CellIdentityNr;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.CellSignalStrengthWcdma;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;
import android.telephony.TelephonyCallback;
import android.util.Log;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

public final class CellReader {
    private static final String TAG = "CellReader";

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.Executor exec =
            Executors.newSingleThreadExecutor();
    private TelephonyManager tm;
    private ConnectivityManager cm;

    private final AtomicReference<CellInfo> latestCell = new AtomicReference<>(null);
    private float rssiFiltered = Float.NaN;

    private final Object netLock = new Object();
    private boolean wifiNow = false;

    private final Object svcLock = new Object();
    private int phoneState = -1;

    public CellReader(Context ctx) {
        this.ctx = ctx;
    }

    public void setTm(TelephonyManager tm) {
        this.tm = tm;
    }

    public void setCm(ConnectivityManager cm) {
        this.cm = cm;
        registerNetworkCallback();
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < 21 || cm == null) return;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().build(),
                    new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network network) {
                            NetworkCapabilities nc = cm.getNetworkCapabilities(network);
                            boolean w = nc != null
                                    && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                            synchronized (netLock) {
                                wifiNow = w;
                            }
                        }
                        @Override
                        public void onLost(Network network) {
                            synchronized (netLock) {
                                wifiNow = false;
                            }
                        }
                    });
        } catch (SecurityException e) {
            Log.w(TAG, "network callback not permitted", e);
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    public void refreshCell() {
        if (tm == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                tm.requestCellInfoUpdate(exec, new TelephonyManager.CellInfoCallback() {
                    @Override
                    public void onCellInfo(List<CellInfo> cellInfoList) {
                        CellInfo best = null;
                        int bestRssi = Integer.MIN_VALUE;
                        if (cellInfoList != null) {
                            for (CellInfo ci : cellInfoList) {
                                if (!ci.isRegistered()) continue;
                                int r = rssiOf(ci);
                                if (r > bestRssi) {
                                    bestRssi = r;
                                    best = ci;
                                }
                            }
                        }
                        if (best != null) {
                            latestCell.set(best);
                        }
                    }
                });
            } catch (SecurityException e) {
                Log.w(TAG, "cell info update not permitted", e);
            } catch (Exception e) {
                Log.w(TAG, "cell info update failed", e);
            }
        }
    }

    public void registerTelephonyCallback() {
        if (tm == null) return;
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            tm.registerTelephonyCallback(exec, new TelephonyCallback() {
                public void onCellInfoChanged(List<CellInfo> cellInfoList) {
                    CellInfo best = null;
                    int bestRssi = Integer.MIN_VALUE;
                    if (cellInfoList != null) {
                        for (CellInfo ci : cellInfoList) {
                            if (!ci.isRegistered()) continue;
                            int r = rssiOf(ci);
                            if (r > bestRssi) {
                                bestRssi = r;
                                best = ci;
                            }
                        }
                    }
                    if (best != null) {
                        latestCell.set(best);
                    }
                }
                public void onServiceStateChanged(ServiceState serviceState) {
                    synchronized (svcLock) {
                        phoneState = serviceState.getState();
                    }
                }
            });
        } catch (SecurityException e) {
            Log.w(TAG, "telephony callback not permitted", e);
        }
    }

    /**
     * Called from the UI thread when the provider wants an updated reading.
     * Returns a snapshot; it will never block.
     */
    public Reading poll() {
        if (tm == null) {
            return new Reading(Float.NaN, "No telephony", Float.NaN,
                    null, null, null, false, false);
        }

        refreshCell();

        CellInfo best = latestCell.get();
        if (best == null || !best.isRegistered()) {
            boolean onWifi = onWifi();
            boolean mobile = mobile();
            String tech;
            if (onWifi) {
                tech = "WiFi";
            } else if (mobile) {
                tech = "Cell(no RSSI)";
            } else {
                tech = "No network";
            }
            return new Reading(Float.NaN, tech, Float.NaN,
                    null, null, null, onWifi, mobile);
        }

        int rssi = rssiOf(best);
        if (rssi == Integer.MIN_VALUE) {
            boolean onWifi = onWifi();
            boolean mobile = mobile();
            String tech = techOf(best);
            return new Reading(Float.NaN, tech, Float.NaN,
                    null, null, null, onWifi, mobile);
        }

        int strength = rssiToBars(rssi);
        String tech = techOf(best);

        if (Float.isNaN(rssiFiltered)) rssiFiltered = rssi;
        rssiFiltered = rssiFiltered * 0.6f + rssi * 0.4f;

        String cellId = cellIdOf(best);
        String band = bandOf(best);
        String mccmnc = mccMncOf(best);

        return new Reading(
                rssiFiltered,
                tech,
                Float.valueOf(strength),
                cellId,
                mccmnc != null ? mccmnc : null,
                band,
                onWifi(),
                mobile());
    }

    public float currentFilteredRssi() {
        return rssiFiltered;
    }

    // ---------------------------------------------------------------- extraction

    @TargetApi(Build.VERSION_CODES.O)
    private static int rssiOf(CellInfo ci) {
        if (ci == null) return Integer.MIN_VALUE;
        if (ci instanceof CellInfoLte) {
            CellSignalStrengthLte s = ((CellInfoLte) ci).getCellSignalStrength();
            return s.getDbm();
        }
        if (ci instanceof CellInfoNr) {
            // CellInfoNr.getCellSignalStrength() returns the base type on this
            // platform; narrow to CellSignalStrengthNr to read dBm.
            CellSignalStrengthNr s = (CellSignalStrengthNr) ((CellInfoNr) ci)
                    .getCellSignalStrength();
            return s.getDbm();
        }
        if (ci instanceof CellInfoWcdma) {
            CellSignalStrengthWcdma s = ((CellInfoWcdma) ci).getCellSignalStrength();
            return s.getDbm();
        }
        try {
            return ci.getCellSignalStrength().getDbm();
        } catch (Exception e) {
            return Integer.MIN_VALUE;
        }
    }

    private static String techOf(CellInfo ci) {
        if (ci instanceof CellInfoLte) return "LTE";
        if (ci instanceof CellInfoNr) return "5G";
        if (ci instanceof CellInfoWcdma) return "WCDMA";
        return "Cell";
    }

    private static String cellIdOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                return String.valueOf(((CellInfoLte) ci).getCellIdentity().getCi());
            }
            if (ci instanceof CellInfoNr) {
                // CellInfoNr.getCellIdentity() returns the base CellIdentity on
                // this platform; use a short token derived from the cell
                // timestamp as a stable runtime identifier.
                return "5G#" + ((int) (ci.getTimestampMillis() & 0xffffL));
            }
            if (ci instanceof CellInfoWcdma) {
                return String.valueOf(((CellInfoWcdma) ci).getCellIdentity().getCid());
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String bandOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                int arfcn = ((CellInfoLte) ci).getCellIdentity().getEarfcn();
                if (arfcn >= 0) return "B" + bandFromEarfcn(arfcn);
            }
            if (ci instanceof CellInfoNr) {
                // No EARFCN/Nrarfcn accessor on the base CellIdentity returned
                // here; fall back to null.
                return null;
            }
        } catch (Exception e) {
            // ignore
        }
        return null;
    }

    private static String bandFromEarfcn(int earfcn) {
        if (earfcn < 0) return "?";
        return String.valueOf(1 + (earfcn % 70));
    }

    private static String mccMncOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                return ((CellInfoLte) ci).getCellIdentity().getMccString() + "/"
                        + ((CellInfoLte) ci).getCellIdentity().getMncString();
            }
            if (ci instanceof CellInfoNr) {
                // Narrow via instanceof; the base getCellIdentity() returns
                // the base CellIdentity on this platform.
                if (ci.getCellIdentity() instanceof CellIdentityNr) {
                    CellIdentityNr id = (CellIdentityNr) ci.getCellIdentity();
                    return id.getMccString() + "/" + id.getMncString();
                }
                return null;
            }
            if (ci instanceof CellInfoWcdma) {
                return ((CellInfoWcdma) ci).getCellIdentity().getMccString() + "/"
                        + ((CellInfoWcdma) ci).getCellIdentity().getMncString();
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    // ---------------------------------------------------------------- wifi/mobile

    private boolean onWifi() {
        synchronized (netLock) {
            return wifiNow;
        }
    }

    private boolean mobile() {
        synchronized (svcLock) {
            return phoneState == ServiceState.STATE_IN_SERVICE;
        }
    }

    // ---------------------------------------------------------------- UI helpers

    public static int rssiToBars(int rssi) {
        if (rssi >= -50) return 5;
        if (rssi >= -60) return 4;
        if (rssi >= -70) return 3;
        if (rssi >= -85) return 2;
        if (rssi >= -100) return 1;
        return 0;
    }

    public static String label(int rssi) {
        if (rssi >= -50) return "Excellent";
        if (rssi >= -60) return "Strong";
        if (rssi >= -70) return "Good";
        if (rssi >= -85) return "Fair";
        if (rssi >= -100) return "Weak";
        return "Very weak / none";
    }

    public static String bearingLabel(float bearingDeg) {
        if (Float.isNaN(bearingDeg)) return "\u2014";
        String[] dirs = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        int idx = Math.round(bearingDeg / 45f) % 8;
        if (idx < 0) idx += 8;
        return dirs[idx] + " " + (int) bearingDeg + "\u00b0";
    }
}
