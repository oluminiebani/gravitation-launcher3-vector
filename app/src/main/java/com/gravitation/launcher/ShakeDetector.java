package com.gravitation.launcher;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

final class ShakeDetector implements SensorEventListener {

    interface Listener {
        void onShake();
    }

    private static final String TAG = "GravitationHook";
    // Real-device friendly: one deliberate shake toggles mode.
    private static final float SHAKE_THRESHOLD_G = 1.35f;
    private static final float SHAKE_DELTA_THRESHOLD_G = 0.85f;
    private static final long TOGGLE_COOLDOWN_MS = 1000L;
    private static final long SAMPLE_DEBOUNCE_MS = 120L;
    private static final long QUIET_RESET_MS = 700L;

    private final Listener listener;
    private long lastToggleAt;
    private long lastSampleAt;
    private long lastAboveAt;
    private float lastGForce = 1f;
    private int armedPeaks;

    ShakeDetector(Listener listener) {
        this.listener = listener;
    }

    void register(SensorManager sensorManager) {
        if (sensorManager == null) {
            GLog.e(TAG, "ShakeDetector.register: SensorManager is null");
            return;
        }
        Sensor accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null) {
            GLog.e(TAG, "ShakeDetector.register: TYPE_ACCELEROMETER not found");
            return;
        }
        try {
            boolean ok = sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME);
            GLog.i(TAG, "ShakeDetector.register: accelerometer registered=" + ok + " name=" + accel.getName());
        } catch (Throwable t) {
            GLog.e(TAG, "ShakeDetector.register failed", t);
        }
    }

    void unregister(SensorManager sensorManager) {
        if (sensorManager == null) return;
        try {
            sensorManager.unregisterListener(this);
            GLog.i(TAG, "ShakeDetector.unregister: ok");
        } catch (Throwable t) {
            GLog.e(TAG, "ShakeDetector.unregister failed", t);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 3) return;
        try {
            long now = SystemClock.uptimeMillis();
            if (lastSampleAt != 0 && (now - lastSampleAt) < SAMPLE_DEBOUNCE_MS) return;
            lastSampleAt = now;

            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];
            float gForce = (float) Math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH;
            float delta = Math.abs(gForce - lastGForce);
            lastGForce = gForce;

            if ((now - lastAboveAt) > QUIET_RESET_MS) {
                armedPeaks = 0;
            }

            boolean peak = gForce > SHAKE_THRESHOLD_G && delta > SHAKE_DELTA_THRESHOLD_G;
            if (!peak) return;

            if ((now - lastToggleAt) < TOGGLE_COOLDOWN_MS) {
                GLog.d(TAG, "ShakeDetector: peak ignored by cooldown g=" + gForce + " d=" + delta);
                return;
            }

            armedPeaks++;
            lastAboveAt = now;
            // One clear shake is enough; require one strong peak.
            if (armedPeaks >= 1) {
                lastToggleAt = now;
                armedPeaks = 0;
                GLog.i(TAG, "ShakeDetector: SHAKE detected g=" + gForce + " delta=" + delta);
                try {
                    listener.onShake();
                } catch (Throwable t) {
                    GLog.e(TAG, "ShakeDetector callback error", t);
                }
            }
        } catch (Throwable t) {
            GLog.e(TAG, "ShakeDetector.onSensorChanged error", t);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
