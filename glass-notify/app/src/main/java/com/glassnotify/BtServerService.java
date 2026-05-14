package com.glassnotify;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Owns the persistent BT RFCOMM server, the notification history, the MockGPS
 * provider and the time-sync handler. Runs as a foreground service so that
 * Android keeps it alive when the NotifyActivity isn't on screen — that was
 * the architecture gap that made the link drop the moment the user swiped
 * back to the timeline.
 *
 * NotifyActivity becomes a viewer/editor of the same history list (read via
 * the static accessors below). All BT-side message types route through
 * {@link GlassBtServer.Listener} into this service.
 */
public class BtServerService extends Service implements GlassBtServer.Listener {

    private static final String TAG = "GlassNotify";
    private static final int MAX_HISTORY = 50;
    private static final String HISTORY_FILE = "history.json";
    private static final int FOREGROUND_ID = 9001;

    public static final String ACTION_HISTORY_CHANGED = "com.glassnotify.HISTORY_CHANGED";
    public static final String ACTION_STATUS_CHANGED = "com.glassnotify.STATUS_CHANGED";

    private static volatile BtServerService sInstance;

    private GlassBtServer server;
    private MockGPS mockGPS;
    private final List<NotificationData> history = new ArrayList<>();
    private String connectedPeer;
    private long lastRequestTime;
    private boolean gpsActive;
    private final SimpleDateFormat shortTimeFormat =
            new SimpleDateFormat("h:mm a", Locale.US);

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        startForegroundCompat();
        loadHistory();
        mockGPS = new MockGPS(this);
        mockGPS.start();
        server = new GlassBtServer(this);
        server.start();
        startService(new Intent(this, TiltToWakeService.class));
        Log.i(TAG, "BtServerService: started, history=" + history.size());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (server != null) server.stop();
        if (mockGPS != null) mockGPS.stop();
        stopService(new Intent(this, TiltToWakeService.class));
        sInstance = null;
        super.onDestroy();
    }

    // --- GlassBtServer.Listener ---

    @Override
    public void onNotificationReceived(NotificationData n) {
        synchronized (history) {
            history.add(0, n);
            while (history.size() > MAX_HISTORY) history.remove(history.size() - 1);
        }
        saveHistory();
        publishTimelineCard(n);
        broadcast(ACTION_HISTORY_CHANGED);
    }

    @Override
    public void onLocationReceived(double lat, double lon, double alt, float accuracy, long time) {
        if (mockGPS != null) mockGPS.publish(lat, lon, alt, accuracy, time);
        if (!gpsActive) {
            gpsActive = true;
            broadcast(ACTION_STATUS_CHANGED);
        }
    }

    @Override
    public void onRequestReceived(String peerLabel) {
        lastRequestTime = System.currentTimeMillis();
        connectedPeer = peerLabel;
        broadcast(ACTION_STATUS_CHANGED);
    }

    @Override
    public void onWifiCommand(boolean enabled) {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean radioOk = false;
        if (wm == null) {
            Log.w(TAG, "onWifiCommand: WifiManager unavailable");
        } else {
            try {
                radioOk = wm.setWifiEnabled(enabled);
                Log.i(TAG, "onWifiCommand: setWifiEnabled(" + enabled + ") returned " + radioOk);
            } catch (SecurityException e) {
                Log.w(TAG, "onWifiCommand: setWifiEnabled denied: " + e.getMessage());
            }
        }
        // Also flip Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE so wpa_supplicant
        // doesn't keep scanning while WiFi is "off". Needs WRITE_SETTINGS on KitKat
        // (despite the "Global" name); granted automatically when this app lives in
        // /system/priv-app/.
        try {
            Settings.Global.putInt(getContentResolver(),
                    "wifi_scan_always_enabled", enabled ? 1 : 0);
            Log.i(TAG, "onWifiCommand: wifi_scan_always_enabled = " + (enabled ? 1 : 0));
        } catch (SecurityException e) {
            Log.w(TAG, "onWifiCommand: WRITE_SETTINGS denied: " + e.getMessage());
        }

        String text = radioOk
                ? "WiFi turned " + (enabled ? "on" : "off")
                : "WiFi toggle failed";
        NotificationData confirm = new NotificationData(
                getPackageName(), "Glass Notify", text, System.currentTimeMillis());
        onNotificationReceived(confirm);
    }

    @Override
    public void onTimeReceived(long millis, String tz) {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            Log.w(TAG, "onTimeReceived: AlarmManager unavailable");
            return;
        }
        try {
            am.setTime(millis);
            if (tz != null && !tz.isEmpty()) am.setTimeZone(tz);
            Log.i(TAG, "onTimeReceived: clock set to " + millis + " tz=" + tz);
        } catch (SecurityException e) {
            Log.w(TAG, "onTimeReceived: SET_TIME denied: " + e.getMessage());
        }
    }

    // --- Static accessors for NotifyActivity ---

    public static List<NotificationData> snapshotHistory() {
        BtServerService s = sInstance;
        if (s == null) return new ArrayList<>();
        synchronized (s.history) {
            return new ArrayList<>(s.history);
        }
    }

    public static int unreadCount() {
        BtServerService s = sInstance;
        if (s == null) return 0;
        int c = 0;
        synchronized (s.history) {
            for (NotificationData n : s.history) if (!n.read) c++;
        }
        return c;
    }

    public static void markIndexRead(int i) {
        BtServerService s = sInstance;
        if (s == null) return;
        boolean changed = false;
        synchronized (s.history) {
            if (i < 0 || i >= s.history.size()) return;
            NotificationData n = s.history.get(i);
            if (!n.read) {
                n.read = true;
                changed = true;
            }
        }
        if (changed) {
            s.saveHistory();
            s.broadcast(ACTION_HISTORY_CHANGED);
        }
    }

    public static void clearAllHistory(Context ctx) {
        BtServerService s = sInstance;
        if (s == null) return;
        synchronized (s.history) {
            s.history.clear();
        }
        s.saveHistory();
        // Sweep the timeline too: the in-app "Clear All" used to leave LiveCards
        // orphaned on the timeline. Use the app context so this works even if
        // the caller is an activity that's about to be torn down.
        Intent unpubAll = new Intent(ctx.getApplicationContext(), CardPublisherService.class);
        unpubAll.setAction(CardPublisherService.ACTION_UNPUBLISH_ALL);
        ctx.getApplicationContext().startService(unpubAll);
        s.broadcast(ACTION_HISTORY_CHANGED);
    }

    public static String connectedPeer() {
        BtServerService s = sInstance;
        return s != null ? s.connectedPeer : null;
    }

    public static long lastRequestTime() {
        BtServerService s = sInstance;
        return s != null ? s.lastRequestTime : 0L;
    }

    public static boolean gpsActive() {
        BtServerService s = sInstance;
        return s != null && s.gpsActive;
    }

    // --- Internals ---

    private void publishTimelineCard(NotificationData n) {
        String body = TextUtils.isEmpty(n.title)
                ? n.text
                : (TextUtils.isEmpty(n.text) ? n.title : n.title + "\n" + n.text);
        Intent i = new Intent(this, CardPublisherService.class);
        i.setAction(CardPublisherService.ACTION_PUBLISH);
        i.putExtra(CardPublisherService.EXTRA_TAG, "glassnotify-" + n.time);
        i.putExtra(CardPublisherService.EXTRA_BODY, body);
        // Intentionally no footnote: n.app is the raw source package name
        // (e.g. "com.google.android.gm") which is ugly to surface to the user.
        shortTimeFormat.setTimeZone(TimeZone.getDefault());
        i.putExtra(CardPublisherService.EXTRA_TIMESTAMP,
                shortTimeFormat.format(new Date(n.time)));
        i.putExtra(CardPublisherService.EXTRA_OPEN_APP, n.app);
        i.putExtra(CardPublisherService.EXTRA_OPEN_TITLE, n.title);
        i.putExtra(CardPublisherService.EXTRA_OPEN_TEXT, n.text);
        i.putExtra(CardPublisherService.EXTRA_OPEN_TIME, n.time);
        startService(i);
    }

    private File historyFile() {
        return new File(getFilesDir(), HISTORY_FILE);
    }

    private void loadHistory() {
        File f = historyFile();
        if (!f.exists()) return;
        StringBuilder sb = new StringBuilder();
        try (FileReader r = new FileReader(f)) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        } catch (IOException e) {
            return;
        }
        try {
            JSONArray arr = new JSONArray(sb.toString());
            synchronized (history) {
                history.clear();
                for (int i = 0; i < arr.length() && history.size() < MAX_HISTORY; i++) {
                    JSONObject o = arr.getJSONObject(i);
                    NotificationData nd = new NotificationData(
                            o.optString("app", ""),
                            o.optString("title", ""),
                            o.optString("text", ""),
                            o.optLong("time", 0));
                    nd.read = o.optBoolean("read", false);
                    history.add(nd);
                }
            }
        } catch (Exception e) {
            // corrupt file — ignore and start fresh
        }
    }

    private void saveHistory() {
        JSONArray arr = new JSONArray();
        synchronized (history) {
            for (NotificationData n : history) {
                JSONObject o = new JSONObject();
                try {
                    o.put("app", n.app);
                    o.put("title", n.title);
                    o.put("text", n.text);
                    o.put("time", n.time);
                    o.put("read", n.read);
                } catch (Exception ignored) {}
                arr.put(o);
            }
        }
        File f = historyFile();
        File tmp = new File(f.getParentFile(), HISTORY_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(arr.toString().getBytes("UTF-8"));
        } catch (IOException e) {
            return;
        }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    private void broadcast(String action) {
        Intent i = new Intent(action);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    private void startForegroundCompat() {
        // Glass is API 22 (KitKat-ish), so the pre-O Builder is the right path.
        // The notification may be filtered out by Glass home but Android still
        // tracks the service as foreground for OOM purposes.
        Notification n = new Notification.Builder(this)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Glass Notify")
                .setPriority(Notification.PRIORITY_MIN)
                .build();
        startForeground(FOREGROUND_ID, n);
    }
}
