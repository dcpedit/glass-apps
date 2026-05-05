package com.glassbridge;

import android.content.Context;
import android.content.SharedPreferences;

public final class Prefs {
    public static final String FILE = "glass_bridge_prefs";
    public static final String KEY_GLASS_MAC = "glass_mac";
    public static final String KEY_GLASS_NAME = "glass_name";
    public static final String KEY_BRIDGE_ACTIVE = "bridge_active";
    public static final String KEY_GPS_ACTIVE = "gps_active";
    public static final String KEY_GPS_INTERVAL_MIN = "gps_interval_min";

    public static final int DEFAULT_INTERVAL_MIN = 60;
    public static final int MIN_INTERVAL_MIN = 1;

    private Prefs() {}

    public static SharedPreferences get(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static String glassMac(Context ctx) {
        return get(ctx).getString(KEY_GLASS_MAC, "");
    }

    public static String glassName(Context ctx) {
        return get(ctx).getString(KEY_GLASS_NAME, "");
    }

    public static boolean isBridgeActive(Context ctx) {
        return get(ctx).getBoolean(KEY_BRIDGE_ACTIVE, false);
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
