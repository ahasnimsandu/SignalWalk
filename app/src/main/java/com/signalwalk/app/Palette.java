package com.signalwalk.app;

/**
 * The colours of one theme.
 *
 * <p>Monochrome on purpose: the app reads a radio, and a radio instrument is
 * black and white. Signal strength is shown by brightness, not by hue, so a
 * weak reading is a dim grey and a strong one is white (or black on the light
 * theme). The five signal steps keep enough separation between them that the
 * needle, the bars and the history still read at a glance.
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

    /** Signal steps, strongest first. Brightness carries the level. */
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
                0xFF050506, 0xFF101012, 0xFF28282C,
                0xFFF6F6F7, 0xFF8E8E93, 0xFFC4C4C8, 0xFFF6F6F7,
                0xFF232327, 0xFF09090A,
                0xFFFFFFFF, 0xFFD4D4D8, 0xFFA6A6AA, 0xFF7A7A7E, 0xFF525256);
    }

    static Palette light() {
        return new Palette(false,
                0xFFF7F7F8, 0xFFFFFFFF, 0xFFDDDDDF,
                0xFF0A0A0B, 0xFF6B6B70, 0xFF36363A, 0xFF0A0A0B,
                0xFFE4E4E6, 0xFFEFEFF1,
                0xFF0A0A0B, 0xFF2E2E31, 0xFF525256, 0xFF78787C, 0xFFA0A0A4);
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
