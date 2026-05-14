package com.glassnotify;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.util.Log;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;

/**
 * RFCOMM server that accepts a single connection from the phone-side bridge.
 *
 * Wire format mirrors com.glassbridge.Wire: 4-byte length + UTF-8 JSON, with
 * messages tagged by a "type" field ("notify" or "location"). Frames are
 * dispatched to the same Listener that the old HTTP server used, so the rest
 * of NotifyActivity is unchanged.
 *
 * Threading:
 *   - acceptLoop thread: holds the BluetoothServerSocket and re-accepts after
 *     each disconnect.
 *   - reader thread: per-connection, drains frames until EOF/IO error.
 */
public class GlassBtServer {

    public interface Listener {
        void onNotificationReceived(NotificationData notification);
        void onLocationReceived(double lat, double lon, double alt, float accuracy, long time);
        /** Fires once a phone connects (or each new connection). String is the peer label. */
        void onRequestReceived(String peerLabel);
        /** Phone-pushed time sync. `tz` may be null/empty if the phone didn't send one. */
        void onTimeReceived(long millis, String tz);
        /** Phone-pushed WiFi radio toggle. */
        void onWifiCommand(boolean enabled);
    }

    private static final String TAG = "GlassBtServer";

    private final Listener listener;
    private volatile boolean running;
    private BluetoothServerSocket serverSocket;
    private BluetoothSocket clientSocket;
    private Thread acceptThread;

    public GlassBtServer(Listener listener) {
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "GlassBtServer");
        acceptThread.start();
    }

    public void stop() {
        running = false;
        closeQuietly(clientSocket);
        clientSocket = null;
        closeQuietly(serverSocket);
        serverSocket = null;
        if (acceptThread != null) acceptThread.interrupt();
    }

    private void acceptLoop() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            Log.w(TAG, "No Bluetooth adapter on this device");
            return;
        }

        while (running) {
            if (!adapter.isEnabled()) {
                sleepQuiet(2000);
                continue;
            }
            try {
                serverSocket = adapter.listenUsingRfcommWithServiceRecord(
                        Wire.SERVICE_NAME, Wire.SERVICE_UUID);
            } catch (IOException e) {
                Log.w(TAG, "listenUsingRfcomm failed: " + e.getMessage());
                sleepQuiet(2000);
                continue;
            }

            while (running) {
                BluetoothSocket socket;
                try {
                    socket = serverSocket.accept();
                } catch (IOException e) {
                    if (running) Log.w(TAG, "accept failed: " + e.getMessage());
                    break;
                }
                clientSocket = socket;

                String peer;
                try {
                    BluetoothDevice remote = socket.getRemoteDevice();
                    String name = remote.getName();
                    peer = (name != null && !name.isEmpty()) ? name : remote.getAddress();
                } catch (Exception e) {
                    peer = "phone";
                }
                if (listener != null) listener.onRequestReceived(peer);

                handleConnection(socket);
                clientSocket = null;
            }

            closeQuietly(serverSocket);
            serverSocket = null;
        }
    }

    private void handleConnection(BluetoothSocket socket) {
        DataInputStream in = null;
        try {
            in = new DataInputStream(socket.getInputStream());
            while (running) {
                String json = Wire.readFrame(in);
                if (json == null) break;       // clean EOF
                dispatch(json);
            }
        } catch (IOException e) {
            Log.d(TAG, "connection ended: " + e.getMessage());
        } finally {
            closeQuietly(socket);
        }
    }

    private void dispatch(String json) {
        if (listener == null) return;
        try {
            JSONObject obj = new JSONObject(json);
            String type = obj.optString("type", "");
            if (Wire.TYPE_NOTIFY.equals(type)) {
                NotificationData n = new NotificationData(
                        obj.optString("app", ""),
                        obj.optString("title", ""),
                        obj.optString("text", ""),
                        obj.optLong("time", System.currentTimeMillis()));
                listener.onNotificationReceived(n);
            } else if (Wire.TYPE_LOCATION.equals(type)) {
                listener.onLocationReceived(
                        obj.getDouble("lat"),
                        obj.getDouble("lon"),
                        obj.optDouble("alt", 0),
                        (float) obj.optDouble("acc", 0),
                        obj.optLong("time", System.currentTimeMillis()));
            } else if (Wire.TYPE_TIME.equals(type)) {
                listener.onTimeReceived(
                        obj.optLong("millis", System.currentTimeMillis()),
                        obj.optString("tz", null));
            } else if (Wire.TYPE_WIFI.equals(type)) {
                listener.onWifiCommand(obj.optBoolean("enabled", false));
            } else {
                Log.d(TAG, "ignoring unknown frame type: " + type);
            }
        } catch (Exception e) {
            Log.w(TAG, "bad frame: " + e.getMessage());
        }
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try { s.close(); } catch (IOException ignored) {}
    }

    private static void closeQuietly(BluetoothServerSocket s) {
        if (s == null) return;
        try { s.close(); } catch (IOException ignored) {}
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
