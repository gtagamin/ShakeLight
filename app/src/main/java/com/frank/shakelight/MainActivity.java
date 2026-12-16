package com.frank.shakelight;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.Locale;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {
    private SharedPreferences prefs;
    private CameraManager cameraManager;
    private String cameraId;
    private boolean torchOn = false;
    private TextView powerButton, statusText, diag;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable diagLoop = new Runnable() {
        @Override public void run() { renderDiag(); handler.postDelayed(this, 200); }
    };

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override public void onTorchModeChanged(String id, boolean enabled) {
            if (id.equals(cameraId)) { torchOn = enabled; renderTorch(); }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(Torch.PREFS, MODE_PRIVATE);
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        cameraId = Torch.findFlashCamera(cameraManager);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        powerButton = findViewById(R.id.powerButton);
        statusText = findViewById(R.id.statusText);
        powerButton.setOnClickListener(v -> Torch.set(this, cameraManager, cameraId, !torchOn));
        if (cameraId == null) {
            statusText.setText("এই ফোনে ফ্ল্যাশলাইট পাওয়া যায়নি");
            powerButton.setEnabled(false);
        }

        // Shake on/off
        Switch enable = findViewById(R.id.enable);
        TextView shakeHint = findViewById(R.id.shakeHint);
        enable.setChecked(prefs.getBoolean(Torch.KEY_ENABLED, false));
        shakeHint.setText(enable.isChecked() ? "চালু — দ্রুত ডানে-বামে-ডানে ঝাঁকাও" : "বন্ধ");
        if (enable.isChecked()) startSvc();
        enable.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean(Torch.KEY_ENABLED, on).apply();
            shakeHint.setText(on ? "চালু — দ্রুত ডানে-বামে-ডানে ঝাঁকাও" : "বন্ধ");
            if (on) {
                startSvc();
                if (!batteryIgnored()) askBatteryExemption();
            } else {
                stopService(new Intent(this, ShakeService.class));
            }
        });

        // Battery optimization: so Android doesn't kill the app in the background
        findViewById(R.id.batteryButton).setOnClickListener(v -> askBatteryExemption());
        findViewById(R.id.autostartButton).setOnClickListener(v -> openAutostart());

        // Sensitivity
        bindSlider(R.id.sensitivity, R.id.sensitivityValue, Torch.KEY_SENSITIVITY, 50, 0);
        bindSwitch(R.id.pocketGuard, Torch.KEY_POCKET, (v, on) -> { });

        // Brightness
        View brightCard = findViewById(R.id.brightnessCard);
        if (Torch.supportsBrightness(cameraManager, cameraId)) {
            bindSlider(R.id.brightness, R.id.brightnessValue, Torch.KEY_BRIGHTNESS, 100, 1);
        } else {
            brightCard.setVisibility(View.GONE);
        }

        // Vibration
        bindSwitch(R.id.vibrateOn, Torch.KEY_VIBRATE_ON, (v, on) -> { if (on) Torch.vibrate(this, true); });
        bindSwitch(R.id.vibrateOff, Torch.KEY_VIBRATE_OFF, (v, on) -> { if (on) Torch.vibrate(this, false); });

        renderTorch();
    }

    @Override protected void onResume() {
        super.onResume();
        renderBattery();
        handler.post(diagLoop);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(diagLoop);
        super.onPause();
    }

    /** Live test panel: shows what the shake detector is seeing right now. */
    private void renderDiag() {
        if (diag == null) diag = findViewById(R.id.diag);
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        if (!prefs.getBoolean(Torch.KEY_ENABLED, false)) {
            sb.append("শেক বন্ধ — উপরের সুইচ অন করো");
        } else if (!ShakeService.running) {
            sb.append("✗ শেক সার্ভিস চলছে না");
        } else if (now - ShakeService.lastEventTime > 1500) {
            sb.append("✗ সেন্সর থেকে ডাটা আসছে না");
        } else {
            sb.append("✓ সেন্সর চলছে (").append(ShakeService.liveRate).append("/সেকেন্ড)\n");
            sb.append(String.format(Locale.US, "ঝাঁকির জোর: %.1f   (লাগবে %.1f)\n",
                    ShakeService.livePeak, ShakeService.liveThreshold));
            sb.append("ঝাঁকি গোনা: ").append(ShakeService.liveStrokes).append(" / ").append(ShakeService.NEEDED_STROKES).append("\n");
            boolean guard = prefs.getBoolean(Torch.KEY_POCKET, true);
            sb.append("পকেট সেন্সর: ").append(!guard ? "বন্ধ" : ShakeService.liveInPocket ? "ঢাকা ⚠ (শেক কাজ করবে না)" : "খোলা ✓");
            if (now - ShakeService.lastTriggerTime < 2000) sb.append("\n\n⚡ শেক ধরা পড়েছে!");
        }
        diag.setText(sb.toString());
    }

    private boolean batteryIgnored() {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void askBatteryExemption() {
        if (batteryIgnored()) return;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception ignored) { }
        }
    }

    private void renderBattery() {
        TextView run = findViewById(R.id.serviceStatus);
        boolean en = prefs.getBoolean(Torch.KEY_ENABLED, false);
        run.setText(!en ? "শেক বন্ধ আছে" : ShakeService.running
                ? "✓ ব্যাকগ্রাউন্ডে চলছে — স্ক্রিন বন্ধ থাকলেও কাজ করবে"
                : "⚠ চলছে না — নিচের দুইটা সেটিং ঠিক করো");
        TextView status = findViewById(R.id.batteryStatus);
        View button = findViewById(R.id.batteryButton);
        if (batteryIgnored()) {
            status.setText("✓ ব্যাটারি অপটিমাইজেশন বন্ধ — অ্যাপ ব্যাকগ্রাউন্ডে চালু থাকবে");
            button.setVisibility(View.GONE);
        } else {
            status.setText("এটা চালু থাকলে ফোন অ্যাপটা ব্যাকগ্রাউন্ডে বন্ধ করে দিতে পারে");
            button.setVisibility(View.VISIBLE);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (cameraId != null) cameraManager.registerTorchCallback(torchCallback, null);
    }

    @Override protected void onStop() {
        if (cameraId != null) cameraManager.unregisterTorchCallback(torchCallback);
        super.onStop();
    }

    private void renderTorch() {
        powerButton.setText(torchOn ? "ON" : "OFF");
        powerButton.setBackgroundResource(torchOn ? R.drawable.power_on : R.drawable.power_off);
        powerButton.setTextColor(torchOn ? 0xFF1A1300 : 0xFF8A93A3);
        if (cameraId != null) statusText.setText(torchOn ? "লাইট জ্বলছে" : "লাইট বন্ধ");
    }

    private void bindSwitch(int id, String key, CompoundButton.OnCheckedChangeListener extra) {
        Switch s = findViewById(id);
        s.setChecked(prefs.getBoolean(key, true));
        s.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean(key, on).apply();
            extra.onCheckedChanged(v, on);
        });
    }

    private void bindSlider(int seekId, int valueId, String key, int def, int min) {
        SeekBar sb = findViewById(seekId);
        TextView value = findViewById(valueId);
        int val = prefs.getInt(key, def);
        sb.setProgress(val);
        value.setText(val + "%");
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                int v = Math.max(min, p);
                prefs.edit().putInt(key, v).apply();
                value.setText(v + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
    }

    private void startSvc() {
        ShakeService.start(this);
    }

    /** Opens the phone maker's Autostart screen if there is one, otherwise this app's settings. */
    private void openAutostart() {
        String[][] targets = {
            {"com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"},
            {"com.transsion.phonemaster", "com.cyin.himgr.applicationmanager.view.activities.AppLaunchManagerActivity"},
            {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
            {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
            {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
            {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
            {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            {"com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity"},
            {"com.asus.mobilemanager", "com.asus.mobilemanager.MainActivity"},
        };
        for (String[] t : targets) {
            try {
                Intent i = new Intent();
                i.setComponent(new android.content.ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Exception ignored) { }
        }
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + getPackageName()));
        startActivity(i);
    }
}
