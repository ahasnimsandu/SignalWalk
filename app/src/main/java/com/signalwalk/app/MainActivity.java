package com.signalwalk.app;

import android.Manifest;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.telephony.TelephonyManager;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageButton;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The dial: reads the radio every 700 ms, learns which way the tower is, and
 * leads the user there with a needle, a rhythm and a short written instruction.
 */
public final class MainActivity extends android.app.Activity
        implements View.OnClickListener, FindView.PulseListener {

    private static final int POLL_MS = 700;
    private static final int REQ_PERMS = 1;

    private static final String PREFS = "signalwalk";
    private static final String KEY_THEME = "theme_mode";
    private static final int THEME_SYSTEM = 0;
    private static final int THEME_LIGHT = 1;
    private static final int THEME_DARK = 2;

    private TelephonyManager tm;
    private ConnectivityManager cm;
    // Built in onCreate, not as field initializers: an initializer runs before
    // attach() gives the Activity its base context, and getSystemService() then
    // throws a null pointer error on launch.
    private CellReader cell;
    private Heading heading;
    private Vibrator vibrator;
    private boolean canVibrate;

    private FindView find;
    private BarsView bars;
    private HistoryView history;
    private FieldView field;
    private View readoutBox;
    private View infoBox;
    private TextView btnTheme;
    private ImageButton btnGrant;
    private TextView tvKicker;
    private TextView tvSignal;
    private TextView tvUnit;
    private TextView tvQuality;
    private TextView tvSuggest;
    private TextView tvCellInfo;
    private TextView tvTower;
    private TextView tvSpot;
    private TextView tvWifiState;
    private TextView tvStatus;
    private TextView tvCells;
    private TextView tvCellsTitle;

    private boolean liveShown;
    private boolean infoShown;
    private boolean entranceDone;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final SignalMap map = new SignalMap();

    private ValueAnimator rssiAnim;
    private ValueAnimator accentAnim;
    private int accentNow;
    private int lastShownInt = Integer.MIN_VALUE;
    private long lastPopAt;
    private boolean polling;
    private float shownRssi = Float.NaN;
    private String lastSuggest;
    private String lastCellKey;
    private boolean telephonyRegistered;

    private Palette palette;
    private int themeMode;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        themeMode = prefs().getInt(KEY_THEME, THEME_SYSTEM);
        setTheme(styleFor(themeMode));
        palette = paletteFor(themeMode);
        accentNow = palette.dim;

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        find = (FindView) findViewById(R.id.find);
        bars = (BarsView) findViewById(R.id.bars);
        history = (HistoryView) findViewById(R.id.history);
        field = (FieldView) findViewById(R.id.field);
        tvKicker = (TextView) findViewById(R.id.tv_kicker);
        tvSignal = (TextView) findViewById(R.id.tv_signal);
        tvUnit = (TextView) findViewById(R.id.tv_unit);
        tvQuality = (TextView) findViewById(R.id.tv_quality);
        tvSuggest = (TextView) findViewById(R.id.tv_suggest);
        tvCellInfo = (TextView) findViewById(R.id.tv_cell_info);
        tvTower = (TextView) findViewById(R.id.tv_tower);
        tvSpot = (TextView) findViewById(R.id.tv_spot);
        tvWifiState = (TextView) findViewById(R.id.tv_wifi_state);
        tvStatus = (TextView) findViewById(R.id.tv_status);
        tvCells = (TextView) findViewById(R.id.tv_cells);
        tvCellsTitle = (TextView) findViewById(R.id.tv_cells_title);
        btnTheme = (TextView) findViewById(R.id.btn_theme);
        btnGrant = (ImageButton) findViewById(R.id.btn_grant);
        readoutBox = findViewById(R.id.readout);
        infoBox = findViewById(R.id.info);

        Context app = getApplicationContext();
        cell = new CellReader(app);
        heading = new Heading(app);

        find.setPulseListener(this);
        find.setPalette(palette);
        bars.setPalette(palette);
        history.setPalette(palette);
        history.setAccent(accentNow);
        field.setPalette(palette);
        field.setAccent(accentNow);

        btnGrant.setOnClickListener(this);
        btnTheme.setOnClickListener(this);
        Motion.press(btnGrant);
        Motion.press(btnTheme);

        applyPalette();

        tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
        cell.setTm(tm);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        cell.setCm(cm);

        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        canVibrate = vibrator != null && vibrator.hasVibrator();

        find.post(new Runnable() {
            @Override
            public void run() {
                playEntrance();
            }
        });

        fadeInRoot();

        if (hasLocationPermission()) {
            startMonitoring();
        } else {
            btnGrant.setVisibility(View.VISIBLE);
            find.postDelayed(new Runnable() {
                @Override
                public void run() {
                    requestNeededPermissions();
                }
            }, 950);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // onPause released the sensors and the location updates, so the whole
        // start path has to run again here, not just the radio poller.
        if (hasLocationPermission()) startMonitoring();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // The dial keeps its own frame loop; the radio and the sensors do not.
        running.set(false);
        h.removeCallbacksAndMessages(null);
        polling = false;
        if (heading != null) heading.stop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        running.set(false);
        h.removeCallbacksAndMessages(null);
        if (heading != null) heading.stop();
        if (rssiAnim != null) {
            rssiAnim.cancel();
            rssiAnim = null;
        }
        if (accentAnim != null) {
            accentAnim.cancel();
            accentAnim = null;
        }
    }

    // ------------------------------------------------------------ theme

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private static int styleFor(int mode) {
        if (mode == THEME_LIGHT) return R.style.AppTheme_Light;
        if (mode == THEME_DARK) return R.style.AppTheme_Dark;
        return R.style.AppTheme;
    }

    private Palette paletteFor(int mode) {
        boolean dark;
        if (mode == THEME_LIGHT) {
            dark = false;
        } else if (mode == THEME_DARK) {
            dark = true;
        } else {
            int ui = getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            dark = ui == Configuration.UI_MODE_NIGHT_YES;
        }
        return dark ? Palette.dark() : Palette.light();
    }

    private void applyPalette() {
        View root = findViewById(R.id.root);
        root.setBackgroundColor(palette.bg);

        tvKicker.setTextColor(palette.dim);
        tvQuality.setTextColor(palette.dim);
        tvSignal.setTextColor(palette.ink);
        tvUnit.setTextColor(palette.dim);
        tvSuggest.setTextColor(palette.soft);
        tvCellInfo.setTextColor(palette.dim);
        tvTower.setTextColor(palette.dim);
        tvCellsTitle.setTextColor(palette.dim);
        tvCells.setTextColor(palette.soft);
        tvSpot.setTextColor(palette.soft);
        tvStatus.setTextColor(palette.dim);

        GradientDrawable card = new GradientDrawable();
        card.setColor(palette.surface);
        card.setCornerRadius(dp(16f));
        card.setStroke(Math.max(1, dp(1f)), palette.surfaceStroke);
        infoBox.setBackground(card);

        GradientDrawable chip = new GradientDrawable();
        chip.setShape(GradientDrawable.OVAL);
        chip.setColor(palette.surface);
        chip.setStroke(Math.max(1, dp(1f)), palette.surfaceStroke);
        btnTheme.setBackground(chip);
        btnTheme.setTextColor(palette.ink);

        ImageButton grant = (ImageButton) findViewById(R.id.btn_grant);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor(palette.surface);
        round.setStroke(Math.max(1, dp(1f)), palette.surfaceStroke);
        grant.setBackground(round);
        grant.setColorFilter(palette.ink);

        find.setPalette(palette);
        bars.setPalette(palette);
        history.setPalette(palette);
        history.setAccent(accentNow);
        field.setPalette(palette);
        field.setAccent(accentNow);

        updateThemeChip();
        applyChrome();
    }

    private void applyChrome() {
        Window w = getWindow();
        w.setStatusBarColor(palette.bg);
        w.setNavigationBarColor(palette.bg);
        View decor = w.getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (palette.dark) {
            flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        decor.setSystemUiVisibility(flags);
    }

    private void updateThemeChip() {
        switch (themeMode) {
            case THEME_LIGHT:
                // U+FE0E asks for the text glyph; without it the emoji font
                // draws a coloured sun in the middle of a monochrome app.
                btnTheme.setText("\u2600\uFE0E");
                btnTheme.setContentDescription("Theme: light. Tap for dark.");
                break;
            case THEME_DARK:
                btnTheme.setText("\u263E\uFE0E");
                btnTheme.setContentDescription("Theme: dark. Tap for system.");
                break;
            default:
                btnTheme.setText("\u25D0\uFE0E");
                btnTheme.setContentDescription("Theme: system. Tap for light.");
                break;
        }
    }

    /** System -> light -> dark -> system, saved for next launch. */
    private void cycleTheme() {
        themeMode = (themeMode + 1) % 3;
        prefs().edit().putInt(KEY_THEME, themeMode).apply();

        final View root = findViewById(R.id.root);
        if (!Motion.animationsEnabled(this)) {
            recreate();
            return;
        }
        // Fade the whole screen out, then rebuild it. A cut would flash the old
        // palette for a frame on the way in.
        root.animate()
                .alpha(0f)
                .setDuration(170L)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        recreate();
                    }
                })
                .start();
    }

    private void fadeInRoot() {
        final View root = findViewById(R.id.root);
        if (!Motion.animationsEnabled(this)) {
            root.setAlpha(1f);
            return;
        }
        root.setAlpha(0f);
        root.animate()
                .alpha(1f)
                .setDuration(300L)
                .setInterpolator(new DecelerateInterpolator(1.8f))
                .start();
    }

    // ------------------------------------------------------------ entrance

    private void playEntrance() {
        if (entranceDone) return;
        entranceDone = true;

        if (!Motion.animationsEnabled(this)) {
            Motion.settle(find);
            Motion.settle(tvKicker);
            Motion.settle(findViewById(R.id.btn_theme));
            Motion.settle(readoutBox);
            Motion.settle(bars);
            Motion.settle(history);
            Motion.settle(tvSuggest);
            Motion.settle(infoBox);
            Motion.settle(tvStatus);
            return;
        }

        // The dial is placed, not switched on: it scales up from 0.88 and
        // un-rolls six degrees while the halo blooms underneath it.
        find.setAlpha(0f);
        find.setScaleX(0.88f);
        find.setScaleY(0.88f);
        find.setRotation(-6f);

        ObjectAnimator fade = ObjectAnimator.ofFloat(find, View.ALPHA, 0f, 1f);
        fade.setDuration(430);
        fade.setInterpolator(new DecelerateInterpolator(2.2f));

        ObjectAnimator sx = ObjectAnimator.ofFloat(find, View.SCALE_X, 0.88f, 1f);
        sx.setDuration(980);
        sx.setInterpolator(new Motion.SpringOut(8.6f, 0.78f));

        ObjectAnimator sy = ObjectAnimator.ofFloat(find, View.SCALE_Y, 0.88f, 1f);
        sy.setDuration(980);
        sy.setInterpolator(new Motion.SpringOut(8.6f, 0.78f));

        ObjectAnimator roll = ObjectAnimator.ofFloat(find, View.ROTATION, -6f, 0f);
        roll.setDuration(1020);
        roll.setInterpolator(new Motion.SpringOut(9.4f, 0.74f));

        AnimatorSet dial = new AnimatorSet();
        dial.playTogether(fade, sx, sy, roll);
        dial.start();

        // Staggered so the eye lands on the dial first, then reads downward.
        rise(R.id.tv_kicker, 30, 520);
        rise(R.id.btn_theme, 60, 520);
        rise(R.id.readout, 130, 660);
        rise(R.id.bars, 200, 620);
        rise(R.id.history, 250, 620);
        rise(R.id.tv_suggest, 300, 640);
        rise(R.id.info, 360, 620);
        rise(R.id.tv_status, 430, 600);
    }

    private void rise(int id, long delay, long duration) {
        Motion.riseIn(findViewById(id), dp(18f), 0.97f, delay, duration);
    }

    // ------------------------------------------------------------ monitoring

    private void startMonitoring() {
        if (!running.compareAndSet(false, true)) return;
        btnGrant.setVisibility(View.GONE);
        // Registered only now: before the grant the platform refuses the
        // subscription, and a refused subscription is never retried.
        if (!telephonyRegistered) {
            telephonyRegistered = true;
            cell.registerTelephonyCallback();
        }
        heading.start();
        if (!polling) {
            polling = true;
            h.post(new Poller());
        }
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < 23) {
            startMonitoring();
            return;
        }
        ArrayList<String> need = new ArrayList<String>();
        addIfMissing(need, Manifest.permission.ACCESS_FINE_LOCATION);
        addIfMissing(need, Manifest.permission.ACCESS_COARSE_LOCATION);
        addIfMissing(need, Manifest.permission.READ_PHONE_STATE);
        if (Build.VERSION.SDK_INT >= 33) {
            addIfMissing(need, "android.permission.POST_NOTIFICATIONS");
        }
        if (need.isEmpty()) {
            startMonitoring();
            return;
        }
        requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    private void addIfMissing(ArrayList<String> out, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            out.add(permission);
        }
    }

    @Override
    public void onClick(View v) {
        if (v.getId() == R.id.btn_grant) {
            requestNeededPermissions();
        } else if (v.getId() == R.id.btn_theme) {
            cycleTheme();
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] perms, int[] grants) {
        if (request != REQ_PERMS) return;
        if (hasLocationPermission()) {
            startMonitoring();
        } else {
            btnGrant.setVisibility(View.VISIBLE);
            setSuggest("Location is required to read the radio", palette.amber);
        }
    }

    // ------------------------------------------------------------ haptics

    @Override
    public void onPulse(float intensity) {
        if (!canVibrate || intensity < 0.22f) return;
        int amplitude = (int) (42 + 118 * intensity);
        long ms = (long) (14 + 22 * intensity);
        if (Build.VERSION.SDK_INT >= 26) {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, amplitude));
        } else {
            vibrator.vibrate(ms);
        }
    }

    // ------------------------------------------------------------ poller

    private final class Poller implements Runnable {
        @Override
        public void run() {
            if (!running.get()) return;
            poll();
            h.postDelayed(this, POLL_MS);
        }

        private void poll() {
            cell.refreshCell();
            Reading r = cell.poll();
            float bearing = heading.bearingDeg();
            Location loc = heading.lastLocation();

            double lat = loc == null ? Double.NaN : loc.getLatitude();
            double lon = loc == null ? Double.NaN : loc.getLongitude();

            map.observe(bearing, r.rssi, lat, lon, SystemClock.uptimeMillis());
            watchCellChange(r);
            history.push(r.rssi);
            field.update(map);

            float best = map.bestBearing();

            find.setHeading(bearing);
            find.setSignal(r.rssi);
            find.setTarget(best);
            find.setConfidence(map.confidence());

            updateReadout(r);
            updateInfo(r, loc);
            updateCells();
            updateStatus();
            updateGuidance(r, bearing, loc);
        }
    }

    private void watchCellChange(Reading r) {
        String key = (r.tech == null ? "?" : r.tech) + "#"
                + (r.cellId == null ? "?" : r.cellId);
        if (lastCellKey == null) {
            lastCellKey = key;
            return;
        }
        if (!key.equals(lastCellKey)) {
            // A new serving cell means a new field: old samples would steer the
            // needle toward a tower the phone is no longer on.
            lastCellKey = key;
            map.reset();
            history.clear();
            find.clearTarget();
        }
    }

    // ------------------------------------------------------------ readout

    private void updateReadout(Reading r) {
        animateRssi(r.rssi);
        Motion.fadeSwap(tvQuality, qualityLabel(r.rssi), 1f);
        animateAccent(palette.forDbm(r.rssi));
        bars.setLevel(Float.isNaN(r.rssi) ? 0f : r.bars);

        if (!liveShown && !Float.isNaN(r.rssi) && entranceDone) {
            liveShown = true;
            if (Motion.animationsEnabled(this)) {
                Motion.revealIn(readoutBox, dp(12f), 0.97f, 0L, 460L);
            }
        }
    }

    private void animateAccent(int target) {
        bars.setAccent(target);
        if (accentNow == target) return;
        if (!Motion.animationsEnabled(this)) {
            accentNow = target;
            tvQuality.setTextColor(target);
            return;
        }
        if (accentAnim != null) accentAnim.cancel();
        accentAnim = ValueAnimator.ofArgb(accentNow, target);
        accentAnim.setDuration(330);
        accentAnim.setInterpolator(new Motion.Settle());
        accentAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                Object v = a.getAnimatedValue();
                if (!(v instanceof Integer)) return;
                accentNow = (Integer) v;
                tvQuality.setTextColor(accentNow);
                history.setAccent(accentNow);
                field.setAccent(accentNow);
            }
        });
        accentAnim.start();
    }

    private void animateRssi(float target) {
        if (Float.isNaN(target)) {
            if (rssiAnim != null) {
                rssiAnim.cancel();
                rssiAnim = null;
            }
            shownRssi = Float.NaN;
            lastShownInt = Integer.MIN_VALUE;
            tvSignal.setText("--");
            tvSignal.setTextColor(palette.ink);
            tvUnit.setText("dBm");
            return;
        }

        if (Float.isNaN(shownRssi) || Math.abs(target - shownRssi) < 0.4f) {
            shownRssi = target;
            showValue(Math.round(target));
            return;
        }

        if (rssiAnim != null) rssiAnim.cancel();
        rssiAnim = ValueAnimator.ofFloat(shownRssi, target);
        rssiAnim.setDuration(340);
        rssiAnim.setInterpolator(new DecelerateInterpolator(1.5f));
        rssiAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                Object v = a.getAnimatedValue();
                if (!(v instanceof Float)) return;
                shownRssi = (Float) v;
                showValue(Math.round(shownRssi));
            }
        });
        rssiAnim.start();
    }

    /**
     * Writes the integer readout, with a small pop when it moves. The pop is
     * rate-limited because the tween crosses several integers per update.
     */
    private void showValue(int value) {
        if (value != lastShownInt) {
            lastShownInt = value;
            long now = SystemClock.uptimeMillis();
            if (Motion.animationsEnabled(this) && now - lastPopAt > 620L) {
                lastPopAt = now;
                Motion.pop(tvSignal, 1.028f, 260);
            }
        }
        tvSignal.setText(String.valueOf(value));
    }

    private static String qualityLabel(float dbm) {
        if (Float.isNaN(dbm)) return "searching";
        if (dbm >= -60f) return "Excellent";
        if (dbm >= -70f) return "Strong";
        if (dbm >= -80f) return "Good";
        if (dbm >= -90f) return "Fair";
        if (dbm >= -100f) return "Weak";
        return "Very weak";
    }

    // ------------------------------------------------------------ guidance

    private void updateGuidance(Reading r, float bearing, Location loc) {
        String text;
        int color;

        if (Float.isNaN(r.rssi)) {
            // A Wi-Fi link explains an empty reading; it must not hide a real
            // one, so this note lives here rather than above the guidance.
            text = r.onWifi
                    ? "Wi-Fi is active \u2014 no cellular reading yet"
                    : "Reading the radio\u2026";
            color = r.onWifi ? palette.amber : palette.dim;
        } else if (map.hasData() && map.confidence() > 0.22f) {
            color = palette.soft;
            float target = map.bestBearing();
            if (Float.isNaN(target)) {
                text = "Keep turning \u2014 the answer is not sharp yet";
            } else if (Float.isNaN(bearing)) {
                text = "Strongest toward " + Heading.directionLabel(target)
                        + " \u2014 turn to face it";
            } else {
                float rel = Heading.delta(bearing, target);
                float mag = Math.abs(rel);
                if (mag < 12f) {
                    text = "Walk forward \u2014 the tower is ahead";
                } else if (mag < 50f) {
                    text = "Bear " + (rel > 0f ? "right " : "left ")
                            + Math.round(mag) + "\u00b0 toward "
                            + Heading.directionLabel(target);
                } else {
                    text = "Turn " + (rel > 0f ? "right " : "left ")
                            + Math.round(mag) + "\u00b0 \u2014 tower is "
                            + Heading.directionLabel(target);
                }
            }
        } else if (loc != null && spotIsFresh()) {
            float d = map.spotDistance((float) loc.getLatitude(), (float) loc.getLongitude());
            float b = map.spotBearing((float) loc.getLatitude(), (float) loc.getLongitude());
            color = palette.soft;
            if (Float.isNaN(d) || d < 6f) {
                text = "You are standing at the best spot";
            } else {
                text = "Best spot " + Math.round(d) + " m "
                        + Heading.directionLabel(b) + " \u2014 walk back there";
            }
        } else if (r.rssi >= -70f) {
            text = "Strong signal here \u2014 stay put";
            color = palette.green;
        } else if (Float.isNaN(bearing)) {
            text = "Walk a few steps to get a heading";
            color = palette.soft;
        } else {
            text = "Slowly turn in a circle to map the tower";
            color = palette.soft;
        }

        setSuggestAnimated(text, color);
    }

    private void setSuggestAnimated(String text, int color) {
        if (text.equals(lastSuggest)) {
            tvSuggest.setTextColor(color);
            return;
        }
        lastSuggest = text;

        tvSuggest.animate().cancel();
        tvSuggest.setText(text);
        tvSuggest.setTextColor(color);

        if (!Motion.animationsEnabled(this)) {
            tvSuggest.setAlpha(1f);
            tvSuggest.setTranslationY(0f);
            tvSuggest.setScaleX(1f);
            tvSuggest.setScaleY(1f);
            return;
        }
        // Swap instantly, then let the new line rise into place: a crossfade
        // here would double the text weight for a frame on every poll.
        Motion.riseIn(tvSuggest, dp(9f), 0.985f, 0L, 320L);
    }

    private void setSuggest(String text, int color) {
        lastSuggest = text;
        tvSuggest.animate().cancel();
        tvSuggest.setAlpha(1f);
        tvSuggest.setText(text);
        tvSuggest.setTextColor(color);
    }

    // ------------------------------------------------------------ info

    private void updateInfo(Reading r, Location loc) {
        if (!infoShown && r.tech != null && entranceDone) {
            infoShown = true;
            if (Motion.animationsEnabled(this)) {
                Motion.revealIn(infoBox, dp(10f), 0.985f, 60L, 480L);
            }
        }

        if (r.tech == null) {
            Motion.fadeSwap(tvCellInfo, "No cell info", 1f);
        } else {
            StringBuilder sb = new StringBuilder(r.tech);
            if (r.mccMnc != null) sb.append(" \u00b7 ").append(r.mccMnc);
            if (r.cellId != null) sb.append(" \u00b7 CI ").append(r.cellId);
            if (r.band != null) sb.append(" \u00b7 band ").append(r.band);
            Motion.fadeSwap(tvCellInfo, sb.toString(), 1f);
        }

        String tower;
        if (r.pci >= 0 && r.tac > 0) {
            tower = "Tower PCI " + r.pci + " \u00b7 area " + r.tac;
        } else if (r.pci >= 0) {
            tower = "Tower PCI " + r.pci;
        } else if (r.cellId != null) {
            tower = "Tower cell " + r.cellId;
        } else {
            tower = "Tower id not reported";
        }
        Motion.fadeSwap(tvTower, tower, 1f);

        String spot;
        if (loc != null && spotIsFresh()) {
            float d = map.spotDistance((float) loc.getLatitude(), (float) loc.getLongitude());
            float b = map.spotBearing((float) loc.getLatitude(), (float) loc.getLongitude());
            if (Float.isNaN(d)) {
                spot = "Best spot mapped";
            } else if (d < 6f) {
                spot = "Best spot: here";
            } else {
                spot = "Best spot " + Math.round(d) + " m "
                        + Heading.directionLabel(b);
            }
        } else if (map.hasData()) {
            spot = "Turning gains " + Math.round(map.spread()) + " dB";
        } else {
            spot = "Turn slowly to map this tower";
        }
        Motion.fadeSwap(tvSpot, spot, 1f);

        if (r.onWifi) {
            Motion.fadeSwap(tvWifiState, "On Wi-Fi \u2014 cellular not carrying data", 1f);
            tvWifiState.setTextColor(palette.amber);
        } else if (r.mobile) {
            Motion.fadeSwap(tvWifiState, "Mobile data active", 1f);
            tvWifiState.setTextColor(palette.green);
        } else {
            Motion.fadeSwap(tvWifiState, "Not on mobile data", 1f);
            tvWifiState.setTextColor(palette.dim);
        }
    }

    /**
     * The tower list: the serving cell first, then the neighbours the modem
     * reports. Four rows keep the card small, and the card is the only place
     * the app shows more than the one cell it is using.
     */
    private void updateCells() {
        java.util.List<CellReader.Cell> cells = cell.cells();
        if (cells.isEmpty()) {
            // Samsung firmware does not expose the cell list to apps without a
            // privileged permission, so this is a real limit of the phone and
            // the card says so instead of looking broken.
            Motion.fadeSwap(tvCellsTitle, "CELLS \u00b7 not shared", 1f);
            Motion.fadeSwap(tvCells,
                    "This phone keeps its cell list private. The dial still reads "
                            + "the level the modem reports.", 1f);
            return;
        }

        Motion.fadeSwap(tvCellsTitle, "CELLS \u00b7 " + cells.size() + " seen", 1f);

        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (CellReader.Cell c : cells) {
            if (shown >= 4) break;
            if (shown > 0) sb.append('\n');
            sb.append(c.serving ? "\u25CF " : "\u25CB ");
            sb.append(c.dbm).append(" dBm \u00b7 ").append(c.tech);
            if (c.band != null) sb.append(' ').append(c.band);
            if (c.pci >= 0) sb.append(" \u00b7 PCI ").append(c.pci);
            if (c.rsrq != Integer.MIN_VALUE) sb.append(" \u00b7 RSRQ ").append(c.rsrq);
            shown++;
        }
        Motion.fadeSwap(tvCells, sb.toString(), 1f);
    }

    /** A best spot older than four minutes is history, not guidance. */
    private boolean spotIsFresh() {
        long age = map.spotAgeMs(SystemClock.uptimeMillis());
        return map.hasSpot() && age >= 0L && age < 240000L;
    }

    private void updateStatus() {
        String text;
        if (!hasLocationPermission()) {
            text = "Location permission required";
        } else if (map.hasData()) {
            text = String.format(Locale.US,
                    "Mapped \u00b7 %d samples \u00b7 confidence %d%% \u00b7 %d dB spread",
                    map.sampleCount(), Math.round(map.confidence() * 100f),
                    Math.round(map.spread()));
        } else {
            text = String.format(Locale.US,
                    "Surveying \u00b7 %d of 8 samples", map.sampleCount());
        }
        // 0.75 is the alpha the layout gives this line; keep it as the target.
        Motion.fadeSwap(tvStatus, text, 0.75f);
    }

    // ------------------------------------------------------------ helpers

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
