package com.gravitation.launcher;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import de.robv.android.xposed.XposedBridge;

final class ShakeDetector implements SensorEventListener {

    interface Listener {
        void onShake();
    }

    private static final float SHAKE_THRESHOLD_G = 2.2f;
    private static final long SHAKE_SLOP_MS = 800L;
    private static final long SHAKE_WINDOW_MS = 500L;
    private static final int SHAKE_COUNT_REQUIRED = 2;

    private final Listener listener;
    private long lastShakeTimestamp;
    private long shakeWindowStart;
    private int shakeCount;

    ShakeDetector(Listener listener) {
        this.listener = listener;
    }

    void register(SensorManager sensorManager) {
        if (sensorManager == null) return;
        Sensor accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null) {
            XposedBridge.log("Gravitation: no accelerometer sensor found");
            return;
        }
        try {
            sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI);
        } catch (Throwable t) {
            XposedBridge.log("Gravitation: failed to register shake listener: " + t);
        }
    }

    void unregister(SensorManager sensorManager) {
        if (sensorManager == null) return;
        try {
            sensorManager.unregisterListener(this);
        } catch (Throwable t) {
            XposedBridge.log("Gravitation: failed to unregister shake listener: " + t);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 3) return;
        try {
            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];

            float gX = x / SensorManager.GRAVITY_EARTH;
            float gY = y / SensorManager.GRAVITY_EARTH;
            float gZ = z / SensorManager.GRAVITY_EARTH;

            float gForce = (float) Math.sqrt(gX * gX + gY * gY + gZ * gZ);
            if (gForce < SHAKE_THRESHOLD_G) return;

            long now = System.currentTimeMillis();
            if (lastShakeTimestamp != 0 && (now - lastShakeTimestamp) < 120L) {
                return; // debounce near-duplicate samples
            }
            lastShakeTimestamp = now;

            if (shakeWindowStart == 0 || (now - shakeWindowStart) > SHAKE_WINDOW_MS) {
                shakeWindowStart = now;
                shakeCount = 1;
            } else {
                shakeCount++;
            }

            if (shakeCount >= SHAKE_COUNT_REQUIRED && (now - (shakeWindowStart)) >= 0) {
                // enforce cooldown between toggles
                if (now - lastToggleAt < SHAKE_SLOP_MS) {
                    return;
                }
                lastToggleAt = now;
                shakeCount = 0;
                shakeWindowStart = 0;
                try {
                    listener.onShake();
                } catch (Throwable t) {
                    XposedBridge.log("Gravitation: shake callback error: " + t);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("Gravitation: shake sensor error: " + t);
        }
    }

    private long lastToggleAt;

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // no-op
    }
}
