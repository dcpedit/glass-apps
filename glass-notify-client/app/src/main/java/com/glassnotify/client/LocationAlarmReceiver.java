package com.glassnotify.client;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.util.Log;

/**
 * Fires roughly once an hour. Reads the phone's last-known location and POSTs
 * it to Glass. Last-known is used (rather than requesting a fresh fix) so the
 * receiver completes synchronously inside its short execution window.
 */
public class LocationAlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "LocationAlarm";
    private static final String ACTION = "com.glassnotify.client.LOCATION_ALARM";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!Prefs.isGpsActive(ctx)) return;

        String host = Prefs.host(ctx);
        if (host.isEmpty()) return;

        Location best = bestLastKnownLocation(ctx);
        if (best == null) {
            Log.d(TAG, "No last-known location available");
            return;
        }

        LocationData data = new LocationData(
                best.getLatitude(),
                best.getLongitude(),
                best.getAltitude(),
                best.getAccuracy(),
                best.getTime());
        GlassClient.postLocation(ctx, host, data);
    }

    @SuppressWarnings("MissingPermission")
    private static Location bestLastKnownLocation(Context ctx) {
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;

        Location best = null;
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                if (!lm.isProviderEnabled(provider)) continue;
                Location l = lm.getLastKnownLocation(provider);
                if (l == null) continue;
                if (best == null || l.getTime() > best.getTime()) best = l;
            } catch (Exception ignored) {
            }
        }
        return best;
    }

    public static void schedule(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long intervalMs = Prefs.gpsIntervalMillis(ctx);
        // Fire one in 60s, then repeat at the chosen interval (or sooner if interval < 60s).
        long firstAt = System.currentTimeMillis() + Math.min(60_000L, intervalMs);
        am.setInexactRepeating(AlarmManager.RTC, firstAt, intervalMs, pendingIntent(ctx));
    }

    public static void reschedule(Context ctx) {
        cancel(ctx);
        schedule(ctx);
    }

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(pendingIntent(ctx));
    }

    private static PendingIntent pendingIntent(Context ctx) {
        Intent i = new Intent(ctx, LocationAlarmReceiver.class);
        i.setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, 0, i, flags);
    }
}
