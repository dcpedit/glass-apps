package com.glassbridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.TimeZone;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Foreground service that owns the persistent RFCOMM connection to Glass.
 *
 * Lifetime:
 *   - Started by MainActivity, BootReceiver, or any caller using enqueue().
 *   - Stays in the foreground (notification visible) so Android won't kill the
 *     BluetoothSocket while the phone is asleep.
 *
 * Threading:
 *   - mWriter thread: connects, drains the outbound queue, writes frames.
 *   - mReader thread: reads from socket; only used to detect EOF / disconnect.
 *
 * Reconnect: on any socket failure, mWriter loops back, sleeping with exponential
 * backoff (1s -> 30s cap) until a fresh connection succeeds.
 */
public class BridgeService extends Service {

    public static final String ACTION_STATUS = "com.glassbridge.STATUS";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_DETAIL = "detail";

    public static final String STATE_BT_OFF = "BT_OFF";
    public static final String STATE_NO_DEVICE = "NO_DEVICE";
    public static final String STATE_NO_PERMISSION = "NO_PERMISSION";
    public static final String STATE_CONNECTING = "CONNECTING";
    public static final String STATE_CONNECTED = "CONNECTED";
    public static final String STATE_DISCONNECTED = "DISCONNECTED";
    public static final String STATE_STOPPED = "STOPPED";

    public static final String ACTION_START = "com.glassbridge.START";
    public static final String ACTION_STOP = "com.glassbridge.STOP";
    public static final String ACTION_SEND = "com.glassbridge.SEND";
    public static final String ACTION_RECONNECT = "com.glassbridge.RECONNECT";
    public static final String ACTION_TIME_SYNC = "com.glassbridge.TIME_SYNC";
    public static final String EXTRA_JSON = "json";

    private static final String TAG = "BridgeService";
    private static final String CHANNEL_ID = "glass_bridge_link";
    private static final int NOTIFICATION_ID = 1001;

    private static final long BACKOFF_MIN_MS = 1000;
    private static final long BACKOFF_MAX_MS = 30_000;
    private static final long QUEUE_TAKE_TIMEOUT_MS = 5000;
    private static final long TIME_PUSH_INTERVAL_MS = 60L * 60L * 1000L;
    private static final int MAX_QUEUE_SIZE = 50;

    private static volatile BridgeService sInstance;

    private final LinkedBlockingQueue<String> mQueue = new LinkedBlockingQueue<>();
    private volatile boolean mRunning;
    private Thread mWriter;
    private Thread mReader;
    private BluetoothSocket mSocket;
    private volatile String mState = STATE_DISCONNECTED;
    private HttpServer mHttp;

    /**
     * Queue a JSON frame for delivery to Glass. Starts the service if needed.
     * Frames buffer across BT dropouts so that real-world short disconnects
     * (phone screen off, Glass briefly out of range) don't lose notifications.
     * The queue is bounded — see MAX_QUEUE_SIZE.
     */
    public static void enqueue(Context ctx, String json) {
        Intent i = new Intent(ctx, BridgeService.class);
        i.setAction(ACTION_SEND);
        i.putExtra(EXTRA_JSON, json);
        startService(ctx, i);
    }

    /** Alias kept for callers that want to express "always send" intent (e.g. user-initiated test). */
    public static void enqueueForce(Context ctx, String json) {
        enqueue(ctx, json);
    }

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, BridgeService.class);
        i.setAction(ACTION_START);
        startService(ctx, i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, BridgeService.class);
        i.setAction(ACTION_STOP);
        startService(ctx, i);
    }

    public static void reconnect(Context ctx) {
        Intent i = new Intent(ctx, BridgeService.class);
        i.setAction(ACTION_RECONNECT);
        startService(ctx, i);
    }

    /**
     * Queue an immediate time-sync frame. If currently linked, the writer ships it
     * on the next loop iteration; otherwise it rides along with the auto-push on
     * the next connect.
     */
    public static void pushTimeSync(Context ctx) {
        Intent i = new Intent(ctx, BridgeService.class);
        i.setAction(ACTION_TIME_SYNC);
        startService(ctx, i);
    }

    private static void startService(Context ctx, Intent i) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static String currentState() {
        BridgeService s = sInstance;
        return s != null ? s.mState : STATE_STOPPED;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        ensureChannel();
        startForegroundCompat("Starting...");
        mHttp = new HttpServer(this, null);
        mHttp.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (action == null) action = ACTION_START;

        switch (action) {
            case ACTION_STOP:
                stopWriter();
                Prefs.get(this).edit().putBoolean(Prefs.KEY_BRIDGE_ACTIVE, false).apply();
                broadcast(STATE_STOPPED, null);
                stopForeground(true);
                stopSelf();
                return START_NOT_STICKY;

            case ACTION_SEND:
                String json = intent.getStringExtra(EXTRA_JSON);
                if (json != null) {
                    // Bound the queue so a long dropout doesn't accumulate
                    // hundreds of items. Newest-wins eviction.
                    while (mQueue.size() >= MAX_QUEUE_SIZE) mQueue.poll();
                    mQueue.offer(json);
                }
                ensureWriter();
                return START_STICKY;

            case ACTION_RECONNECT:
                kickReconnect();
                ensureWriter();
                return START_STICKY;

            case ACTION_TIME_SYNC:
                while (mQueue.size() >= MAX_QUEUE_SIZE) mQueue.poll();
                mQueue.offer(buildTimeFrame());
                ensureWriter();
                return START_STICKY;

            case ACTION_START:
            default:
                Prefs.get(this).edit().putBoolean(Prefs.KEY_BRIDGE_ACTIVE, true).apply();
                ensureWriter();
                return START_STICKY;
        }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopWriter();
        if (mHttp != null) mHttp.stop();
        sInstance = null;
    }

    private void ensureWriter() {
        if (mRunning) return;
        mRunning = true;
        mWriter = new Thread(this::writerLoop, "GlassBridgeWriter");
        mWriter.start();
    }

    private void stopWriter() {
        mRunning = false;
        closeSocket();
        if (mWriter != null) mWriter.interrupt();
    }

    private void kickReconnect() {
        // Force the writer loop to drop its current socket and reconnect.
        closeSocket();
    }

    private void closeSocket() {
        BluetoothSocket s = mSocket;
        mSocket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void writerLoop() {
        long backoffMs = BACKOFF_MIN_MS;

        while (mRunning) {
            String mac = Prefs.glassMac(this);
            if (mac == null || mac.isEmpty()) {
                setState(STATE_NO_DEVICE, "No Glass paired — pick a device in the app");
                sleepQuiet(BACKOFF_MAX_MS);
                continue;
            }

            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                setState(STATE_BT_OFF, "Bluetooth not available on this device");
                return;
            }

            if (!hasConnectPermission()) {
                setState(STATE_NO_PERMISSION, "Grant Bluetooth permission in app settings");
                sleepQuiet(BACKOFF_MAX_MS);
                continue;
            }

            if (!adapter.isEnabled()) {
                setState(STATE_BT_OFF, "Turn on Bluetooth to connect to Glass");
                sleepQuiet(BACKOFF_MIN_MS);
                continue;
            }

            BluetoothDevice device;
            try {
                device = adapter.getRemoteDevice(mac);
            } catch (IllegalArgumentException e) {
                setState(STATE_NO_DEVICE, "Saved device MAC is invalid");
                sleepQuiet(BACKOFF_MAX_MS);
                continue;
            }

            setState(STATE_CONNECTING, "Connecting to " + Prefs.glassName(this));

            BluetoothSocket socket = null;
            DataOutputStream out = null;
            DataInputStream in = null;
            try {
                // cancelDiscovery() requires BLUETOOTH_SCAN on API 31+, which we
                // don't request (this app never starts discovery). Best-effort.
                try { adapter.cancelDiscovery(); } catch (SecurityException ignored) {}
                socket = device.createRfcommSocketToServiceRecord(Wire.SERVICE_UUID);
                socket.connect();
                mSocket = socket;
                out = new DataOutputStream(socket.getOutputStream());
                in = new DataInputStream(socket.getInputStream());

                setState(STATE_CONNECTED, "Linked to " + Prefs.glassName(this));
                updateForeground("Linked to " + Prefs.glassName(this));
                startReader(in);

                backoffMs = BACKOFF_MIN_MS;

                Wire.writeFrame(out, buildTimeFrame());
                long lastTimePushMs = System.currentTimeMillis();

                while (mRunning) {
                    String json = mQueue.poll(QUEUE_TAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    if (json != null) Wire.writeFrame(out, json);
                    if (System.currentTimeMillis() - lastTimePushMs > TIME_PUSH_INTERVAL_MS) {
                        Wire.writeFrame(out, buildTimeFrame());
                        lastTimePushMs = System.currentTimeMillis();
                    }
                }
            } catch (SecurityException e) {
                // Only label this as a permission issue if the permission we
                // actually require (BLUETOOTH_CONNECT) is missing. Other
                // SecurityExceptions are transient/unexpected — surface the
                // real message instead of misleading the user.
                if (!hasConnectPermission()) {
                    setState(STATE_NO_PERMISSION, "Grant Bluetooth permission in app settings");
                } else {
                    Log.w(TAG, "Unexpected SecurityException", e);
                    setState(STATE_DISCONNECTED, "Bluetooth error: " + e.getMessage());
                }
            } catch (IOException e) {
                Log.d(TAG, "Socket I/O: " + e.getMessage());
                setState(STATE_DISCONNECTED, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                stopReader();
                if (socket != null) {
                    try { socket.close(); } catch (IOException ignored) {}
                }
                mSocket = null;
            }

            if (!mRunning) break;
            sleepQuiet(backoffMs);
            backoffMs = Math.min(backoffMs * 2, BACKOFF_MAX_MS);
        }

        setState(STATE_STOPPED, null);
    }

    private static String buildTimeFrame() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", Wire.TYPE_TIME);
            o.put("millis", System.currentTimeMillis());
            o.put("tz", TimeZone.getDefault().getID());
        } catch (Exception ignored) {}
        return o.toString();
    }

    private void startReader(final DataInputStream in) {
        stopReader();
        mReader = new Thread(() -> {
            try {
                while (mRunning) {
                    String msg = Wire.readFrame(in);
                    if (msg == null) break;       // clean EOF
                    // Glass currently sends nothing; ignore inbound for now.
                }
            } catch (IOException ignored) {
            } finally {
                // Reader exit means the link is dead; nudge the writer.
                closeSocket();
            }
        }, "GlassBridgeReader");
        mReader.start();
    }

    private void stopReader() {
        Thread r = mReader;
        mReader = null;
        if (r != null) r.interrupt();
    }

    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void setState(String state, String detail) {
        boolean changed = !state.equals(mState);
        if (changed) {
            mState = state;
            if (detail != null && !detail.isEmpty()) {
                Log.i(TAG, "state -> " + state + " (" + detail + ")");
            } else {
                Log.i(TAG, "state -> " + state);
            }
        }
        broadcast(state, detail);
    }

    private void broadcast(String state, String detail) {
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, state);
        if (detail != null) i.putExtra(EXTRA_DETAIL, detail);
        sendBroadcast(i);
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.channel_description));
        nm.createNotificationChannel(ch);
    }

    private void startForegroundCompat(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateForeground(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
            b.setPriority(Notification.PRIORITY_LOW);
        }
        return b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
