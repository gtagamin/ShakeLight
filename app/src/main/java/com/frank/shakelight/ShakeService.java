package com.frank.shakelight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.IBinder;

public class ShakeService extends Service implements SensorEventListener {
    public static final String PREFS = "shake_prefs";
    public static final String KEY_SENSITIVITY = "sensitivity"; // 0..100, higher = needs less shake
    public static final String KEY_BRIGHTNESS = "brightness";   // 1..100 (Android 13+)
    private static final String CHANNEL = "shake_light";

    private SensorManager sensorManager;
    private CameraManager cameraManager;
    private String cameraId;
    private boolean torchOn = false;
    private long firstShakeTime = 0;
    private int shakeCount = 0;
    private long lastToggleTime = 0;

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override public void onTorchModeChanged(String id, boolean enabled) {
            if (id.equals(cameraId)) torchOn = enabled;
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        cameraId = findFlashCamera();
        if (cameraId != null) cameraManager.registerTorchCallback(torchCallback, null);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        Sensor acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc != null) sensorManager.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Shake Light", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setContentTitle("Shake Light চালু আছে")
                .setContentText("ফোন ঝাঁকালে লাইট জ্বলবে/নিভবে")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
        return START_STICKY;
    }

    private String findFlashCamera() {
        try {
            for (String id : cameraManager.getCameraIdList()) {
                Boolean flash = cameraManager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(flash)) return id;
            }
        } catch (CameraAccessException ignored) { }
        return null;
    }

    /** Sensitivity 0..100 maps to a g-force threshold of 3.5g (hard shake) down to 1.6g (light shake). */
    private float threshold() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        int s = p.getInt(KEY_SENSITIVITY, 50);
        return 3.5f - (s / 100f) * 1.9f;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        float gx = e.values[0] / SensorManager.GRAVITY_EARTH;
        float gy = e.values[1] / SensorManager.GRAVITY_EARTH;
        float gz = e.values[2] / SensorManager.GRAVITY_EARTH;
        double g = Math.sqrt(gx * gx + gy * gy + gz * gz);
        if (g < threshold()) return;

        long now = System.currentTimeMillis();
        if (now - lastToggleTime < 1200) return;          // cooldown after a toggle
        if (now - firstShakeTime > 700) {                 // start a new shake gesture
            firstShakeTime = now;
            shakeCount = 0;
        }
        shakeCount++;
        if (shakeCount >= 2) {                            // two jerks within 0.7s = a shake
            shakeCount = 0;
            lastToggleTime = now;
            toggleTorch();
        }
    }

    private void toggleTorch() {
        if (cameraId == null) return;
        try {
            boolean turnOn = !torchOn;
            if (turnOn && Build.VERSION.SDK_INT >= 33) {
                int max = cameraManager.getCameraCharacteristics(cameraId)
                        .get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                if (max > 1) {
                    int pct = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_BRIGHTNESS, 100);
                    int level = Math.max(1, Math.round(max * pct / 100f));
                    cameraManager.turnOnTorchWithStrengthLevel(cameraId, level);
                    return;
                }
            }
            cameraManager.setTorchMode(cameraId, turnOn);
        } catch (Exception ignored) { }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override public void onDestroy() {
        sensorManager.unregisterListener(this);
        if (cameraId != null) cameraManager.unregisterTorchCallback(torchCallback);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
