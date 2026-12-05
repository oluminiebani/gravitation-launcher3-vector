package com.gravitation.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Rect;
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
    private static final float BOUNCE = 0.35f;
    private static final float MAX_VELOCITY = 5200f;
    private static final long RESTORE_DURATION_MS = 450L;

    private final List<View> targets = new ArrayList<>();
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
        GLog.i(TAG, "GravityEngine.activate: gravity ON, targets=" + targets.size() + " states=" + states.size());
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
        for (View v : targets) {
            try {
                if (v == null || v.getParent() == null) continue;
                states.put(v, new ViewState(v));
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
        for (Map.Entry<View, ViewState> entry : states.entrySet()) {
            View v = entry.getKey();
            ViewState st = entry.getValue();
            if (v == null || st == null) continue;
            try {
                if (v.getParent() == null || v.getWidth() == 0 || v.getHeight() == 0) continue;

                st.velocityX = clamp((st.velocityX + ax * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);
                st.velocityY = clamp((st.velocityY + ay * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);

                float nx = v.getTranslationX() + st.velocityX * dt;
                float ny = v.getTranslationY() + st.velocityY * dt;

                Rect bounds = computeBounds(v);
                if (nx < bounds.left) {
                    nx = bounds.left;
                    st.velocityX = -st.velocityX * BOUNCE;
                } else if (nx > bounds.right) {
                    nx = bounds.right;
                    st.velocityX = -st.velocityX * BOUNCE;
                }
                if (ny < bounds.top) {
                    ny = bounds.top;
                    st.velocityY = -st.velocityY * BOUNCE;
                } else if (ny > bounds.bottom) {
                    ny = bounds.bottom;
                    st.velocityY = -st.velocityY * BOUNCE;
                }

                v.setTranslationX(nx);
                v.setTranslationY(ny);
                v.setRotation(st.rotation + clamp(st.velocityX * 0.01f, -12f, 12f));
                moved++;
            } catch (Throwable ignored) {
            }
        }
        if (moved == 0) {
            GLog.d(TAG, "GravityEngine.tick: no movable views this frame");
        }
        scheduleFrame();
    }

    private Rect computeBounds(View v) {
        ViewParent parent = v.getParent();
        int pw;
        int ph;
        if (parent instanceof ViewGroup) {
            ViewGroup p = (ViewGroup) parent;
            pw = p.getWidth();
            ph = p.getHeight();
        } else {
            View root = v.getRootView();
            pw = root != null ? root.getWidth() : v.getWidth();
            ph = root != null ? root.getHeight() : v.getHeight();
        }
        float leftLimit = -v.getLeft() + 2f;
        float topLimit = -v.getTop() + 2f;
        float rightLimit = (pw - (v.getLeft() + v.getWidth())) - 2f;
        float bottomLimit = (ph - (v.getTop() + v.getHeight())) - 2f;
        if (rightLimit < leftLimit) {
            float mid = (leftLimit + rightLimit) / 2f;
            leftLimit = mid;
            rightLimit = mid;
        }
        if (bottomLimit < topLimit) {
            float mid = (topLimit + bottomLimit) / 2f;
            topLimit = mid;
            bottomLimit = mid;
        }
        return new Rect((int) leftLimit, (int) topLimit, (int) rightLimit, (int) bottomLimit);
    }

    private void startRestoreAnimation() {
        cancelRestore();
        if (states.isEmpty()) return;

        final IdentityHashMap<View, float[]> from = new IdentityHashMap<>();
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
}
