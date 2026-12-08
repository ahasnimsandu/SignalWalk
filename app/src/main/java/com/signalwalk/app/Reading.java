package com.signalwalk.app;

/**
 * Immutable snapshot of one cell read.
 */
public final class Reading {
    public final float rssi;
    public final String tech;
    public final float bars;        // 0..5
    public final String cellId;
    public final String mccMnc;
    public final String band;
    public final boolean onWifi;
    public final boolean mobile;

    public Reading(float rssi, String tech, float bars,
            String cellId, String mccMnc, String band,
            boolean onWifi, boolean mobile) {
        this.rssi = rssi;
        this.tech = tech;
        this.bars = bars;
        this.cellId = cellId;
        this.mccMnc = mccMnc;
        this.band = band;
        this.onWifi = onWifi;
        this.mobile = mobile;
    }
}
