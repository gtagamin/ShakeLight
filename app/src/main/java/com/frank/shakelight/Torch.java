package com.frank.shakelight;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Shared flashlight + vibration helper used by the service and the screen. */
public final class Torch {
    public static final String PREFS = "shake_prefs";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_SENSITIVITY = "sensitivity"; // 0..100, higher = lighter shake works
    public static final String KEY_BRIGHTNESS = "brightness";   // 1..100 (Android 13+)
    public static final String KEY_VIBRATE_ON = "vibrate_on";
    public static final String KEY_VIBRATE_OFF = "vibrate_off";
    public static final String KEY_POCKET = "pocket_guard";

    private Torch() { }

    public static String findFlashCamera(CameraManager cm) {
        try {
            for (String id : cm.getCameraIdList()) {
                Boolean flash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(flash) && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
            }
            for (String id : cm.getCameraIdList()) {
                Boolean flash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(flash)) return id;
            }
        } catch (Exception ignored) { }
        return null;
    }

    public static boolean supportsBrightness(CameraManager cm, String id) {
        if (id == null || Build.VERSION.SDK_INT < 33) return false;
        try {
            Integer max = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
            return max != null && max > 1;
        } catch (Exception e) { return false; }
    }

    /** Turns the torch on or off, applies brightness, and vibrates if that setting is on. */
    public static void set(Context ctx, CameraManager cm, String id, boolean on) {
        if (id == null) return;
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            if (on && supportsBrightness(cm, id)) {
                int max = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                int pct = p.getInt(KEY_BRIGHTNESS, 100);
                int level = Math.max(1, Math.min(max, Math.round(max * pct / 100f)));
                cm.turnOnTorchWithStrengthLevel(id, level);
            } else {
                cm.setTorchMode(id, on);
            }
        } catch (Exception ignored) { return; }

        boolean vib = p.getBoolean(on ? KEY_VIBRATE_ON : KEY_VIBRATE_OFF, true);
        if (vib) vibrate(ctx, on);
    }

    /** ON = one firm buzz, OFF = two short buzzes, so you can feel the difference. */
    @SuppressWarnings("deprecation")
    public static void vibrate(Context ctx, boolean on) {
        Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        long[] pattern = on ? new long[]{0, 120} : new long[]{0, 50, 80, 50};
        if (Build.VERSION.SDK_INT >= 26) {
            v.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } else {
            v.vibrate(pattern, -1);
        }
    }
}
