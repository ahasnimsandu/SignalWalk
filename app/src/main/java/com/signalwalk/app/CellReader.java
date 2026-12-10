package com.signalwalk.app;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrength;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.telephony.TelephonyCallback;
import android.util.Log;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads the serving cell's signal level.
 *
 * <p>Two read paths, chosen once by platform version:
 * <ul>
 *   <li>Android 12 (API 31) and up: {@code requestCellInfoUpdate} plus a
 *       {@link TelephonyCallback} subscription.</li>
 *   <li>Below Android 12: {@code getAllCellInfo} plus a
 *       {@link PhoneStateListener} subscription. This is the path the A20
 *       (Android 11) takes, and it is what makes a real number appear there.</li>
 * </ul>
 *
 * <p>When neither path can read a cell (common on newer phones for the
 * non-serving cells, and on some carrier firmware for all of them) the level
 * reported by {@code SignalStrength} is used and the tech name is marked with a
 * leading {@code ~}, because that number comes from the modem's bar count and
 * not from a measured cell.
 */
public final class CellReader {
    private static final String TAG = "CellReader";

    private final Context ctx;
    private final Executor exec = Executors.newSingleThreadExecutor();
    private TelephonyManager tm;
    private ConnectivityManager cm;

    /** Modern subscription; typed as Object so this class loads on older phones. */
    private Object modern;
    private PhoneStateListener legacy;

    private final AtomicReference<CellInfo> latestCell = new AtomicReference<>(null);
    /** The last list the modem reported, so neighbours can be listed too. */
    private volatile List<CellInfo> lastList;
    private volatile int fallbackDbm = Integer.MIN_VALUE;
    private volatile String fallbackTech;
    private volatile int phoneState = -1;
    private float rssiFiltered = Float.NaN;

    private final Object netLock = new Object();
    private boolean wifiNow;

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

    // ------------------------------------------------------------ subscriptions

    public void registerTelephonyCallback() {
        if (tm == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            registerModern();
        } else {
            registerLegacyListener();
        }
    }

    /** Android 12+: one bundled callback replaces the old listener flags. */
    @TargetApi(31)
    private void registerModern() {
        try {
            modern = new Modern(this);
            tm.registerTelephonyCallback(exec, (TelephonyCallback) modern);
        } catch (Throwable t) {
            Log.w(TAG, "modern telephony callback refused", t);
        }
    }

    /**
     * Below Android 12: {@code registerTelephonyCallback} does not exist, so the
     * deprecated listener carries cell info, signal strengths and service state.
     */
    @SuppressWarnings("deprecation")
    private void registerLegacyListener() {
        try {
            if (legacy == null) {
                legacy = new PhoneStateListener() {
                    @Override
                    public void onCellInfoChanged(List<CellInfo> list) {
                        consumeCellList(list);
                    }

                    @Override
                    public void onSignalStrengthsChanged(SignalStrength ss) {
                        applySignalStrength(ss, true);
                    }

                    @Override
                    public void onServiceStateChanged(ServiceState ss) {
                        if (ss != null) phoneState = ss.getState();
                    }
                };
            }
            int mask = PhoneStateListener.LISTEN_CELL_INFO
                    | PhoneStateListener.LISTEN_SIGNAL_STRENGTHS
                    | PhoneStateListener.LISTEN_SERVICE_STATE;
            tm.listen(legacy, mask);
        } catch (Throwable t) {
            Log.w(TAG, "legacy telephony listener refused", t);
        }
    }

    // ------------------------------------------------------------ reads

    public void refreshCell() {
        if (tm == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            requestModern();
        } else {
            refreshLegacy();
        }
    }

    @TargetApi(31)
    private void requestModern() {
        try {
            tm.requestCellInfoUpdate(exec, new TelephonyManager.CellInfoCallback() {
                @Override
                public void onCellInfo(List<CellInfo> list) {
                    consumeCellList(list);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "cell info update failed", t);
        }
    }

    /** Android 11 and older: a blocking read, so it runs off the main thread. */
    private void refreshLegacy() {
        exec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (tm == null) return;
                    consumeCellList(tm.getAllCellInfo());
                } catch (Throwable t) {
                    Log.w(TAG, "getAllCellInfo unavailable", t);
                }
                try {
                    if (Build.VERSION.SDK_INT >= 28 && tm != null) {
                        applySignalStrength(tm.getSignalStrength(), true);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "getSignalStrength unavailable", t);
                }
                seedPhoneState();
            }
        });
    }

    private void consumeCellList(List<CellInfo> list) {
        if (list != null && !list.isEmpty()) {
            // A defensive copy: the platform reuses its own list objects.
            lastList = new java.util.ArrayList<CellInfo>(list);
        }
        CellInfo best = pickBest(list);
        if (best != null) latestCell.set(best);
    }

    // ------------------------------------------------------------ neighbours

    /** One cell as the screen shows it: serving or neighbour, with its details. */
    public static final class Cell {
        public final boolean serving;
        public final String tech;
        public final int dbm;
        public final int pci;
        public final String band;
        public final int earfcn;
        public final int tac;
        public final String ci;
        public final int rsrq;

        Cell(boolean serving, String tech, int dbm, int pci, String band,
                int earfcn, int tac, String ci, int rsrq) {
            this.serving = serving;
            this.tech = tech;
            this.dbm = dbm;
            this.pci = pci;
            this.band = band;
            this.earfcn = earfcn;
            this.tac = tac;
            this.ci = ci;
            this.rsrq = rsrq;
        }
    }

    /**
     * Every cell the modem reports right now: the serving cell first, then the
     * neighbours from strongest to weakest. This is the tower list, and it is
     * the only part of the app that shows more than one cell at a time.
     */
    public java.util.List<Cell> cells() {
        java.util.List<Cell> out = new java.util.ArrayList<Cell>();
        List<CellInfo> list = lastList;
        if (list == null) return out;

        java.util.ArrayList<Cell> neighbours = new java.util.ArrayList<Cell>();
        Cell serving = null;
        for (CellInfo ci : list) {
            Cell c = toCell(ci);
            if (c == null) continue;
            if (c.serving && serving == null) serving = c;
            else neighbours.add(c);
        }
        if (serving != null) out.add(serving);
        java.util.Collections.sort(neighbours, new java.util.Comparator<Cell>() {
            @Override
            public int compare(Cell a, Cell b) {
                return Integer.compare(b.dbm, a.dbm);
            }
        });
        out.addAll(neighbours);
        return out;
    }

    private static Cell toCell(CellInfo ci) {
        if (ci == null) return null;
        int dbm = dbmOf(ci);
        if (!usableDbm(dbm)) return null;
        String tech = techOf(ci);
        if (tech == null) tech = "Cell";

        int pci = -1;
        int tac = -1;
        int earfcn = -1;
        int rsrq = Integer.MIN_VALUE;
        try {
            if (ci instanceof CellInfoLte) {
                CellInfoLte lte = (CellInfoLte) ci;
                pci = lte.getCellIdentity().getPci();
                tac = lte.getCellIdentity().getTac();
                earfcn = lte.getCellIdentity().getEarfcn();
                CellSignalStrength s = lte.getCellSignalStrength();
                if (s instanceof android.telephony.CellSignalStrengthLte) {
                    int q = ((android.telephony.CellSignalStrengthLte) s).getRsrq();
                    if (q > -100 && q < 0) rsrq = q;
                }
            }
        } catch (Throwable ignored) {
            // details the firmware does not share
        }

        String band = bandOf(ci);
        return new Cell(ci.isRegistered(), tech, dbm, pci, band, earfcn, tac,
                cellIdOf(ci), rsrq);
    }

    private void applySignalStrength(SignalStrength ss, boolean allowLevel) {
        if (ss == null) return;
        int dbm = Integer.MIN_VALUE;
        if (Build.VERSION.SDK_INT >= 29) dbm = dbmFromCellStrengths(ss);
        if (!usableDbm(dbm) && allowLevel) {
            int level = -1;
            try {
                level = ss.getLevel();
            } catch (Throwable ignored) {
                // keep -1
            }
            dbm = dbmFromLevel(level);
        }
        if (!usableDbm(dbm)) return;
        fallbackDbm = dbm;
        fallbackTech = dataTechName();
    }

    /** Strongest of the per-radio descriptors the modem reports (API 29+). */
    @TargetApi(29)
    private static int dbmFromCellStrengths(SignalStrength ss) {
        try {
            List<CellSignalStrength> list = ss.getCellSignalStrengths();
            if (list == null) return Integer.MIN_VALUE;
            int best = Integer.MIN_VALUE;
            for (CellSignalStrength s : list) {
                if (s == null) continue;
                int d = s.getDbm();
                if (usableDbm(d) && d > best) best = d;
            }
            return best;
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    /** Rough dBm from the modem's 0..4 bar count, for firmware that hides dBm. */
    private static int dbmFromLevel(int level) {
        switch (level) {
            case 4: return -85;
            case 3: return -95;
            case 2: return -105;
            case 1: return -113;
            default: return Integer.MIN_VALUE;
        }
    }

    private void seedPhoneState() {
        if (phoneState != -1 || tm == null) return;
        try {
            ServiceState ss = tm.getServiceState();
            if (ss != null) phoneState = ss.getState();
        } catch (Throwable ignored) {
            // leave unknown
        }
    }

    // ------------------------------------------------------------ snapshot

    public Reading poll() {
        if (tm == null) {
            return new Reading(Float.NaN, "No telephony", Float.NaN,
                    null, null, null, false, false);
        }

        refreshCell();
        seedPhoneState();

        CellInfo best = latestCell.get();
        int dbm = dbmOf(best);
        if (usableDbm(dbm)) {
            String tech = techOf(best);
            if (tech == null) tech = dataTechName();
            return build(dbm, tech, cellIdOf(best), mccMncOf(best), bandOf(best),
                    pciOf(best), tacOf(best), false);
        }

        int fb = fallbackDbm;
        if (usableDbm(fb)) {
            String tech = fallbackTech != null ? fallbackTech : dataTechName();
            return build(fb, "~" + tech, null, null, null, -1, -1, true);
        }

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
        return new Reading(Float.NaN, tech, Float.NaN, null, null, null, onWifi, mobile);
    }

    private Reading build(int dbm, String tech, String cellId, String mccMnc,
            String band, int pci, int tac, boolean approximate) {
        if (Float.isNaN(rssiFiltered)) {
            rssiFiltered = dbm;
        } else {
            rssiFiltered = rssiFiltered * 0.6f + dbm * 0.4f;
        }
        float bars = rssiToBars(Math.round(rssiFiltered));
        return new Reading(rssiFiltered, tech, bars, cellId, mccMnc, band,
                onWifi(), mobile(), pci, tac);
    }

    public float currentFilteredRssi() {
        return rssiFiltered;
    }

    // ------------------------------------------------------------ cell selection

    private static CellInfo pickBest(List<CellInfo> list) {
        if (list == null) return null;
        CellInfo regBest = null;
        int regDbm = Integer.MIN_VALUE;
        CellInfo anyBest = null;
        int anyDbm = Integer.MIN_VALUE;
        for (CellInfo ci : list) {
            if (ci == null) continue;
            int d = dbmOf(ci);
            if (!usableDbm(d)) continue;
            if (ci.isRegistered()) {
                if (d > regDbm) {
                    regDbm = d;
                    regBest = ci;
                }
            } else if (d > anyDbm) {
                anyDbm = d;
                anyBest = ci;
            }
        }
        // The registered cell is the one the phone actually uses; neighbours are
        // only a fallback so the dial is not blank when the serving one is hidden.
        return regBest != null ? regBest : anyBest;
    }

    private static boolean usableDbm(int dbm) {
        return dbm != Integer.MIN_VALUE && dbm <= 0 && dbm >= -140;
    }

    /** Signal level of any cell type; the base getter works for all of them. */
    private static int dbmOf(CellInfo ci) {
        if (ci == null) return Integer.MIN_VALUE;
        try {
            CellSignalStrength s = ci.getCellSignalStrength();
            if (s == null) return Integer.MIN_VALUE;
            int dbm = s.getDbm();
            if (usableDbm(dbm)) return dbm;
            int asu = s.getAsuLevel();
            if (asu > 0 && asu < 100) return -113 + 2 * asu;
        } catch (Throwable ignored) {
            // unreadable cell
        }
        return Integer.MIN_VALUE;
    }

    private static String techOf(CellInfo ci) {
        if (ci instanceof CellInfoLte) return "LTE";
        if (ci instanceof CellInfoWcdma) return "WCDMA";
        if (ci instanceof CellInfoGsm) return "GSM";
        if (ci instanceof CellInfoCdma) return "CDMA";
        return null;
    }

    private static String cellIdOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                return String.valueOf(((CellInfoLte) ci).getCellIdentity().getCi());
            }
            if (ci instanceof CellInfoWcdma) {
                return String.valueOf(((CellInfoWcdma) ci).getCellIdentity().getCid());
            }
            if (ci instanceof CellInfoGsm) {
                return String.valueOf(((CellInfoGsm) ci).getCellIdentity().getCid());
            }
            if (ci instanceof CellInfoCdma) {
                return String.valueOf(((CellInfoCdma) ci).getCellIdentity().getBasestationId());
            }
        } catch (Throwable ignored) {
            // missing identity
        }
        return null;
    }

    /** Physical cell id, LTE only; -1 elsewhere. */
    private static int pciOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                int pci = ((CellInfoLte) ci).getCellIdentity().getPci();
                if (pci >= 0 && pci <= 503) return pci;
            }
        } catch (Throwable ignored) {
            // not reported
        }
        return -1;
    }

    /** Tracking area code, LTE only; -1 elsewhere. */
    private static int tacOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                int tac = ((CellInfoLte) ci).getCellIdentity().getTac();
                if (tac > 0) return tac;
            }
        } catch (Throwable ignored) {
            // not reported
        }
        return -1;
    }

    private static String bandOf(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                int earfcn = ((CellInfoLte) ci).getCellIdentity().getEarfcn();
                String band = bandFromEarfcn(earfcn);
                if (band != null) return band;
            }
        } catch (Throwable ignored) {
            // no band info
        }
        return null;
    }

    /**
     * Earliest EARFCN of each LTE downlink band, in ascending order. The band is
     * the last entry whose start is not above the reported channel.
     */
    private static final int[] BAND_START = {
            0, 600, 1200, 1950, 2400, 2750, 3450, 5010, 5180, 5730,
            5850, 6000, 6150, 8040, 8690, 9210, 37750, 38250, 38650,
            39650, 41590, 43590, 66436, 67336
    };
    private static final int[] BAND_NUMBER = {
            1, 2, 3, 4, 5, 7, 8, 12, 13, 17,
            18, 19, 20, 25, 26, 28, 38, 39, 40,
            41, 42, 43, 66, 71
    };

    static String bandFromEarfcn(int earfcn) {
        if (earfcn <= 0) return null;
        String band = null;
        for (int i = 0; i < BAND_START.length; i++) {
            if (earfcn >= BAND_START[i]) {
                band = "B" + BAND_NUMBER[i];
            } else {
                break;
            }
        }
        return band;
    }

    private static String mccMncOf(CellInfo ci) {
        if (Build.VERSION.SDK_INT < 28) return null;
        try {
            String mcc = null;
            String mnc = null;
            if (ci instanceof CellInfoLte) {
                CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                mcc = id.getMccString();
                mnc = id.getMncString();
            } else if (ci instanceof CellInfoWcdma) {
                CellIdentityWcdma id = ((CellInfoWcdma) ci).getCellIdentity();
                mcc = id.getMccString();
                mnc = id.getMncString();
            } else if (ci instanceof CellInfoGsm) {
                CellIdentityGsm id = ((CellInfoGsm) ci).getCellIdentity();
                mcc = id.getMccString();
                mnc = id.getMncString();
            }
            if (mcc == null || mnc == null) return null;
            return mcc + "/" + mnc;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------ network type

    /** Name of the data radio, preferring the data network the phone uses now. */
    private String dataTechName() {
        if (tm == null) return "Cell";
        int type = TelephonyManager.NETWORK_TYPE_UNKNOWN;
        try {
            type = tm.getDataNetworkType();
        } catch (Throwable ignored) {
            // fall through
        }
        if (type == TelephonyManager.NETWORK_TYPE_UNKNOWN) {
            try {
                type = tm.getNetworkType();
            } catch (Throwable ignored) {
                // stay unknown
            }
        }
        return techName(type);
    }

    static String techName(int type) {
        switch (type) {
            case TelephonyManager.NETWORK_TYPE_LTE: return "LTE";
            case 19: return "LTE"; // NETWORK_TYPE_LTE_CA, not in the public SDK
            case 20: return "5G NR"; // NETWORK_TYPE_NR, API 29
            case TelephonyManager.NETWORK_TYPE_HSPAP: return "HSPA+";
            case TelephonyManager.NETWORK_TYPE_HSDPA: return "HSDPA";
            case TelephonyManager.NETWORK_TYPE_HSUPA: return "HSUPA";
            case TelephonyManager.NETWORK_TYPE_UMTS: return "WCDMA";
            case TelephonyManager.NETWORK_TYPE_EDGE: return "EDGE";
            case TelephonyManager.NETWORK_TYPE_GPRS: return "GPRS";
            case TelephonyManager.NETWORK_TYPE_CDMA: return "CDMA";
            case TelephonyManager.NETWORK_TYPE_EVDO_0: return "EVDO";
            case TelephonyManager.NETWORK_TYPE_EVDO_A: return "EVDO";
            case TelephonyManager.NETWORK_TYPE_1xRTT: return "CDMA";
            case TelephonyManager.NETWORK_TYPE_IWLAN: return "WiFi calling";
            default: return "Cell";
        }
    }

    // ------------------------------------------------------------ wifi / mobile

    private void registerNetworkCallback() {
        if (cm == null) return;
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
        } catch (Throwable t) {
            Log.w(TAG, "network callback not permitted", t);
        }
    }

    private boolean onWifi() {
        synchronized (netLock) {
            return wifiNow;
        }
    }

    private boolean mobile() {
        int state = phoneState;
        if (state == ServiceState.STATE_IN_SERVICE) return true;
        if (state == -1) return latestCell.get() != null;
        return false;
    }

    // ------------------------------------------------------------ UI helpers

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

    // ------------------------------------------------------------ modern callback

    /**
     * Android 12+ callback. Kept in its own class so {@link TelephonyCallback}
     * is only resolved on platforms that have it.
     */
    @TargetApi(31)
    private static final class Modern extends TelephonyCallback
            implements TelephonyCallback.CellInfoListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.SignalStrengthsListener {

        private final CellReader owner;

        Modern(CellReader owner) {
            this.owner = owner;
        }

        @Override
        public void onCellInfoChanged(List<CellInfo> list) {
            owner.consumeCellList(list);
        }

        @Override
        public void onServiceStateChanged(ServiceState ss) {
            if (ss != null) owner.phoneState = ss.getState();
        }

        @Override
        public void onSignalStrengthsChanged(SignalStrength ss) {
            owner.applySignalStrength(ss, false);
        }
    }
}
