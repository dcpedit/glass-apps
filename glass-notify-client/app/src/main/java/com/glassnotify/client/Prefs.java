package com.glassnotify.client;

import android.content.Context;
import android.content.SharedPreferences;

public final class Prefs {
    public static final String FILE = "glass_notify_prefs";
    public static final String KEY_HOST = "glass_host";
    public static final String KEY_GPS_ACTIVE = "gps_active";
    public static final String KEY_GPS_INTERVAL_MIN = "gps_interval_min";

    public static final int DEFAULT_INTERVAL_MIN = 60;
    public static final int MIN_INTERVAL_MIN = 1;

    private Prefs() {}

    public static SharedPreferences get(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static String host(Context ctx) {
        return get(ctx).getString(KEY_HOST, "");
    }

    public static boolean isGpsActive(Context ctx) {
        return get(ctx).getBoolean(KEY_GPS_ACTIVE, false);
    }

    public static int gpsIntervalMinutes(Context ctx) {
        int n = get(ctx).getInt(KEY_GPS_INTERVAL_MIN, DEFAULT_INTERVAL_MIN);
        return Math.max(MIN_INTERVAL_MIN, n);
    }

    public static long gpsIntervalMillis(Context ctx) {
        return gpsIntervalMinutes(ctx) * 60_000L;
    }
}
