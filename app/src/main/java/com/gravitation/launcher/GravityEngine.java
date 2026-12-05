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
    private static final float WALL_BOUNCE = 0.35f;
    private static final float MAX_VELOCITY = 5200f;
    private static final long RESTORE_DURATION_MS = 450L;

    private static final int COLLISION_ITERATIONS = 8;
    private static final float COLLISION_PADDING = 2f;
    private static final float RESTITUTION = 0.42f;
    private static final float TANGENTIAL_FRICTION = 0.90f;
    private static final float POSITION_SLOP = 0.2f;
    private static final float POSITION_CORRECTION_PERCENT = 0.85f;

    private final List<View> targets = new ArrayList<>();
    private final ArrayList<Body> bodies = new ArrayList<>();
    private final IdentityHashMap<View, ViewState> states = new IdentityHashMap<>();
    private final IdentityHashMap<ViewGroup, ClipState> clipStates = new IdentityHashMap<>();
    private final int[] rootLoc = new int[2];
    private final int[] tmpLoc = new int[2];
    private final Rect screenBounds = new Rect();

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
    private View rootView;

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
        if (bodies.isEmpty()) {
            GLog.e(TAG, "GravityEngine.activate skipped: no valid bodies after capture");
            restoreClipStates();
            return;
        }
        active = true;
        registerMotionSensors();
        lastFrameNanos = 0L;
        scheduleFrame();
        GLog.i(TAG, "GravityEngine.activate: gravity ON, targets=" + targets.size() + " bodies=" + bodies.size()
                + " screen=" + screenBounds);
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
        if (active || !states.isEmpty() || restoreAnimator != null || !clipStates.isEmpty()) {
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
        rootView = null;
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
        restoreClipStates(); // safety if previous run left state
        clipStates.clear();
        rootView = resolveRootView();
        updateScreenBounds();

        for (int i = 0; i < targets.size(); i++) {
            View v = targets.get(i);
            try {
                if (v == null || v.getParent() == null) continue;
                if (v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                if (isContainerConflict(v)) continue;
                ViewState st = new ViewState(v);
                states.put(v, st);
                Body b = new Body(v, st);
                captureBodyGeometry(b);
                bodies.add(b);
            } catch (Throwable t) {
                GLog.e(TAG, "capture state failed", t);
            }
        }

        // Disable clipping after we have final body list so only relevant ancestors are touched.
        for (int i = 0; i < bodies.size(); i++) {
            disableClipForAncestors(bodies.get(i).view);
        }

        GLog.i(TAG, "GravityEngine.captureStates: captured=" + states.size() + " clipGroups=" + clipStates.size());
    }

    private boolean isContainerConflict(View v) {
        try {
            if (!(v instanceof ViewGroup)) return false;
            String name = v.getClass().getName();
            // Never move whole hotseat/workspace/container blocks; their children are the actual items.
            if (name.endsWith(".Hotseat") || name.endsWith(".Workspace") || name.endsWith(".CellLayout")
                    || name.endsWith(".LauncherRootView") || name.endsWith(".DragLayer")) {
                return true;
            }
            // If this container already contains captured targets, skip the container to avoid double-move.
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < targets.size(); i++) {
                View t = targets.get(i);
                if (t == null || t == v) continue;
                if (isDescendantOf(t, v)) {
                    // keep container only if it is clearly a single widget/qsb view, not a layout container
                    String lower = name.toLowerCase();
                    boolean widgetContainer = lower.contains("qsbcontainer") || lower.contains("appwidgethostview")
                            || lower.contains("smartspace");
                    if (!widgetContainer) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isDescendantOf(View child, View possibleAncestor) {
        try {
            ViewParent p = child.getParent();
            while (p instanceof View) {
                if (p == possibleAncestor) return true;
                p = p.getParent();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private View resolveRootView() {
        for (int i = 0; i < targets.size(); i++) {
            View v = targets.get(i);
            if (v == null) continue;
            try {
                View root = v.getRootView();
                if (root != null) return root;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private void updateScreenBounds() {
        try {
            if (rootView != null && rootView.getWidth() > 0 && rootView.getHeight() > 0) {
                rootView.getLocationOnScreen(rootLoc);
                int left = rootLoc[0];
                int top = rootLoc[1];
                int right = left + rootView.getWidth();
                int bottom = top + rootView.getHeight();
                // Small inset so items remain visible/touchable at edges.
                int inset = dp(rootView, 2);
                screenBounds.set(left + inset, top + inset, right - inset, bottom - inset);
                if (screenBounds.width() < 20 || screenBounds.height() < 20) {
                    screenBounds.set(left, top, right, bottom);
                }
                return;
            }
        } catch (Throwable t) {
            GLog.e(TAG, "updateScreenBounds from root failed", t);
        }
        // Fallback: display metrics-like bounds from any target.
        screenBounds.set(0, 0, 1080, 1920);
        try {
            for (int i = 0; i < targets.size(); i++) {
                View v = targets.get(i);
                if (v == null) continue;
                View rv = v.getRootView();
                if (rv != null && rv.getWidth() > 0 && rv.getHeight() > 0) {
                    rv.getLocationOnScreen(rootLoc);
                    screenBounds.set(rootLoc[0], rootLoc[1], rootLoc[0] + rv.getWidth(), rootLoc[1] + rv.getHeight());
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void captureBodyGeometry(Body b) {
        View v = b.view;
        v.getLocationOnScreen(tmpLoc);
        float sx = tmpLoc[0];
        float sy = tmpLoc[1];
        // Base position in screen coords when translation is zero.
        b.baseScreenX = sx - v.getTranslationX();
        b.baseScreenY = sy - v.getTranslationY();
        b.halfW = Math.max(1f, (v.getWidth() * v.getScaleX()) * 0.5f);
        b.halfH = Math.max(1f, (v.getHeight() * v.getScaleY()) * 0.5f);
    }

    private void disableClipForAncestors(View v) {
        try {
            ViewParent p = v.getParent();
            while (p instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) p;
                saveAndDisableClip(vg);
                if (vg == rootView) break;
                p = vg.getParent();
            }
            if (rootView instanceof ViewGroup) {
                saveAndDisableClip((ViewGroup) rootView);
            }
        } catch (Throwable t) {
            GLog.e(TAG, "disableClipForAncestors failed", t);
        }
    }

    private void saveAndDisableClip(ViewGroup vg) {
        if (vg == null) return;
        if (!clipStates.containsKey(vg)) {
            ClipState st = new ClipState();
            try { st.clipChildren = vg.getClipChildren(); } catch (Throwable ignored) { st.clipChildren = true; }
            try { st.clipToPadding = vg.getClipToPadding(); } catch (Throwable ignored) { st.clipToPadding = true; }
            clipStates.put(vg, st);
        }
        try { vg.setClipChildren(false); } catch (Throwable ignored) {}
        try { vg.setClipToPadding(false); } catch (Throwable ignored) {}
        try { vg.invalidate(); } catch (Throwable ignored) {}
    }

    private void restoreClipStates() {
        if (clipStates.isEmpty()) return;
        for (Map.Entry<ViewGroup, ClipState> e : clipStates.entrySet()) {
            ViewGroup vg = e.getKey();
            ClipState st = e.getValue();
            if (vg == null || st == null) continue;
            try { vg.setClipChildren(st.clipChildren); } catch (Throwable ignored) {}
            try { vg.setClipToPadding(st.clipToPadding); } catch (Throwable ignored) {}
            try { vg.invalidate(); } catch (Throwable ignored) {}
        }
        clipStates.clear();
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

        updateScreenBounds();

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

                refreshBodyGeometry(b);

                st.velocityX = clamp((st.velocityX + ax * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);
                st.velocityY = clamp((st.velocityY + ay * dt) * FRICTION, -MAX_VELOCITY, MAX_VELOCITY);

                float nx = v.getTranslationX() + st.velocityX * dt;
                float ny = v.getTranslationY() + st.velocityY * dt;

                nx = clampToScreenX(b, nx, st);
                ny = clampToScreenY(b, ny, st);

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

    private void refreshBodyGeometry(Body b) {
        View v = b.view;
        b.halfW = Math.max(1f, (v.getWidth() * Math.abs(v.getScaleX())) * 0.5f);
        b.halfH = Math.max(1f, (v.getHeight() * Math.abs(v.getScaleY())) * 0.5f);
    }

    private float clampToScreenX(Body b, float tx, ViewState st) {
        float minTx = (screenBounds.left + b.halfW) - b.baseScreenX;
        float maxTx = (screenBounds.right - b.halfW) - b.baseScreenX;
        if (maxTx < minTx) {
            float mid = (minTx + maxTx) * 0.5f;
            minTx = mid;
            maxTx = mid;
        }
        if (tx < minTx) {
            tx = minTx;
            st.velocityX = -st.velocityX * WALL_BOUNCE;
        } else if (tx > maxTx) {
            tx = maxTx;
            st.velocityX = -st.velocityX * WALL_BOUNCE;
        }
        return tx;
    }

    private float clampToScreenY(Body b, float ty, ViewState st) {
        float minTy = (screenBounds.top + b.halfH) - b.baseScreenY;
        float maxTy = (screenBounds.bottom - b.halfH) - b.baseScreenY;
        if (maxTy < minTy) {
            float mid = (minTy + maxTy) * 0.5f;
            minTy = mid;
            maxTy = mid;
        }
        if (ty < minTy) {
            ty = minTy;
            st.velocityY = -st.velocityY * WALL_BOUNCE;
        } else if (ty > maxTy) {
            ty = maxTy;
            st.velocityY = -st.velocityY * WALL_BOUNCE;
        }
        return ty;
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
                refreshBodyGeometry(a);
                float acx = a.baseScreenX + va.getTranslationX();
                float acy = a.baseScreenY + va.getTranslationY();

                for (int j = i + 1; j < size; j++) {
                    Body b = bodies.get(j);
                    View vb = b.view;
                    ViewState sb = b.state;
                    if (vb == null || sb == null || vb.getParent() == null) continue;
                    refreshBodyGeometry(b);
                    float bcx = b.baseScreenX + vb.getTranslationX();
                    float bcy = b.baseScreenY + vb.getTranslationY();

                    float dx = bcx - acx;
                    float dy = bcy - acy;
                    float overlapX = (a.halfW + b.halfW + COLLISION_PADDING) - Math.abs(dx);
                    if (overlapX <= 0f) continue;
                    float overlapY = (a.halfH + b.halfH + COLLISION_PADDING) - Math.abs(dy);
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

                    if (Math.abs(dx) < 0.001f && Math.abs(dy) < 0.001f) {
                        nx = (sa.velocityX - sb.velocityX) >= 0f ? -1f : 1f;
                        ny = 0.15f;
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
                    if (correctionMag > 0f) {
                        float moveAx = -correctionMag * invMassA * nx;
                        float moveAy = -correctionMag * invMassA * ny;
                        float moveBx = correctionMag * invMassB * nx;
                        float moveBy = correctionMag * invMassB * ny;

                        if (moveAx != 0f || moveAy != 0f) {
                            va.setTranslationX(clampToScreenX(a, va.getTranslationX() + moveAx, sa));
                            va.setTranslationY(clampToScreenY(a, va.getTranslationY() + moveAy, sa));
                        }
                        if (moveBx != 0f || moveBy != 0f) {
                            vb.setTranslationX(clampToScreenX(b, vb.getTranslationX() + moveBx, sb));
                            vb.setTranslationY(clampToScreenY(b, vb.getTranslationY() + moveBy, sb));
                        }
                        // Update centers for following pairs in this iteration.
                        acx = a.baseScreenX + va.getTranslationX();
                        acy = a.baseScreenY + va.getTranslationY();
                    }

                    float rvx = sb.velocityX - sa.velocityX;
                    float rvy = sb.velocityY - sa.velocityY;
                    float velAlongNormal = rvx * nx + rvy * ny;
                    if (velAlongNormal <= 0f) {
                        float impulseScalar = -(1f + RESTITUTION) * velAlongNormal / invMassSum;
                        float impulseX = impulseScalar * nx;
                        float impulseY = impulseScalar * ny;
                        sa.velocityX -= impulseX * invMassA;
                        sa.velocityY -= impulseY * invMassA;
                        sb.velocityX += impulseX * invMassB;
                        sb.velocityY += impulseY * invMassB;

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
            }
            if (!anyOverlap) break;
        }
    }

    private void startRestoreAnimation() {
        cancelRestore();
        if (states.isEmpty()) {
            restoreClipStates();
            return;
        }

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
        restoreClipStates();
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

    private static int dp(View v, float dp) {
        try {
            return Math.round(dp * v.getResources().getDisplayMetrics().density);
        } catch (Throwable ignored) {
            return Math.round(dp * 3f);
        }
    }

    private static final class ClipState {
        boolean clipChildren = true;
        boolean clipToPadding = true;
    }

    private static final class Body {
        final View view;
        final ViewState state;
        final float invMass;
        float baseScreenX;
        float baseScreenY;
        float halfW;
        float halfH;

        Body(View view, ViewState state) {
            this.view = view;
            this.state = state;
            float w = Math.max(1f, view.getWidth() * Math.abs(view.getScaleX()));
            float h = Math.max(1f, view.getHeight() * Math.abs(view.getScaleY()));
            float area = w * h;
            float inv = 1f / area;
            String name = "";
            try {
                name = view.getClass().getName();
            } catch (Throwable ignored) {
            }
            String lower = name.toLowerCase();
            boolean heavy = lower.contains("widgethostview") || lower.contains("qsb")
                    || lower.contains("smartspace") || lower.contains("search")
                    || (w > dp(view, 180) && h > dp(view, 100));
            if (heavy) {
                inv *= 0.20f;
            } else if (lower.contains("folder")) {
                inv *= 0.85f;
            }
            this.invMass = inv;
        }
    }
}
