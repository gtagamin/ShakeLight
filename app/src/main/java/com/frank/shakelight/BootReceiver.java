package com.frank.shakelight;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts shake detection again after a reboot or an app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (c.getSharedPreferences(Torch.PREFS, Context.MODE_PRIVATE).getBoolean(Torch.KEY_ENABLED, false)) {
            try { ShakeService.start(c); } catch (Exception ignored) { }
        }
    }
}
