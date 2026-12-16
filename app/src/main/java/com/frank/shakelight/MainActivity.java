package com.frank.shakelight;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {
    private SharedPreferences prefs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(ShakeService.PREFS, MODE_PRIVATE);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        Switch enable = findViewById(R.id.enable);
        enable.setChecked(prefs.getBoolean("enabled", false));
        if (enable.isChecked()) startSvc();
        enable.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("enabled", on).apply();
            if (on) startSvc(); else stopService(new Intent(this, ShakeService.class));
        });

        bind(R.id.sensitivity, R.id.sensitivityLabel, ShakeService.KEY_SENSITIVITY, 50,
                "শেক সেনসিটিভিটি: %d%%  (বেশি = হালকা ঝাঁকিতেই কাজ করবে)");

        SeekBar bright = findViewById(R.id.brightness);
        TextView brightLabel = findViewById(R.id.brightnessLabel);
        if (Build.VERSION.SDK_INT >= 33) {
            bind(R.id.brightness, R.id.brightnessLabel, ShakeService.KEY_BRIGHTNESS, 100,
                    "লাইটের উজ্জ্বলতা: %d%%  (সব ফোনে কাজ নাও করতে পারে)");
        } else {
            bright.setEnabled(false);
            brightLabel.setText("লাইটের উজ্জ্বলতা: এই ফোনে (Android 13 এর নিচে) বদলানো যায় না");
        }
    }

    private void bind(int seekId, int labelId, String key, int def, String fmt) {
        SeekBar sb = findViewById(seekId);
        TextView label = findViewById(labelId);
        int val = prefs.getInt(key, def);
        sb.setProgress(val);
        label.setText(String.format(fmt, val));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (key.equals(ShakeService.KEY_BRIGHTNESS) && p < 1) p = 1;
                prefs.edit().putInt(key, p).apply();
                label.setText(String.format(fmt, p));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
    }

    private void startSvc() {
        Intent i = new Intent(this, ShakeService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }
}
