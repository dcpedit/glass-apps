package com.glassbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Auto-start the bridge after device boot or app upgrade.
 *
 * Re-arms the GPS alarm and brings the BridgeService back up so the BT link
 * is restored without needing the user to open the app.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (action == null) return;

        if (!action.equals(Intent.ACTION_BOOT_COMPLETED)
                && !action.equals(Intent.ACTION_LOCKED_BOOT_COMPLETED)
                && !action.equals(Intent.ACTION_MY_PACKAGE_REPLACED)) {
            return;
        }

        if (Prefs.isBridgeActive(ctx)) {
            BridgeService.start(ctx);
        }
        if (Prefs.isGpsActive(ctx)) {
            LocationAlarmReceiver.schedule(ctx);
        }
    }
}
