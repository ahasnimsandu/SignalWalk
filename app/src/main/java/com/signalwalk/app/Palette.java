package com.signalwalk.app;

/**
 * The colours of one theme.
 *
 * <p>Two complete sets, not a tint of one set: a light theme needs darker ink
 * and softer surfaces, and a dark theme needs the opposite. Every drawing class
 * asks this object for a colour instead of hard-coding one, so both themes stay
 * legible without a second layout.
 */
final class Palette {

    final boolean dark;

    /** Window and card backgrounds. */
    final int bg;
    final int surface;
    final int surfaceStroke;

    /** Text. */
    final int ink;
    final int dim;
    final int soft;
    final int cardInk;

    /** Lines, tracks and dial details that sit on the background. */
    final int hairline;
    final int floor;

    /** Signal colours, tuned for contrast on the matching background. */
    final int green;
    final int mint;
    final int amber;
    final int orange;
    final int red;

    private Palette(boolean dark, int bg, int surface, int surfaceStroke,
            int ink, int dim, int soft, int cardInk, int hairline, int floor,
            int green, int mint, int amber, int orange, int red) {
        this.dark = dark;
        this.bg = bg;
        this.surface = surface;
        this.surfaceStroke = surfaceStroke;
        this.ink = ink;
        this.dim = dim;
        this.soft = soft;
        this.cardInk = cardInk;
        this.hairline = hairline;
        this.floor = floor;
        this.green = green;
        this.mint = mint;
        this.amber = amber;
        this.orange = orange;
        this.red = red;
    }

    static Palette dark() {
        return new Palette(true,
                0xFF0E1013, 0xFF161B22, 0xFF232A33,
                0xFFF2F3F7, 0xFF9AA0AE, 0xFFC7CCD6, 0xFFF2F3F7,
                0xFF232A33, 0xFF0B0D10,
                0xFF34D399, 0xFF7ED9A8, 0xFFFFB84D, 0xFFFB8E4E, 0xFFF87171);
    }

    static Palette light() {
        return new Palette(false,
                0xFFF4F6F9, 0xFFFFFFFF, 0xFFE3E8EF,
                0xFF10131A, 0xFF69738A, 0xFF39424F, 0xFF10131A,
                0xFFDCE2EA, 0xFFE9EDF3,
                0xFF17945F, 0xFF2E9E6E, 0xFFC07708, 0xFFB85F1C, 0xFFC7423A);
    }

    /** Colour for a signal level, on this background. */
    int forDbm(float dbm) {
        if (Float.isNaN(dbm)) return dim;
        if (dbm >= -70f) return green;
        if (dbm >= -80f) return mint;
        if (dbm >= -90f) return amber;
        if (dbm >= -100f) return orange;
        return red;
    }

    /** Apply the palette to color-ish helpers that take raw alpha. */
    static int alpha(int color, int a) {
        if (a < 0) a = 0;
        if (a > 255) a = 255;
        return (color & 0x00FFFFFF) | (a << 24);
    }

}
