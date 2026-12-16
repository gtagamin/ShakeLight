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

    // Live numbers for the test panel in the app.
    static volatile float livePeak = 0, liveThreshold = 0;
    static volatile int liveStrokes = 0, liveRate = 0;
    static volatile boolean liveInPocket = false;
    static volatile long lastEventTime = 0, lastTriggerTime = 0;
    private long peakTime = 0, rateStart = 0;
    private int rateCount = 0;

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
    private float threshold = 14f;      // m/s^2 on one axis (gravity removed)
    private int strokes = 0;            // fast back-and-forth strokes seen so far
    private int strokeAxis = -1;
    private int lastSign = 0;
    private long lastStrokeTime = 0, firstStrokeTime = 0, lastToggleTime = 0;
    static final int NEEDED_STROKES = 3;           // right-left-right
    private static final long MAX_GAP_MS = 400;    // quick flips only; walking is slower and softer
    private static final long MAX_TOTAL_MS = 1500;

    // Pocket guard: ignore shakes while the proximity sensor is covered.
    private Sensor proximity;
    private volatile boolean inPocket = false;
    private final SensorEventListener proxListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            inPocket = e.values[0] < Math.min(3f, e.sensor.getMaximumRange());
            liveInPocket = inPocket;
        }
        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };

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
        proximity = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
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
        // Re-register proximity too, so a stale "covered" reading can't block shakes.
        if (proximity != null) {
            sensorManager.unregisterListener(proxListener);
            inPocket = false;
            liveInPocket = false;
            sensorManager.registerListener(proxListener, proximity, SensorManager.SENSOR_DELAY_NORMAL);
        }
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

    /** Sensitivity 0..100 -> how hard each stroke of the shake must be. */
    private void updateThreshold() {
        int s = prefs.getInt(Torch.KEY_SENSITIVITY, 50);
        threshold = 16f - (s / 100f) * 11f;   // 0% = 16, 50% = 10.5, 100% = 5 m/s^2
        liveThreshold = threshold;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        // Separate gravity from real hand motion with a low-pass filter.
        final float alpha = 0.9f;
        if (!gravityReady) {
            System.arraycopy(e.values, 0, gravity, 0, 3);
            gravityReady = true;
            return;
        }
        float[] lin = new float[3];
        for (int i = 0; i < 3; i++) {
            gravity[i] = alpha * gravity[i] + (1 - alpha) * e.values[i];
            lin[i] = e.values[i] - gravity[i];
        }
        long now = System.currentTimeMillis();
        // Live numbers for the app's test panel
        lastEventTime = now;
        rateCount++;
        if (now - rateStart >= 1000) { liveRate = rateCount; rateCount = 0; rateStart = now; }
        float m = Math.max(Math.abs(lin[0]), Math.max(Math.abs(lin[1]), Math.abs(lin[2])));
        if (m > livePeak || now - peakTime > 1500) { livePeak = m; peakTime = now; }
        liveStrokes = (now - lastStrokeTime <= MAX_GAP_MS) ? strokes : 0;

        if (now - lastToggleTime < 1000) return;              // cooldown after a toggle
        if (inPocket && prefs.getBoolean(Torch.KEY_POCKET, true)) { strokes = 0; return; }

        // A shake in progress has to stay on the same axis (e.g. left-right).
        boolean inShake = strokes > 0
                && now - lastStrokeTime <= MAX_GAP_MS
                && now - firstStrokeTime <= MAX_TOTAL_MS;
        int axis = strokeAxis;
        if (!inShake) {
            axis = 0;
            for (int i = 1; i < 3; i++) if (Math.abs(lin[i]) > Math.abs(lin[axis])) axis = i;
        }
        float v = lin[axis];
        if (Math.abs(v) < threshold) return;
        int sign = v > 0 ? 1 : -1;

        if (inShake && sign == lastSign) {
            lastStrokeTime = now;                             // same stroke, still moving
            return;
        }
        if (inShake) {
            strokes++;                                        // direction flipped quickly = next stroke
        } else {
            strokes = 1;                                      // start a new shake
            strokeAxis = axis;
            firstStrokeTime = now;
        }
        lastSign = sign;
        lastStrokeTime = now;

        if (strokes >= NEEDED_STROKES) {
            strokes = 0;
            lastToggleTime = now;
            lastTriggerTime = now;
            Torch.set(this, cameraManager, cameraId, !torchOn);
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        sensorManager.unregisterListener(this);
        sensorManager.unregisterListener(proxListener);
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        if (cameraId != null) cameraManager.unregisterTorchCallback(torchCallback);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
