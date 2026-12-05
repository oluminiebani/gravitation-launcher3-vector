package com.gravitation.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

final class GravityEngine implements SensorEventListener {

    private static final String TAG = "GravitationHook";
    private static final float GRAVITY_SCALE = 2600f; // px/s^2 per G
    private static final float FRICTION = 0.985f;
    private static final float WALL_BOUNCE = 0.35f;
    private static final float MAX_VELOCITY = 5200f;
    private static final long RESTORE_DURATION_MS = 450L;

    private static final int COLLISION_ITERATIONS = 8;
    private static final float COLLISION_PADDING = 2f;
    private static final float RESTITUTION = 0.35f;
    private static final float TANGENTIAL_FRICTION = 0.88f;
    private static final float POSITION_SLOP = 0.1f;
    private static final float POSITION_CORRECTION_PERCENT = 1.0f;

    private final List<View> targets = new ArrayList<>();
    private final ArrayList<Body> bodies = new ArrayList<>();
    private final IdentityHashMap<View, ViewState> states = new IdentityHashMap<>();
    private Choreographer choreographer;
    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            tick(frameTimeNanos);
        }
    };

    private SensorManager sensorManager;
    private Sensor gravitySensor;
    private Sensor accelSensor;
    private Display display;

    private volatile boolean active;
    private boolean frameScheduled;
    private long lastFrameNanos;
    private float gravityX;
    private float gravityY;
    private long lastSensorLogAt;
    private ValueAnimator restoreAnimator;

    void attach(SensorManager sm, Display d) {
        this.sensorManager = sm;
        this.display = d;
        if (sm == null) {
            GLog.e(TAG, "GravityEngine.attach: SensorManager is null");
            return;
        }
        gravitySensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY);
        accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        GLog.i(TAG, "GravityEngine.attach: gravitySensor=" + (gravitySensor != null)
                + " accelSensor=" + (accelSensor != null)
                + " display=" + (d != null));
    }

    void setTargets(List<View> newTargets) {
        if (active) return;
        targets.clear();
        for (View v : newTargets) {
            if (v != null) targets.add(v);
        }
        GLog.i(TAG, "GravityEngine.setTargets: " + targets.size());
    }

    void addTargetsIfMissing(List<View> newTargets) {
        if (!active || newTargets == null || newTargets.isEmpty()) return;
        int added = 0;
        for (View v : newTargets) {
            if (v == null) continue;
            if (containsTarget(v)) continue;
            try {
                if (v.getParent() == null || v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                if (states.containsKey(v)) continue;
                ViewState st = new ViewState(v);
                states.put(v, st);
                bodies.add(new Body(v, st));
                targets.add(v);
                added++;
            } catch (Throwable t) {
                GLog.e(TAG, "addTargetsIfMissing failed for view", t);
            }
        }
        if (added > 0) {
            GLog.i(TAG, "GravityEngine.addTargetsIfMissing: added=" + added + " total=" + bodies.size());
        }
    }

    private boolean containsTarget(View v) {
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i) == v) return true;
        }
        return false;
    }

    boolean isActive() {
        return active;
    }

    void activate() {
        if (active) return;
        if (targets.isEmpty()) {
            GLog.e(TAG, "GravityEngine.activate skipped: no targets");
            return;
        }
        ensureChoreographer();
        cancelRestore();
        captureStates();
        active = true;
        registerMotionSensors();
        lastFrameNanos = 0L;
        scheduleFrame();
        GLog.i(TAG, "GravityEngine.activate: gravity ON, targets=" + targets.size() + " bodies=" + bodies.size());
    }

    void deactivateAndRestore() {
        if (!active && states.isEmpty() && restoreAnimator == null) return;
        active = false;
        unscheduleFrame();
        unregisterMotionSensors();
        startRestoreAnimation();
        GLog.i(TAG, "GravityEngine.deactivateAndRestore: gravity OFF");
    }

    void onPause() {
        if (active || !states.isEmpty() || restoreAnimator != null) {
            GLog.i(TAG, "GravityEngine.onPause: restoring and releasing");
            active = false;
            unscheduleFrame();
            unregisterMotionSensors();
            cancelRestore();
            restoreImmediately();
        } else {
            unregisterMotionSensors();
            unscheduleFrame();
        }
    }

    void onResume() {
    }

    void onDestroy() {
        GLog.i(TAG, "GravityEngine.onDestroy");
        active = false;
        unscheduleFrame();
        unregisterMotionSensors();
        cancelRestore();
        restoreImmediately();
        targets.clear();
        bodies.clear();
    }

    private void ensureChoreographer() {
        if (choreographer != null) return;
        try {
            choreographer = Choreographer.getInstance();
        } catch (Throwable t) {
            GLog.e(TAG, "Choreographer unavailable", t);
        }
    }

    private void registerMotionSensors() {
        if (sensorManager == null) return;
        try {
            Sensor s = gravitySensor != null ? gravitySensor : accelSensor;
            if (s != null) {
                boolean ok = sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME);
                GLog.i(TAG, "GravityEngine.registerMotionSensors: " + s.getType() + " ok=" + ok);
            } else {
                GLog.e(TAG, "GravityEngine.registerMotionSensors: no motion sensor");
            }
        } catch (Throwable t) {
            GLog.e(TAG, "motion sensor register failed", t);
        }
    }

    private void unregisterMotionSensors() {
        if (sensorManager == null) return;
        try {
            sensorManager.unregisterListener(this);
        } catch (Throwable ignored) {
        }
    }

    private void captureStates() {
        states.clear();
        bodies.clear();
        for (int i = 0; i < targets.size(); i++) {
            View v = targets.get(i);
            try {
                if (v == null || v.getParent() == null) continue;
                if (v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                ViewState st = new ViewState(v);
                states.put(v, st);
                bodies.add(new Body(v, st));
            } catch (Throwable t) {
                GLog.e(TAG, "capture state failed", t);
            }
        }
        GLog.i(TAG, "GravityEngine.captureStates: captured=" + states.size());
    }

    private void scheduleFrame() {
        if (frameScheduled || !active) return;
        ensureChoreographer();
        if (choreographer == null) return;
        try {
            choreographer.postFrameCallback(frameCallback);
            frameScheduled = true;
        } catch (Throwable t) {
            frameScheduled = false;
            GLog.e(TAG, "postFrame failed", t);
        }
    }

    private void unscheduleFrame() {
        if (!frameScheduled) return;
        try {
            if (choreographer != null) choreographer.removeFrameCallback(frameCallback);
        } catch (Throwable ignored) {
        }
        frameScheduled = false;
        lastFrameNanos = 0L;
    }

    private void tick(long frameTimeNanos) {
        frameScheduled = false;
        if (!active) return;
        if (lastFrameNanos == 0L) {
            lastFrameNanos = frameTimeNanos;
            scheduleFrame();
            return;
        }
        float dt = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
        lastFrameNanos = frameTimeNanos;
        if (dt <= 0f || dt > 0.1f) dt = 0.016f;

        final float ax = gravityX * GRAVITY_SCALE;
        final float ay = gravityY * GRAVITY_SCALE;

        int moved = 0;
        for (int i = 0; i < bodies.size(); i++) {
            Body b = bodies.get(i);
            View v = b.view;
            ViewState st = b.state;
            if (v == null || st == null) continue;
            try {
                if (v.getParent() == null || v.getWidth() == 0 || v.getHeight() == 0) continue;

                st.velocityX = clamp((st.velocityX + ax * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);
                st.velocityY = clamp((st.velocityY + ay * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);

                float nx = v.getTranslationX() + st.velocityX * dt;
                float ny = v.getTranslationY() + st.velocityY * dt;

                nx = clampToBoundsX(v, nx, st);
                ny = clampToBoundsY(v, ny, st);

                v.setTranslationX(nx);
                v.setTranslationY(ny);
                v.setRotation(st.rotation + clamp(st.velocityX * 0.01f, -12f, 12f));
                moved++;
            } catch (Throwable ignored) {
            }
        }

        resolveCollisions(COLLISION_ITERATIONS);

        if (moved == 0) {
            GLog.d(TAG, "GravityEngine.tick: no movable views this frame");
        }
        scheduleFrame();
    }

    private float clampToBoundsX(View v, float nx, ViewState st) {
        int pw;
        ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) {
            pw = ((ViewGroup) parent).getWidth();
        } else {
            View root = v.getRootView();
            pw = root != null ? root.getWidth() : v.getWidth();
        }
        float leftLimit = -v.getLeft() + 2f;
        float rightLimit = (pw - (v.getLeft() + v.getWidth())) - 2f;
        if (rightLimit < leftLimit) {
            float mid = (leftLimit + rightLimit) / 2f;
            leftLimit = mid;
            rightLimit = mid;
        }
        if (nx < leftLimit) {
            nx = leftLimit;
            st.velocityX = -st.velocityX * WALL_BOUNCE;
        } else if (nx > rightLimit) {
            nx = rightLimit;
            st.velocityX = -st.velocityX * WALL_BOUNCE;
        }
        return nx;
    }

    private float clampToBoundsY(View v, float ny, ViewState st) {
        int ph;
        ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) {
            ph = ((ViewGroup) parent).getHeight();
        } else {
            View root = v.getRootView();
            ph = root != null ? root.getHeight() : v.getHeight();
        }
        float topLimit = -v.getTop() + 2f;
        float bottomLimit = (ph - (v.getTop() + v.getHeight())) - 2f;
        if (bottomLimit < topLimit) {
            float mid = (topLimit + bottomLimit) / 2f;
            topLimit = mid;
            bottomLimit = mid;
        }
        if (ny < topLimit) {
            ny = topLimit;
            st.velocityY = -st.velocityY * WALL_BOUNCE;
        } else if (ny > bottomLimit) {
            ny = bottomLimit;
            st.velocityY = -st.velocityY * WALL_BOUNCE;
        }
        return ny;
    }

    private void resolveCollisions(int iterations) {
        final int size = bodies.size();
        if (size < 2) return;
        for (int iter = 0; iter < iterations; iter++) {
            boolean anyOverlap = false;
            for (int i = 0; i < size; i++) {
                Body a = bodies.get(i);
                View va = a.view;
                ViewState sa = a.state;
                if (va == null || sa == null || va.getParent() == null) continue;
                float aw = va.getWidth() * va.getScaleX();
                float ah = va.getHeight() * va.getScaleY();
                if (aw <= 0f || ah <= 0f) continue;
                float aHalfW = aw * 0.5f;
                float aHalfH = ah * 0.5f;
                float acx = va.getLeft() + va.getTranslationX() + va.getWidth() * 0.5f;
                float acy = va.getTop() + va.getTranslationY() + va.getHeight() * 0.5f;

                for (int j = i + 1; j < size; j++) {
                    Body b = bodies.get(j);
                    View vb = b.view;
                    ViewState sb = b.state;
                    if (vb == null || sb == null || vb.getParent() == null) continue;
                    // Only collide items in the same parent coordinate space.
                    if (va.getParent() != vb.getParent()) continue;

                    float bw = vb.getWidth() * vb.getScaleX();
                    float bh = vb.getHeight() * vb.getScaleY();
                    if (bw <= 0f || bh <= 0f) continue;
                    float bHalfW = bw * 0.5f;
                    float bHalfH = bh * 0.5f;
                    float bcx = vb.getLeft() + vb.getTranslationX() + vb.getWidth() * 0.5f;
                    float bcy = vb.getTop() + vb.getTranslationY() + vb.getHeight() * 0.5f;

                    float dx = bcx - acx;
                    float dy = bcy - acy;
                    float overlapX = (aHalfW + bHalfW + COLLISION_PADDING) - Math.abs(dx);
                    if (overlapX <= 0f) continue;
                    float overlapY = (aHalfH + bHalfH + COLLISION_PADDING) - Math.abs(dy);
                    if (overlapY <= 0f) continue;
                    anyOverlap = true;

                    float nx;
                    float ny;
                    float penetration;
                    if (overlapX < overlapY) {
                        penetration = overlapX;
                        nx = dx >= 0f ? 1f : -1f;
                        ny = 0f;
                    } else {
                        penetration = overlapY;
                        nx = 0f;
                        ny = dy >= 0f ? 1f : -1f;
                    }

                    // Degenerate center overlap: push apart by velocity/axis hint.
                    if (Math.abs(dx) < 0.001f && Math.abs(dy) < 0.001f) {
                        nx = (sa.velocityX - sb.velocityX) >= 0f ? -1f : 1f;
                        ny = 0.2f;
                        float nlen = (float) Math.sqrt(nx * nx + ny * ny);
                        if (nlen > 0f) {
                            nx /= nlen;
                            ny /= nlen;
                        }
                    }

                    float invMassA = a.invMass;
                    float invMassB = b.invMass;
                    float invMassSum = invMassA + invMassB;
                    if (invMassSum <= 0f) continue;

                    float correctionMag = Math.max(penetration - POSITION_SLOP, 0f) / invMassSum * POSITION_CORRECTION_PERCENT;
                    float moveAx = -correctionMag * invMassA * nx;
                    float moveAy = -correctionMag * invMassA * ny;
                    float moveBx = correctionMag * invMassB * nx;
                    float moveBy = correctionMag * invMassB * ny;

                    if (moveAx != 0f || moveAy != 0f) {
                        va.setTranslationX(clampToBoundsX(va, va.getTranslationX() + moveAx, sa));
                        va.setTranslationY(clampToBoundsY(va, va.getTranslationY() + moveAy, sa));
                    }
                    if (moveBx != 0f || moveBy != 0f) {
                        vb.setTranslationX(clampToBoundsX(vb, vb.getTranslationX() + moveBx, sb));
                        vb.setTranslationY(clampToBoundsY(vb, vb.getTranslationY() + moveBy, sb));
                    }

                    float rvx = sb.velocityX - sa.velocityX;
                    float rvy = sb.velocityY - sa.velocityY;
                    float velAlongNormal = rvx * nx + rvy * ny;
                    if (velAlongNormal > 0f) {
                        continue; // separating
                    }

                    float impulseScalar = -(1f + RESTITUTION) * velAlongNormal / invMassSum;
                    float impulseX = impulseScalar * nx;
                    float impulseY = impulseScalar * ny;

                    sa.velocityX -= impulseX * invMassA;
                    sa.velocityY -= impulseY * invMassA;
                    sb.velocityX += impulseX * invMassB;
                    sb.velocityY += impulseY * invMassB;

                    // Tangential friction to reduce jitter/sliding pile-ups.
                    float tx = -ny;
                    float ty = nx;
                    float velAlongTangent = rvx * tx + rvy * ty;
                    float frictionImpulse = -velAlongTangent / invMassSum * (1f - TANGENTIAL_FRICTION);
                    float fImpulseX = frictionImpulse * tx;
                    float fImpulseY = frictionImpulse * ty;
                    sa.velocityX -= fImpulseX * invMassA;
                    sa.velocityY -= fImpulseY * invMassA;
                    sb.velocityX += fImpulseX * invMassB;
                    sb.velocityY += fImpulseY * invMassB;

                    sa.velocityX = clamp(sa.velocityX, -MAX_VELOCITY, MAX_VELOCITY);
                    sa.velocityY = clamp(sa.velocityY, -MAX_VELOCITY, MAX_VELOCITY);
                    sb.velocityX = clamp(sb.velocityX, -MAX_VELOCITY, MAX_VELOCITY);
                    sb.velocityY = clamp(sb.velocityY, -MAX_VELOCITY, MAX_VELOCITY);
                }
            }
            if (!anyOverlap) break;
        }
    }

    private void startRestoreAnimation() {
        cancelRestore();
        if (states.isEmpty()) return;

        final IdentityHashMap<View, float[]> from = new IdentityHashMap<>();
        for (int i = 0; i < bodies.size(); i++) {
            Body b = bodies.get(i);
            View v = b.view;
            ViewState st = b.state;
            if (v == null || st == null) continue;
            try {
                from.put(v, new float[]{
                        v.getTranslationX(), v.getTranslationY(),
                        v.getRotation(), v.getRotationX(), v.getRotationY(),
                        v.getScaleX(), v.getScaleY(), v.getAlpha()
                });
            } catch (Throwable ignored) {
            }
        }
        // include any states not in bodies (safety)
        if (from.isEmpty()) {
            for (Map.Entry<View, ViewState> entry : states.entrySet()) {
                View v = entry.getKey();
                ViewState st = entry.getValue();
                if (v == null || st == null) continue;
                try {
                    from.put(v, new float[]{
                            v.getTranslationX(), v.getTranslationY(),
                            v.getRotation(), v.getRotationX(), v.getRotationY(),
                            v.getScaleX(), v.getScaleY(), v.getAlpha()
                    });
                } catch (Throwable ignored) {
                }
            }
        }

        restoreAnimator = ValueAnimator.ofFloat(0f, 1f);
        restoreAnimator.setDuration(RESTORE_DURATION_MS);
        restoreAnimator.setInterpolator(new DecelerateInterpolator(1.5f));
        restoreAnimator.addUpdateListener(anim -> {
            float t = (float) anim.getAnimatedValue();
            for (Map.Entry<View, ViewState> entry : states.entrySet()) {
                View v = entry.getKey();
                ViewState st = entry.getValue();
                float[] f = from.get(v);
                if (v == null || st == null || f == null) continue;
                try {
                    v.setTranslationX(lerp(f[0], st.translationX, t));
                    v.setTranslationY(lerp(f[1], st.translationY, t));
                    v.setRotation(lerp(f[2], st.rotation, t));
                    v.setRotationX(lerp(f[3], st.rotationX, t));
                    v.setRotationY(lerp(f[4], st.rotationY, t));
                    v.setScaleX(lerp(f[5], st.scaleX, t));
                    v.setScaleY(lerp(f[6], st.scaleY, t));
                    v.setAlpha(lerp(f[7], st.alpha, t));
                } catch (Throwable ignored) {
                }
            }
        });
        restoreAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                finishRestore();
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                finishRestore();
            }
        });
        restoreAnimator.start();
        GLog.i(TAG, "GravityEngine.startRestoreAnimation: views=" + from.size());
    }

    private void finishRestore() {
        restoreImmediately();
        restoreAnimator = null;
    }

    private void restoreImmediately() {
        for (Map.Entry<View, ViewState> entry : states.entrySet()) {
            View v = entry.getKey();
            ViewState st = entry.getValue();
            if (v == null || st == null) continue;
            try {
                v.setTranslationX(st.translationX);
                v.setTranslationY(st.translationY);
                v.setRotation(st.rotation);
                v.setRotationX(st.rotationX);
                v.setRotationY(st.rotationY);
                v.setScaleX(st.scaleX);
                v.setScaleY(st.scaleY);
                v.setAlpha(st.alpha);
            } catch (Throwable ignored) {
            }
        }
        states.clear();
        bodies.clear();
    }

    private void cancelRestore() {
        if (restoreAnimator != null) {
            try {
                restoreAnimator.cancel();
            } catch (Throwable ignored) {
            }
            restoreAnimator = null;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 3) return;
        try {
            float x = event.values[0];
            float y = event.values[1];
            float[] mapped = mapToScreen(x, y);
            this.gravityX = -mapped[0] / SensorManager.GRAVITY_EARTH;
            this.gravityY = mapped[1] / SensorManager.GRAVITY_EARTH;
            this.gravityX = clamp(this.gravityX, -1.5f, 1.5f);
            this.gravityY = clamp(this.gravityY, -1.5f, 1.5f);
            long now = SystemClock.uptimeMillis();
            if (now - lastSensorLogAt > 1500L) {
                lastSensorLogAt = now;
                GLog.d(TAG, "GravityEngine.sensor: gx=" + gravityX + " gy=" + gravityY);
            }
        } catch (Throwable ignored) {
        }
    }

    private float[] mapToScreen(float x, float y) {
        int rotation = Surface.ROTATION_0;
        try {
            if (display != null) rotation = display.getRotation();
        } catch (Throwable ignored) {
        }
        float sx;
        float sy;
        switch (rotation) {
            case Surface.ROTATION_90:
                sx = -y;
                sy = x;
                break;
            case Surface.ROTATION_180:
                sx = -x;
                sy = -y;
                break;
            case Surface.ROTATION_270:
                sx = y;
                sy = -x;
                break;
            case Surface.ROTATION_0:
            default:
                sx = x;
                sy = y;
                break;
        }
        return new float[]{sx, sy};
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static final class Body {
        final View view;
        final ViewState state;
        final float invMass;

        Body(View view, ViewState state) {
            this.view = view;
            this.state = state;
            float w = Math.max(1f, view.getWidth() * view.getScaleX());
            float h = Math.max(1f, view.getHeight() * view.getScaleY());
            float area = w * h;
            float inv = 1f / area;
            // Make large widgets/panels heavier so icons move more.
            String name = "";
            try {
                name = view.getClass().getName();
            } catch (Throwable ignored) {
            }
            String lower = name.toLowerCase();
            boolean heavy = lower.contains("widgethostview") || lower.contains("qsb")
                    || lower.contains("smartspace") || lower.contains("workspace")
                    || lower.contains("hotseat") || lower.contains("search")
                    || (w > dp(view, 180) && h > dp(view, 100));
            if (heavy) {
                inv *= 0.20f;
            } else if (lower.contains("folder")) {
                inv *= 0.85f;
            }
            this.invMass = inv;
        }

        private static float dp(View v, float dp) {
            try {
                return dp * v.getResources().getDisplayMetrics().density;
            } catch (Throwable ignored) {
                return dp * 3f;
            }
        }
    }
}
