package com.frank.shakelight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

public class ShakeService extends Service implements SensorEventListener,
        SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String CHANNEL = "shake_light";

    private SensorManager sensorManager;
    private CameraManager cameraManager;
    private String cameraId;
    private SharedPreferences prefs;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean torchOn = false;
    private Sensor accel;
    private final Handler handler = new Handler(Looper.getMainLooper());
    public static volatile boolean running = false;

    // Some phones stop sending sensor data when the screen turns off.
    // Re-registering the sensor right after screen-off brings it back.
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            handler.postDelayed(() -> registerSensor(), 400);
        }
    };

    // Shake detection state
    private final float[] gravity = new float[3];
    private boolean gravityReady = false;
    private float threshold = 14f;      // m/s^2 of motion (gravity removed)
    private long lastPeakTime = 0;
    private int peakCount = 0;
    private int lastPeakSign = 0;
    private long lastToggleTime = 0;

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override public void onTorchModeChanged(String id, boolean enabled) {
            if (id.equals(cameraId)) torchOn = enabled;
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(Torch.PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(this);
        updateThreshold();

        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        cameraId = Torch.findFlashCamera(cameraManager);
        if (cameraId != null) cameraManager.registerTorchCallback(torchCallback, null);

        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        // Prefer the "wake-up" accelerometer: it keeps reporting while the phone sleeps.
        accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true);
        if (accel == null) accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        registerSensor();

        IntentFilter sf = new IntentFilter();
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        sf.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, sf, Context.RECEIVER_EXPORTED);
        else registerReceiver(screenReceiver, sf);
        running = true;

        // Keeps shake detection working while the screen is off.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeLight::shake");
        wakeLock.acquire();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Shake Light", NotificationManager.IMPORTANCE_MIN));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = b.setContentTitle("Shake Light চালু আছে")
                .setContentText("স্ক্রিন বন্ধ থাকলেও ফোন ঝাঁকালে লাইট জ্বলবে/নিভবে")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
        return START_STICKY;
    }

    private void registerSensor() {
        if (accel == null) return;
        sensorManager.unregisterListener(this);
        gravityReady = false;
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME, 0);
    }

    /** App swiped away from recents: bring the service back a second later. */
    @Override public void onTaskRemoved(Intent rootIntent) {
        if (getSharedPreferences(Torch.PREFS, MODE_PRIVATE).getBoolean(Torch.KEY_ENABLED, false)) {
            Intent i = new Intent(this, ShakeService.class);
            PendingIntent pi = Build.VERSION.SDK_INT >= 26
                    ? PendingIntent.getForegroundService(this, 7, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                    : PendingIntent.getService(this, 7, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000, pi);
        }
        super.onTaskRemoved(rootIntent);
    }

    static void start(Context c) {
        Intent i = new Intent(c, ShakeService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (Torch.KEY_SENSITIVITY.equals(key)) updateThreshold();
    }

    /** Sensitivity 0..100 -> needs 22 m/s^2 (hard shake) down to 6 m/s^2 (light flick). */
    private void updateThreshold() {
        int s = prefs.getInt(Torch.KEY_SENSITIVITY, 60);
        threshold = 22f - (s / 100f) * 16f;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        // Separate gravity from real hand motion with a low-pass filter.
        final float alpha = 0.8f;
        if (!gravityReady) {
            System.arraycopy(e.values, 0, gravity, 0, 3);
            gravityReady = true;
            return;
        }
        float lx = 0, ly = 0, lz = 0;
        for (int i = 0; i < 3; i++) gravity[i] = alpha * gravity[i] + (1 - alpha) * e.values[i];
        lx = e.values[0] - gravity[0];
        ly = e.values[1] - gravity[1];
        lz = e.values[2] - gravity[2];

        // Use the dominant axis so a back-and-forth shake shows up as sign changes.
        float ax = Math.abs(lx), ay = Math.abs(ly), az = Math.abs(lz);
        float dom = ax >= ay && ax >= az ? lx : (ay >= az ? ly : lz);
        float mag = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (mag < threshold) return;

        long now = System.currentTimeMillis();
        if (now - lastToggleTime < 700) return;              // short cooldown after a toggle
        int sign = dom >= 0 ? 1 : -1;

        if (now - lastPeakTime > 500) {                      // too slow: start over
            peakCount = 1;
            lastPeakSign = sign;
            lastPeakTime = now;
            return;
        }
        if (sign != lastPeakSign && now - lastPeakTime > 40) { // direction flipped = one shake stroke
            peakCount++;
            lastPeakSign = sign;
            lastPeakTime = now;
        }
        if (peakCount >= 3) {                                 // forth-back-forth = a real shake
            peakCount = 0;
            lastToggleTime = now;
            Torch.set(this, cameraManager, cameraId, !torchOn);
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        sensorManager.unregisterListener(this);
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        if (cameraId != null) cameraManager.unregisterTorchCallback(torchCallback);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
