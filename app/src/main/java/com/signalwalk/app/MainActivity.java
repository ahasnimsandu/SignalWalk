package com.signalwalk.app;

import android.Manifest;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.PackageManager;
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
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drives the dial: polls the radio, surveys the room by heading, and keeps every
 * transition animated rather than snapping.
 */
public final class MainActivity extends android.app.Activity
        implements View.OnClickListener, FindView.PulseListener {

    private static final int POLL_MS = 700;
    private static final int REQ_PERMS = 1;

    private static final int C_FG = 0xFFF2F3F7;
    private static final int C_DIM = 0xFF9AA0AE;
    private static final int C_GREEN = 0xFF34D399;
    private static final int C_MINT = 0xFF7ED9A8;
    private static final int C_AMBER = 0xFFFFB84D;
    private static final int C_ORANGE = 0xFFFB8E4E;
    private static final int C_RED = 0xFFF87171;

    private TelephonyManager tm;
    private ConnectivityManager cm;
    // Built in onCreate, not here. A field initializer runs inside the Activity
    // constructor, before attach() gives the Activity its base context, so any
    // getSystemService() call at that point throws a null pointer error and the
    // app dies on launch.
    private CellReader cell;
    private Heading heading;
    private Vibrator vibrator;
    private boolean canVibrate;

    private FindView find;
    private BarsView bars;
    private View readoutBox;
    private View infoBox;
    private boolean liveShown;
    private boolean infoShown;
    private TextView tvSignal;
    private TextView tvUnit;
    private TextView tvQuality;
    private TextView tvSuggest;
    private TextView tvCellInfo;
    private TextView tvWifiState;
    private TextView tvStatus;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final DirectionSurvey survey = new DirectionSurvey();

    private ValueAnimator rssiAnim;
    private ValueAnimator accentAnim;
    private int accentNow = C_DIM;
    private int lastShownInt = Integer.MIN_VALUE;
    private long lastPopAt;
    private boolean polling;
    private float shownRssi = Float.NaN;
    private String lastSuggest;
    private String lastCellKey;
    private boolean entranceDone;
    private boolean telephonyRegistered;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        // The application context, not `this`: the radio and sensor helpers
        // outlive the window and must not hold the Activity.
        Context app = getApplicationContext();
        cell = new CellReader(app);
        heading = new Heading(app);

        find = (FindView) findViewById(R.id.find);
        bars = (BarsView) findViewById(R.id.bars);
        tvSignal = (TextView) findViewById(R.id.tv_signal);
        tvUnit = (TextView) findViewById(R.id.tv_unit);
        tvQuality = (TextView) findViewById(R.id.tv_quality);
        tvSuggest = (TextView) findViewById(R.id.tv_suggest);
        tvCellInfo = (TextView) findViewById(R.id.tv_cell_info);
        tvWifiState = (TextView) findViewById(R.id.tv_wifi_state);
        tvStatus = (TextView) findViewById(R.id.tv_status);

        readoutBox = findViewById(R.id.readout);
        infoBox = findViewById(R.id.info);

        find.setPulseListener(this);
        findViewById(R.id.btn_grant).setOnClickListener(this);
        Motion.press(findViewById(R.id.btn_grant));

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

        if (hasLocationPermission()) {
            startMonitoring();
        } else {
            findViewById(R.id.btn_grant).setVisibility(View.VISIBLE);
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
        if (hasLocationPermission() && running.compareAndSet(false, true)) {
            if (!polling) {
                polling = true;
                h.post(new Poller());
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // The dial keeps its own frame loop; the radio poller does not need to.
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
    }

    // ------------------------------------------------------------ entrance

    private void playEntrance() {
        if (entranceDone) return;
        entranceDone = true;

        if (!Motion.animationsEnabled(this)) {
            Motion.settle(find);
            Motion.settle(findViewById(R.id.tv_kicker));
            Motion.settle(findViewById(R.id.readout));
            Motion.settle(findViewById(R.id.bars));
            Motion.settle(findViewById(R.id.tv_suggest));
            Motion.settle(findViewById(R.id.info));
            Motion.settle(findViewById(R.id.tv_status));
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
        rise(R.id.tv_kicker, 40, 560);
        rise(R.id.readout, 130, 660);
        rise(R.id.bars, 210, 620);
        rise(R.id.tv_suggest, 290, 640);
        rise(R.id.info, 360, 620);
        rise(R.id.tv_status, 430, 600);
    }

    private void rise(int id, long delay, long duration) {
        Motion.riseIn(findViewById(id), dp(18f), 0.97f, delay, duration);
    }

    // ------------------------------------------------------------ monitoring

    private void startMonitoring() {
        if (!running.compareAndSet(false, true)) return;
        findViewById(R.id.btn_grant).setVisibility(View.GONE);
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
        if (v.getId() == R.id.btn_grant) requestNeededPermissions();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] perms, int[] grants) {
        if (request != REQ_PERMS) return;
        if (hasLocationPermission()) {
            startMonitoring();
        } else {
            findViewById(R.id.btn_grant).setVisibility(View.VISIBLE);
            setSuggest("Location is required to read the radio", C_AMBER);
        }
    }

    // ------------------------------------------------------------ haptics

    @Override
    public void onPulse(float intensity) {
        if (!canVibrate || intensity < 0.22f) return;
        // Short, firm taps rather than long rumbles: the rhythm is the message,
        // so each pulse has to end before the next one arrives.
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

            survey.observe(bearing, r.rssi);
            watchCellChange(r);

            float best = survey.bestBearing();

            find.setHeading(bearing);
            find.setSignal(r.rssi);
            find.setTarget(best);
            find.setConfidence(survey.confidence());

            updateReadout(r);
            updateInfo(r);
            updateStatus(r);
            updateGuidance(r, bearing, best);
        }
    }

    private void watchCellChange(Reading r) {
        String key = r.cellId == null ? "?" : r.cellId;
        if (lastCellKey == null) {
            lastCellKey = key;
            return;
        }
        if (!key.equals(lastCellKey)) {
            lastCellKey = key;
            survey.reset();
        }
    }

    // ------------------------------------------------------------ readout

    private void updateReadout(Reading r) {
        animateRssi(r.rssi);
        // The label changes rarely, so it settles instead of swapping.
        Motion.fadeSwap(tvQuality, qualityLabel(r.rssi), 1f);
        animateAccent(qualityColor(r.rssi));
        bars.setLevel(Float.isNaN(r.rssi) ? 0f : r.bars);

        // Empty state -> live state is a transition, not a pop: the first real
        // reading lifts the whole readout into place once.
        if (!liveShown && !Float.isNaN(r.rssi) && entranceDone) {
            liveShown = true;
            if (Motion.animationsEnabled(this)) {
                Motion.revealIn(readoutBox, dp(12f), 0.97f, 0L, 460L);
            }
        }
    }

    /** Colours travel between states instead of snapping with the label. */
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
            tvSignal.setTextColor(C_DIM);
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
     * Writes the integer readout and gives it a small elastic pop when it moves.
     *
     * <p>The tween below crosses several integers per update, so the pop is
     * rate-limited: popping on every integer change restarted the animation
     * dozens of times a second and made the number shimmer instead of settle.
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

    private static int qualityColor(float dbm) {
        if (Float.isNaN(dbm)) return C_DIM;
        if (dbm >= -70f) return C_GREEN;
        if (dbm >= -80f) return C_MINT;
        if (dbm >= -90f) return C_AMBER;
        if (dbm >= -100f) return C_ORANGE;
        return C_RED;
    }

    // ------------------------------------------------------------ guidance

    private void updateGuidance(Reading r, float bearing, float best) {
        String text;
        int color;

        if (r.onWifi) {
            text = "Wi-Fi is active \u2014 the cellular radio is idle";
            color = C_AMBER;
        } else if (Float.isNaN(r.rssi)) {
            text = "Reading the radio\u2026";
            color = C_DIM;
        } else if (r.rssi >= -70f) {
            text = "Strong signal here \u2014 stay put";
            color = C_GREEN;
        } else if (Float.isNaN(best)) {
            text = Float.isNaN(bearing)
                    ? "Walk a few steps to get a heading"
                    : "Slowly turn in a circle to survey";
            color = C_FG;
        } else if (Float.isNaN(bearing)) {
            text = "Best signal was toward " + Heading.directionLabel(best);
            color = C_FG;
        } else {
            float rel = Heading.delta(bearing, best);
            float mag = Math.abs(rel);
            String turn;
            if (mag < 15f) {
                turn = "Walk forward";
            } else if (mag < 40f) {
                turn = "Keep going " + Heading.directionLabel(best);
            } else {
                turn = (rel > 0f ? "Turn right " : "Turn left ")
                        + Math.round(mag) + "\u00b0";
            }
            text = turn + " \u2014 strongest at " + Heading.directionLabel(best);
            color = C_FG;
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

    private void updateInfo(Reading r) {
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

        if (r.onWifi) {
            Motion.fadeSwap(tvWifiState, "On Wi-Fi \u2014 cellular not carrying data", 1f);
            tvWifiState.setTextColor(C_AMBER);
        } else if (r.mobile) {
            Motion.fadeSwap(tvWifiState, "Mobile data active", 1f);
            tvWifiState.setTextColor(C_GREEN);
        } else {
            Motion.fadeSwap(tvWifiState, "Not on mobile data", 1f);
            tvWifiState.setTextColor(C_DIM);
        }
    }

    private void updateStatus(Reading r) {
        String text;
        if (!hasLocationPermission()) {
            text = "Location permission required";
        } else if (survey.hasData()) {
            text = String.format(Locale.US,
                    "Survey locked \u00b7 %d samples \u00b7 confidence %d%%",
                    survey.sampleCount(), Math.round(survey.confidence() * 100f));
        } else {
            text = String.format(Locale.US,
                    "Surveying \u00b7 %d of 6 samples", survey.sampleCount());
        }
        // 0.7 is the alpha the layout gives this line; keep it as the target.
        Motion.fadeSwap(tvStatus, text, 0.7f);
    }

    // ------------------------------------------------------------ helpers

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
