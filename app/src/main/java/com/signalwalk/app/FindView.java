package com.signalwalk.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * Precision-finding dial.
 *
 * <p>Everything that moves is driven by a real spring (see {@link Spring}), not
 * by exponential lerp, so the needle carries momentum, overshoots by a hair and
 * settles. On top of that the view runs a small animation system of its own:
 *
 * <ul>
 *   <li>a staged intro — halo bloom, tick wave, stroke-revealed ring, sweep
 *       fade-in, then the needle swinging in from behind the hub;</li>
 *   <li>a motion trail behind the needle that only appears when it is actually
 *       moving fast, so slow tracking stays crisp;</li>
 *   <li>an accuracy cone on the rim that narrows as the survey gains
 *       confidence, plus a live target marker;</li>
 *   <li>a one-shot lock burst the first time a direction is found;</li>
 *   <li>ripples whose cadence is driven by urgency, with a glint where each
 *       ring crosses the needle;</li>
 *   <li>a spark field and slow ambient dust.</li>
 * </ul>
 *
 * <p>All geometry is rebuilt only on size change and every frame path is
 * allocation-free.
 */
public final class FindView extends View {

    /** Called each time the dial emits a ripple; drives haptic feedback. */
    public interface PulseListener {
        void onPulse(float intensity);
    }

    private static final int C_GREEN = 0xFF34D399;
    private static final int C_AMBER = 0xFFFFB84D;
    private static final int C_RED = 0xFFF87171;

    private static final int MAX_RIPPLES = 5;
    private static final int SPARK_COUNT = 18;
    private static final int DUST_COUNT = 14;
    private static final int TRAIL = 8;
    private static final String[] CARDINALS = {"N", "E", "S", "W"};

    /** Seconds for the full entrance; longer than the eye needs, on purpose. */
    private static final float INTRO = 1.30f;

    // ---- state ------------------------------------------------------------
    private float qualityTarget = 0.42f;
    private float confidenceTarget;
    private float confidenceNow;
    private boolean hasSignal;
    private boolean hasHeading;

    private float headingAbs = Float.NaN;
    private float targetAbs = Float.NaN;
    private boolean targetValid;

    /** Relative needle angle in -180..180, or NaN while searching. */
    private float needleHint = Float.NaN;
    private float dialHint;

    // ---- springs ----------------------------------------------------------
    private final Spring needle = new Spring(13.0f, 0.80f);
    private final Spring dial = new Spring(9.0f, 0.90f);
    private final Spring quality = new Spring(4.6f, 1.0f);
    private final Spring hub = new Spring(17.0f, 0.42f);

    // ---- envelopes --------------------------------------------------------
    private float time;
    private float intro;
    private float sweep;
    private float ping;
    private float pulseEnv;
    private float surgeEnv;
    private float lockT = -1f;

    /** How closely the user is facing the answer, 0..1 — drives pulse cadence. */
    private float alignNow;
    private boolean lockArmed = true;
    private long lockTickAt;

    /** Rolling frame cost in seconds, and how much detail that budget allows. */
    private float frameCost;
    private int detail = 2;
    private int detailTick;

    private final float[] trail = new float[TRAIL];
    private int trailHead;

    private long nextRippleAt;
    private final ArrayList<Ripple> ripples = new ArrayList<Ripple>();
    private final Spark[] sparks = new Spark[SPARK_COUNT];
    private final Dust[] dust = new Dust[DUST_COUNT];

    private PulseListener pulseListener;
    private Palette palette = Palette.dark();

    /** Face tilt under the finger, in -1..1; springs back to flat. */
    private final Spring tiltX = new Spring(15f, 0.62f);
    private final Spring tiltY = new Spring(15f, 0.62f);

    // ---- drawing ----------------------------------------------------------
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path needlePath = new Path();
    private final RectF arcRect = new RectF();

    private float cx, cy, R;
    private float density;

    private RadialGradient haloShader;
    private RadialGradient floorShader;
    private SweepGradient sweepShader;
    private LinearGradient needleShader;
    private float shaderQ = -1f;

    // ---- frame loop -------------------------------------------------------
    private boolean tracing;
    private long lastNanos;
    private final Choreographer.FrameCallback frameCb;

    public FindView(Context context) {
        this(context, null);
    }

    public FindView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;

        for (int i = 0; i < SPARK_COUNT; i++) {
            Spark s = new Spark();
            seedSpark(s, (float) Math.random());
            sparks[i] = s;
        }
        for (int i = 0; i < DUST_COUNT; i++) {
            Dust d = new Dust();
            double a = Math.random() * Math.PI * 2.0;
            float r = 0.30f + (float) Math.random() * 0.62f;
            d.x = (float) (Math.cos(a) * r);
            d.y = (float) (Math.sin(a) * r);
            d.r = (0.5f + (float) Math.random() * 1.1f) * density;
            d.base = 16f + (float) Math.random() * 30f;
            d.rate = 0.4f + (float) Math.random() * 1.1f;
            d.phase = (float) (Math.random() * Math.PI * 2.0);
            dust[i] = d;
        }

        needle.snap(0f);
        dial.snap(0f);
        quality.snap(qualityTarget);
        hub.snap(1f);

        // A dial with no signal still has to read as alive.
        if (!Motion.animationsEnabled(context)) intro = INTRO;

        nextRippleAt = SystemClock.uptimeMillis();

        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        text.setTextAlign(Paint.Align.CENTER);

        frameCb = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                onFrame(frameTimeNanos);
            }
        };
    }

    // ---------------------------------------------------------------- input

    public void setSignal(float dbm) {
        boolean had = hasSignal;
        hasSignal = !Float.isNaN(dbm);
        float prev = qualityTarget;
        qualityTarget = hasSignal ? qualityOf(dbm) : 0.42f;

        // A real improvement blooms the halo and kicks the hub.
        if (had && hasSignal && qualityTarget - prev > 0.15f) {
            surgeEnv = Math.min(1.6f, surgeEnv + 1f);
            hub.impulse(1.1f);
        }
    }

    public void setConfidence(float confidence) {
        if (Float.isNaN(confidence)) return;
        confidenceTarget = clamp01(confidence);
    }

    public void setHeading(float degrees) {
        if (Float.isNaN(degrees)) {
            hasHeading = false;
            return;
        }
        hasHeading = true;
        headingAbs = degrees;
        dialHint = norm180(-degrees);
        updateHint();
    }

    public void setTarget(float absoluteBearing) {
        if (Float.isNaN(absoluteBearing)) {
            targetAbs = Float.NaN;
            if (targetValid) {
                targetValid = false;
                lockT = -1f;
            }
            updateHint();
            return;
        }

        float previous = targetAbs;
        boolean wasValid = targetValid;
        targetAbs = absoluteBearing;
        targetValid = true;
        updateHint();

        if (!wasValid && intro > 0.35f) {
            // First fix of the session: ring burst, hub kick, one sharp tap.
            lockT = 0f;
            hub.impulse(2.4f);
            pulseEnv = 1f;
            addRipple(1f);
            if (pulseListener != null) pulseListener.onPulse(0.9f);
        } else if (wasValid && !Float.isNaN(previous)
                && Math.abs(norm180(absoluteBearing - previous)) > 22f
                && intro > 0.55f) {
            // The answer moved to another part of the dial. A soft ring makes
            // that change felt rather than just seen as a needle jump.
            addRipple(0.45f);
            pulseEnv = 1f;
            hub.impulse(0.9f);
        }
    }

    public void clearTarget() {
        targetAbs = Float.NaN;
        if (targetValid) {
            targetValid = false;
            lockT = -1f;
        }
        updateHint();
    }

    public void setPulseListener(PulseListener listener) {
        this.pulseListener = listener;
    }

    void setPalette(Palette pal) {
        if (pal == null) return;
        palette = pal;
        shaderQ = -1f;
        rebuildShaders();
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE: {
                float dx = (e.getX() - cx) / Math.max(1f, R);
                float dy = (e.getY() - cy) / Math.max(1f, R);
                tiltX.target = clamp(dx, -1f, 1f);
                tiltY.target = clamp(dy, -1f, 1f);
                if (!tracing) startTracing();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                tiltX.target = 0f;
                tiltY.target = 0f;
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void updateHint() {
        if (!targetValid) {
            needleHint = Float.NaN;
            return;
        }
        needleHint = hasHeading ? norm180(targetAbs - headingAbs) : norm180(targetAbs);
    }

    private static float qualityOf(float dbm) {
        float q = (dbm + 115f) / 45f;
        if (q < 0f) return 0f;
        if (q > 1f) return 1f;
        return q;
    }

    // ---------------------------------------------------------------- layout

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cx = w * 0.5f;
        cy = h * 0.5f;
        R = Math.min(w, h) * 0.5f - 4f * density;
        if (R < 10f * density) R = Math.min(w, h) * 0.5f;
        buildPaths();
        rebuildShaders();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startTracing();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopTracing();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) startTracing();
        else stopTracing();
    }

    private void startTracing() {
        if (tracing || getWindowToken() == null) return;
        tracing = true;
        lastNanos = 0L;
        Choreographer.getInstance().postFrameCallback(frameCb);
    }

    private void stopTracing() {
        tracing = false;
        Choreographer.getInstance().removeFrameCallback(frameCb);
    }

    // ---------------------------------------------------------------- frames

    private void onFrame(long nanos) {
        if (!tracing) return;
        if (lastNanos == 0L) lastNanos = nanos;
        float dt = (nanos - lastNanos) / 1000000000f;
        lastNanos = nanos;
        if (dt > 0.05f) dt = 0.05f;
        if (dt < 0.0005f) dt = 0.0005f;

        // Render governor. Smooth motion matters more than any single detail:
        // when frames start costing too much, the counter-comb, half the dust
        // and the deep trail copies step aside until the panel is comfortable
        // again. Checked every 24 frames so it cannot oscillate.
        frameCost += (dt - frameCost) * 0.10f;
        if (++detailTick >= 24) {
            detailTick = 0;
            if (frameCost > 0.0178f && detail > 0) detail--;
            else if (frameCost < 0.0152f && detail < 2) detail++;
        }

        step(dt);
        invalidate();
        if (tracing) Choreographer.getInstance().postFrameCallback(frameCb);
    }

    private void step(float dt) {
        time += dt;
        if (intro < INTRO) intro = Math.min(INTRO, intro + dt);
        if (lockT >= 0f) lockT += dt;

        // --- needle
        if (Float.isNaN(needleHint)) {
            // Searching: a slow sweep reads as "listening", and a spring chasing
            // a moving target would just lag behind it. The rate breathes a
            // little so the sweep never looks like a metronome.
            float rate = 26f + 10f * (float) Math.sin(time * 0.83f);
            needle.pos = norm180(needle.pos + rate * dt);
            needle.vel = rate;
            needle.target = needle.pos;
        } else {
            needle.target = nearest(needle.pos, needleHint);
            needle.step(dt);
        }

        // --- compass card
        dial.target = nearest(dial.pos, dialHint);
        dial.step(dt);

        // --- quality / confidence / hub
        quality.target = qualityTarget;
        quality.step(dt);
        confidenceNow += (confidenceTarget - confidenceNow)
                * (1f - (float) Math.exp(-3.0 * dt));
        hub.step(dt);
        tiltX.step(dt);
        tiltY.step(dt);

        // --- envelopes
        sweep += (54f + 10f * surgeEnv) * dt;
        if (sweep >= 360f) sweep -= 360f;
        ping += 168f * dt;
        if (ping >= 360f) ping -= 360f;
        pulseEnv *= (float) Math.exp(-3.4 * dt);
        surgeEnv *= (float) Math.exp(-2.4 * dt);

        // --- trail
        trail[trailHead] = needle.pos;
        trailHead = (trailHead + 1) % TRAIL;

        // --- guidance pulse
        //
        // The rhythm carries the advice: slow and soft while the answer is far,
        // quick and firm once the user is facing it. That graduated cadence is
        // what makes a finder feel like it is leading you rather than blinking.
        float alignTarget = (targetValid && hasHeading && !Float.isNaN(needleHint))
                ? 1f - clamp01(Math.abs(needleHint) / 180f)
                : 0f;
        alignNow += (alignTarget - alignNow) * (1f - (float) Math.exp(-4.2 * dt));
        if (alignNow < 0.62f) lockArmed = true;

        long now = SystemClock.uptimeMillis();
        if (now >= nextRippleAt && intro > 0.55f) {
            float q = qualityNow();
            float urgency = 1f - q;
            float near = clamp01((alignNow - 0.35f) / 0.65f);
            float interval = 2050f - 1250f * q - 620f * near;
            if (interval < 470f) interval = 470f;
            nextRippleAt = now + (long) interval;
            addRipple(0.22f + 0.52f * urgency + 0.26f * near);
            pulseEnv = 1f;
            hub.impulse(1.2f + urgency * 1.3f + near * 0.8f);
            if (pulseListener != null) {
                pulseListener.onPulse(clamp01(0.16f + 0.50f * urgency + 0.44f * near));
            }
        }

        // One crisp confirmation the first time the user comes onto the answer,
        // with hysteresis so standing still on it cannot buzz on every tick.
        if (lockArmed && alignNow > 0.86f && now - lockTickAt > 1500L) {
            lockArmed = false;
            lockTickAt = now;
            hub.impulse(2.6f);
            pulseEnv = 1f;
            addRipple(0.90f);
            if (pulseListener != null) pulseListener.onPulse(1f);
        }

        for (int i = ripples.size() - 1; i >= 0; i--) {
            Ripple r = ripples.get(i);
            r.age += dt / 1.85f;
            if (r.age >= 1f) ripples.remove(i);
        }

        // --- sparks
        for (int i = 0; i < SPARK_COUNT; i++) {
            Spark s = sparks[i];
            s.life += dt * s.speed;
            s.angle += s.drift * dt;
            s.radius += s.rise * dt;
            if (s.life >= 1f || s.radius > 0.98f) seedSpark(s, 0f);
        }

        // Keep spring positions from growing without bound over long sessions.
        if (Math.abs(needle.pos) > 4000f) {
            needle.pos = norm180(needle.pos);
            needle.target = norm180(needle.target);
        }
        if (Math.abs(dial.pos) > 4000f) {
            dial.pos = norm180(dial.pos);
            dial.target = norm180(dial.target);
        }
    }

    private void addRipple(float strength) {
        if (ripples.size() >= MAX_RIPPLES) ripples.remove(0);
        Ripple r = new Ripple();
        r.age = 0f;
        r.strength = strength;
        ripples.add(r);
    }

    private void seedSpark(Spark s, float startLife) {
        s.angle = (float) (Math.random() * Math.PI * 2.0);
        s.radius = 0.10f + (float) Math.random() * 0.22f;
        s.rise = 0.055f + (float) Math.random() * 0.11f;
        s.drift = -0.10f + (float) Math.random() * 0.20f;
        s.speed = 0.20f + (float) Math.random() * 0.24f;
        s.size = (0.9f + (float) Math.random() * 1.6f) * density;
        s.life = startLife;
    }

    // ---------------------------------------------------------------- draw

    private float qualityNow() {
        return clamp01(quality.pos);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (R <= 0f) return;

        // The whole face tilts a hair under the finger and springs flat again.
        // It is the cheapest way to make a drawing read as an object.
        c.save();
        c.translate(tiltX.pos * 5.5f * density, tiltY.pos * 5.5f * density);
        c.rotate(tiltX.pos * 1.1f, cx, cy);

        float q = qualityNow();
        if (shaderQ < 0f || Math.abs(q - shaderQ) > 0.03f) rebuildShaders();
        int accent = accentColor();

        drawHalo(c, accent, q);
        drawFloor(c);
        // The sweep sits *under* the card so the compass stays legible as the
        // radar passes beneath it; drawing it on top greys the letters out.
        drawSweep(c, accent);
        drawCard(c, accent, q);
        drawCone(c, accent);

        float ringR = ringRadius(q);
        drawRing(c, accent, ringR);
        drawRipples(c, accent, ringR);
        drawLockBurst(c, accent, ringR);
        drawSparks(c, accent, q);
        drawNeedle(c, accent);
        drawHub(c, accent);

        c.restore();
    }

    private float ringRadius(float q) {
        return R * (0.33f + 0.45f * (1f - q));
    }

    private void drawHalo(Canvas c, int accent, float q) {
        float reveal = ease(clamp01(intro / 0.50f));
        if (reveal <= 0.001f) return;

        p.setStyle(Paint.Style.FILL);
        p.setShader(haloShader);

        float breathe = 0.94f + 0.06f * (float) Math.sin(time * 1.15f);
        float a = reveal * (breathe + surgeEnv * 0.55f);
        if (a < 0f) a = 0f;
        if (a > 2f) a = 2f;
        p.setAlpha((int) (140 * a));
        c.drawCircle(cx, cy, R * (1.02f + 0.03f * surgeEnv), p);

        p.setAlpha(255);
        p.setShader(null);
    }

    private void drawFloor(Canvas c) {
        float reveal = ease(clamp01((intro - 0.10f) / 0.55f));
        if (reveal <= 0.001f) return;

        p.setStyle(Paint.Style.FILL);
        p.setShader(floorShader);
        p.setAlpha((int) (255 * reveal));
        c.drawCircle(cx, cy, R * 0.63f, p);
        p.setAlpha(255);
        p.setShader(null);

        // specular highlight along the top rim: the cheapest way to imply a
        // physical surface without a blur filter.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(1.4f * density);
        p.setColor(withAlpha(onCard(), (int) (26 * reveal)));
        arcRect.set(cx - R * 0.905f, cy - R * 0.905f, cx + R * 0.905f, cy + R * 0.905f);
        c.drawArc(arcRect, 202f, 136f, false, p);
        p.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawCard(Canvas c, int accent, float q) {
        float reveal = ease(clamp01((intro - 0.06f) / 0.55f));
        if (reveal <= 0.001f) return;

        p.setStyle(Paint.Style.STROKE);

        p.setStrokeWidth(1f * density);
        p.setColor(withAlpha(onCard(), (int) (43 * reveal)));
        c.drawCircle(cx, cy, R * 0.972f, p);
        p.setColor(withAlpha(onCard(), (int) (20 * reveal)));
        c.drawCircle(cx, cy, R * 0.615f, p);

        // Ticks arrive as a wave travelling around the ring.
        for (int i = 0; i < 36; i++) {
            boolean major = (i % 3 == 0);
            float tp = ease(clamp01((intro - 0.12f - 0.30f * (i / 36f)) / 0.30f));
            if (tp <= 0.001f) continue;

            double a = Math.toRadians(i * 10.0 - 90.0);
            float ca = (float) Math.cos(a);
            float sa = (float) Math.sin(a);
            float r1 = R * (major ? 0.845f : 0.898f);
            float r2 = R * 0.945f;
            float start = r2 + (r1 - r2) * tp; // grow inward from the rim

            p.setStrokeWidth(major ? 1.9f * density : 0.9f * density);
            p.setColor(major
                    ? withAlpha(onCard(), (int) (85 * tp))
                    : withAlpha(onCard(), (int) (36 * tp)));
            c.drawLine(cx + ca * start, cy + sa * start, cx + ca * r2, cy + sa * r2, p);
        }

        // Intercardinal pips, dimmer than the letters.
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 4; i++) {
            double a = Math.toRadians(45.0 + i * 90.0 - 90.0) + Math.toRadians(dialNow());
            float rr = R * 0.735f;
            p.setColor(withAlpha(onCard(), (int) (44 * reveal)));
            c.drawCircle(cx + (float) Math.cos(a) * rr,
                    cy + (float) Math.sin(a) * rr, 1.15f * density, p);
        }

        // Upright cardinal letters; the ones nearer the needle read brighter.
        text.setTextSize(R * 0.088f);
        float letter = ease(clamp01((intro - 0.26f) / 0.40f));
        for (int i = 0; i < CARDINALS.length; i++) {
            double a = Math.toRadians(i * 90.0 - 90.0) + Math.toRadians(dialNow());
            float rr = R * 0.735f;
            float x = cx + (float) (Math.cos(a) * rr);
            float y = cy + (float) (Math.sin(a) * rr);

            float cardAngle = norm360(dialNow() + i * 90f);
            float dist = Math.abs(norm180(cardAngle - needle.pos));
            float near = 1f - dist / 180f;
            float alpha = (i == 0 ? 200f : 120f) + 55f * near * near;
            text.setColor(withAlpha(onCard(), (int) (alpha * letter)));
            c.drawText(CARDINALS[i], x, y + text.getTextSize() * 0.34f, text);
        }
    }

    private void drawSweep(Canvas c, int accent) {
        float reveal = ease(clamp01((intro - 0.42f) / 0.62f));
        if (reveal <= 0.001f) return;

        // Echo arc, half a beat ahead of nothing in particular: reads as radar.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(1.4f * density);
        p.setColor(withAlpha(accent, (int) (34 * reveal)));
        float er = R * 0.66f;
        arcRect.set(cx - er, cy - er, cx + er, cy + er);
        c.drawArc(arcRect, ping - 90f, 22f, false, p);

        c.save();
        c.rotate(sweep - 90f, cx, cy);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStrokeWidth(R * 0.62f);
        p.setShader(sweepShader);
        p.setAlpha((int) (255 * reveal));
        c.drawCircle(cx, cy, R * 0.515f, p);
        p.setAlpha(255);
        p.setShader(null);

        // Nose line with a lit tip.
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(2.2f * density);
        p.setColor(withAlpha(accent, (int) (150 * reveal)));
        c.drawLine(cx + R * 0.20f, cy, cx + R * 0.912f, cy, p);

        p.setStyle(Paint.Style.FILL);
        p.setColor(withAlpha(onCard(), (int) (130 * reveal)));
        c.drawCircle(cx + R * 0.912f, cy, 1.7f * density, p);

        p.setStrokeCap(Paint.Cap.BUTT);
        c.restore();
    }

    private void drawCone(Canvas c, int accent) {
        if (!targetValid || lockT < 0f) return;
        float t = lockT / 0.55f;
        if (t > 1f) t = 1f;
        float reveal = ease(t);
        if (reveal <= 0.001f) return;

        float cone = 76f - 60f * confidenceNow;  // wide when unsure
        float r = R * 0.888f;

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        arcRect.set(cx - r, cy - r, cx + r, cy + r);

        p.setStrokeWidth(5.5f * density);
        p.setColor(withAlpha(accent, (int) (22 * reveal)));
        c.drawArc(arcRect, needle.pos - 90f - cone * 0.5f, cone, false, p);

        p.setStrokeWidth(2.4f * density);
        p.setColor(withAlpha(accent, (int) (120 * reveal)));
        c.drawArc(arcRect, needle.pos - 90f - cone * 0.5f, cone, false, p);

        p.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawRing(Canvas c, int accent, float ringR) {
        float reveal = ease(clamp01((intro - 0.26f) / 0.60f));
        if (reveal <= 0.001f) return;

        p.setStyle(Paint.Style.STROKE);

        float glow = 1.35f - qualityNow() * 0.45f + pulseEnv * 0.9f;
        for (int i = 4; i >= 1; i--) {
            p.setStrokeWidth(1.4f * density * i * 1.9f);
            p.setColor(withAlpha(accent, (int) (26f * glow / i * reveal)));
            c.drawCircle(cx, cy, ringR, p);
        }

        if (reveal < 0.999f) {
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(1.8f * density);
            p.setColor(withAlpha(accent, (int) (210 * reveal)));
            arcRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
            c.drawArc(arcRect, -90f, 360f * reveal, false, p);
            p.setStrokeCap(Paint.Cap.BUTT);
        } else {
            p.setStrokeWidth(1.8f * density);
            p.setColor(withAlpha(accent, 210));
            c.drawCircle(cx, cy, ringR, p);
        }

        // Graduated dashes riding the compass card.
        for (int i = 0; i < 48; i++) {
            boolean major = (i % 4 == 0);
            double a = Math.toRadians(i * 7.5 - 90.0 + dialNow());
            float ca = (float) Math.cos(a);
            float sa = (float) Math.sin(a);
            float r1 = ringR - (major ? 4.2f : 2.2f) * density;
            float r2 = ringR + (major ? 4.2f : 2.2f) * density;
            p.setStrokeWidth(major ? 1.2f * density : 0.8f * density);
            p.setColor(withAlpha(accent, (int) ((major ? 140 : 55) * reveal)));
            c.drawLine(cx + ca * r1, cy + sa * r1, cx + ca * r2, cy + sa * r2, p);
        }

        // A finer counter-rotating comb just inside the ring adds a second
        // motion layer without competing with the card.
        float inner = ringR - 8f * density;
        if (inner > R * 0.14f && detail >= 2) {
            float spin = -time * 7f;
            for (int i = 0; i < 36; i++) {
                double a = Math.toRadians(i * 10.0 - 90.0 + spin);
                float ca = (float) Math.cos(a);
                float sa = (float) Math.sin(a);
                p.setStrokeWidth(0.8f * density);
                p.setColor(withAlpha(onCard(), (int) (17 * reveal)));
                c.drawLine(cx + ca * (inner - 2.4f * density), cy + sa * (inner - 2.4f * density),
                        cx + ca * inner, cy + sa * inner, p);
            }
        }
    }

    private void drawRipples(Canvas c, int accent, float ringR) {
        if (ripples.isEmpty()) return;
        float rim = R * 0.952f;

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);

        for (int i = 0; i < ripples.size(); i++) {
            Ripple r = ripples.get(i);
            float t = r.age;
            float e = 1f - (1f - t) * (1f - t);          // ease-out expansion
            float fade = (float) Math.pow(1f - t, 1.55);
            int a = (int) (150f * r.strength * fade);
            if (a <= 2) continue;

            float rad = ringR + (rim - ringR) * e;
            p.setColor(withAlpha(accent, a));
            p.setStrokeWidth(2.4f * density * fade + 0.6f * density);
            c.drawCircle(cx, cy, rad, p);

            // Glint where the ring passes under the needle.
            if (t > 0.10f) {
                float gl = (float) Math.sin(Math.PI * clamp01((t - 0.10f) / 0.62f));
                int ga = (int) (180f * gl * r.strength);
                if (ga > 4) {
                    p.setColor(withAlpha(onCard(), ga));
                    p.setStrokeWidth(1.7f * density);
                    c.save();
                    c.rotate(needle.pos, cx, cy);
                    arcRect.set(cx - rad, cy - rad, cx + rad, cy + rad);
                    c.drawArc(arcRect, -95f, 10f, false, p);
                    c.restore();
                }
            }
        }
        p.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawLockBurst(Canvas c, int accent, float ringR) {
        if (lockT < 0f) return;
        float t = lockT / 0.95f;
        if (t >= 1f) return;

        float e = 1f - (1f - t) * (1f - t);
        float fade = (1f - t) * (1f - t);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.6f * density * fade + 0.5f * density);
        p.setColor(withAlpha(accent, (int) (210 * fade)));
        c.drawCircle(cx, cy, ringR + (R * 1.02f - ringR) * e, p);

        float e2 = clamp01(t * 1.35f);
        float d2 = 1f - e2;
        p.setStrokeWidth(1.2f * density * d2 + 0.4f * density);
        p.setColor(withAlpha(onCard(), (int) (110 * d2 * d2)));
        c.drawCircle(cx, cy, R * (0.20f + 0.78f * e2), p);
    }

    private void drawSparks(Canvas c, int accent, float q) {
        p.setStyle(Paint.Style.FILL);

        float gain = 0.30f + 0.70f * (1f - q);
        int sparkN = detail >= 2 ? SPARK_COUNT : (detail == 1 ? 12 : 6);
        for (int i = 0; i < sparkN; i++) {
            Spark s = sparks[i];
            float in = clamp01(s.life / 0.16f);
            float out = clamp01((1f - s.life) / 0.42f);
            float a = 78f * in * out * gain;
            if (a < 3f) continue;
            float rr = R * s.radius;
            p.setColor(withAlpha(accent, (int) a));
            c.drawCircle(cx + (float) Math.cos(s.angle) * rr,
                    cy + (float) Math.sin(s.angle) * rr,
                    s.size * (0.55f + 0.45f * in), p);
        }

        int dustN = detail >= 2 ? DUST_COUNT : (detail == 1 ? 7 : 0);
        for (int i = 0; i < dustN; i++) {
            Dust d = dust[i];
            float a = d.base * (0.42f + 0.58f * (float) Math.sin(time * d.rate + d.phase));
            if (a < 2f) continue;
            p.setColor(withAlpha(onCard(), (int) a));
            c.drawCircle(cx + d.x * R, cy + d.y * R, d.r, p);
        }
    }

    private void drawNeedle(Canvas c, int accent) {
        float reveal = ease(clamp01((intro - 0.32f) / 0.40f));
        if (reveal <= 0.001f) return;

        // Swing in from behind the hub, then hand over to the spring.
        float swing = (1f - ease(clamp01((intro - 0.45f) / 0.55f))) * -140f;
        float ang = needle.pos + swing;

        // A settled needle still breathes by a third of a degree. A dial that is
        // perfectly frozen reads as a screenshot, not as an instrument.
        if (targetValid) {
            float still = 1f - clamp01(Math.abs(needle.vel) / 26f);
            ang += (float) Math.sin(time * 1.85f) * 0.34f * still * reveal;
        }

        float presence;
        if (!targetValid) presence = 0.40f;
        else if (!hasSignal) presence = 0.58f;
        else presence = 1f;
        presence *= reveal;

        // Trails only when the needle is genuinely moving, and they are copies
        // of the dart itself rather than sticks: a smear of the silhouette is
        // what a real motion blur looks like.
        float speed = Math.abs(needle.vel);
        float trailGain = clamp01((speed - 30f) / 240f) * reveal;
        if (trailGain > 0.01f) {
            p.setStyle(Paint.Style.FILL);
            for (int k = (detail >= 2 ? 4 : 2); k >= 1; k--) {
                int idx = (trailHead - 1 - k + TRAIL * 2) % TRAIL;
                float f = 1f - k / 5f;
                p.setColor(withAlpha(accent, (int) (34f * trailGain * f * f)));
                c.save();
                c.rotate(trail[idx], cx, cy);
                c.drawPath(needlePath, p);
                c.restore();
            }
        }

        c.save();
        c.rotate(ang, cx, cy);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeWidth(7f * density);
        p.setColor(withAlpha(accent, (int) (22 * presence)));
        c.drawPath(needlePath, p);

        p.setStrokeWidth(3f * density);
        p.setColor(withAlpha(accent, (int) (46 * presence)));
        c.drawPath(needlePath, p);

        p.setStyle(Paint.Style.FILL);
        p.setShader(needleShader);
        p.setAlpha((int) (255 * presence));
        c.drawPath(needlePath, p);
        p.setAlpha(255);
        p.setShader(null);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.1f * density);
        p.setColor(withAlpha(onCard(), (int) (95 * presence)));
        c.drawPath(needlePath, p);

        // A single live dot on the rim where the needle is aimed. The cone
        // already carries the direction; a second arrowhead there read as a
        // detached object rather than part of the needle.
        p.setStyle(Paint.Style.FILL);
        float pulse = 0.5f + 0.5f * (float) Math.sin(time * 3.1f);
        p.setColor(withAlpha(accent, (int) ((70 + 70 * pulse) * presence)));
        c.drawCircle(cx, cy - R * 0.958f, 2.6f * density, p);

        c.restore();
    }

    private void drawHub(Canvas c, int accent) {
        float reveal = ease(clamp01((intro - 0.30f) / 0.40f));
        if (reveal <= 0.001f) return;

        float scale = reveal * clamp(hub.pos, 0.55f, 1.45f);
        float hubR = R * 0.062f * scale;

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.6f * density);
        p.setColor(withAlpha(accent, (int) (120f * (1f - ((time * 0.55f) % 1f)) * reveal)));
        c.drawCircle(cx, cy, hubR * (1f + 2.6f * ((time * 0.55f) % 1f)), p);

        p.setStyle(Paint.Style.FILL);
        p.setColor(palette.ink);
        c.drawCircle(cx, cy, hubR, p);

        p.setColor(withAlpha(accent, 235));
        c.drawCircle(cx, cy, hubR * 0.52f, p);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.8f * density);
        p.setColor(withAlpha(onCard(), 40));
        c.drawCircle(cx, cy, hubR * 0.92f, p);
    }

    // ---------------------------------------------------------------- paths

    private void buildPaths() {
        if (R <= 0f) return;

        // A thin spear, not a blade: long taper, narrow shoulders, and a tail
        // short enough that the hub caps it instead of a spade poking through.
        float len = R * 0.780f;
        float w = R * 0.086f;

        float tipY = cy - len;
        float shoulderY = cy - len * 0.44f;
        // The tail stops inside the hub so no tab pokes out behind it.
        float tailY = cy + len * 0.072f;
        float notchY = tailY - len * 0.042f;
        float waist = w * 0.40f;

        needlePath.reset();
        needlePath.moveTo(cx, tipY);
        needlePath.lineTo(cx + w, shoulderY);
        needlePath.lineTo(cx + waist, shoulderY);
        needlePath.lineTo(cx + waist, tailY);
        needlePath.lineTo(cx, notchY);
        needlePath.lineTo(cx - waist, tailY);
        needlePath.lineTo(cx - waist, shoulderY);
        needlePath.lineTo(cx - w, shoulderY);
        needlePath.close();


    }

    private void rebuildShaders() {
        if (R <= 0f) return;
        int accent = accentColor();
        shaderQ = qualityNow();

        haloShader = new RadialGradient(cx, cy, R * 1.06f,
                new int[]{withAlpha(accent, 46), withAlpha(accent, 14), withAlpha(accent, 0)},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);

        // Soft floor instead of a hard disc: a radial fade has no visible edge.
        floorShader = new RadialGradient(cx, cy, R * 0.63f,
                new int[]{withAlpha(palette.floor, 190), withAlpha(palette.floor, 110),
                        withAlpha(palette.floor, 0)},
                new float[]{0f, 0.72f, 1f}, Shader.TileMode.CLAMP);

        // Five stops give the sweep a crisp nose and a long soft tail.
        sweepShader = new SweepGradient(cx, cy,
                new int[]{withAlpha(accent, 0), withAlpha(accent, 0),
                        withAlpha(accent, 20), withAlpha(accent, 84), withAlpha(accent, 8)},
                new float[]{0f, 0.60f, 0.895f, 0.985f, 1f});

        float len = R * 0.780f;
        needleShader = new LinearGradient(cx, cy - len, cx, cy + len * 0.22f,
                new int[]{0xFFFFFFFF, accent, blend(accent, 0xFF000000, 0.42f)},
                new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP);
    }

    // ---------------------------------------------------------------- helpers

    private float dialNow() {
        return dial.pos;
    }

    /** Ink that sits on top of the dial face, for both themes. */
    private int onCard() {
        return palette.dark ? 0xFFFFFFFF : 0xFF10131A;
    }

    private int accentColor() {
        float q = qualityNow();
        if (q >= 0.5f) return blend(C_AMBER, C_GREEN, (q - 0.5f) * 2f);
        return blend(C_RED, C_AMBER, q * 2f);
    }

    private static float ease(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static float clamp(float v, float lo, float hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static float norm180(float a) {
        float x = a % 360f;
        if (x > 180f) x -= 360f;
        if (x < -180f) x += 360f;
        return x;
    }

    private static float norm360(float a) {
        float x = a % 360f;
        if (x < 0f) x += 360f;
        return x;
    }

    /** Target angle expressed so the spring takes the shortest way round. */
    private static float nearest(float from, float to) {
        return from + norm180(to - from);
    }

    private static int withAlpha(int color, int alpha) {
        if (alpha < 0) alpha = 0;
        if (alpha > 255) alpha = 255;
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private static int blend(int c1, int c2, float t) {
        if (t <= 0f) return c1;
        if (t >= 1f) return c2;
        int a = (int) (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * t);
        int r = (int) (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t);
        int g = (int) (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t);
        int b = (int) (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t);
        return Color.argb(a, r, g, b);
    }

    private static final class Ripple {
        float age;
        float strength;
    }

    private static final class Spark {
        float angle;
        float radius;
        float rise;
        float drift;
        float speed;
        float size;
        float life;
    }

    private static final class Dust {
        float x;
        float y;
        float r;
        float base;
        float rate;
        float phase;
    }
}
