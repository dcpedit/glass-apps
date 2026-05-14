package com.glassbridge;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;

/**
 * Minimal HTTP/1.1 server. Accepts:
 *   POST /notify   { "app", "title", "text", "time" }
 *   POST /location { "lat", "lon", "alt", "acc", "time" }
 *   POST /wifi     { "enabled": bool }
 *
 * On receipt the request payload is queued for the BT writer (BridgeService).
 * If Glass isn't reachable the queued frame waits; HTTP still responds 200.
 *
 * Wire-compatible with the original glass-notify HTTP API so existing senders
 * point at the phone IP and keep working.
 */
public class HttpServer {

    public interface Listener {
        void onNotificationForwarded(NotificationData data);
        void onLocationForwarded(LocationData data);
        void onWifiForwarded(boolean enabled);
    }

    private static final String TAG = "GlassBridgeHttp";
    private static final int PORT = 9876;
    private static final int MAX_BODY_BYTES = 65536;
    private static final int SOCKET_TIMEOUT_MS = 10000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Context appCtx;
    private final Listener listener;
    private ServerSocket serverSocket;
    private volatile boolean running;

    public HttpServer(Context appCtx, Listener listener) {
        this.appCtx = appCtx.getApplicationContext();
        this.listener = listener;
    }

    public void start() {
        running = true;
        new Thread(this::acceptLoop, "GlassBridgeHttp").start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
    }

    private void acceptLoop() {
        while (running) {
            try {
                serverSocket = new ServerSocket(PORT);
                serverSocket.setReuseAddress(true);
                while (running) {
                    final Socket client = serverSocket.accept();
                    new Thread(() -> handleClient(client), "GlassBridgeHttp-" + client.getPort()).start();
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "Server socket error: " + e.getMessage());
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                }
            } finally {
                try {
                    if (serverSocket != null) serverSocket.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeResponse(out, 400, "Bad Request", "{\"error\":\"bad request line\"}");
                return;
            }
            String method = parts[0];
            String path = parts[1];

            int contentLength = 0;
            String headerLine;
            while (!(headerLine = readLine(in)).isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon <= 0) continue;
                String name = headerLine.substring(0, colon).trim().toLowerCase();
                String value = headerLine.substring(colon + 1).trim();
                if (name.equals("content-length")) {
                    try { contentLength = Integer.parseInt(value); }
                    catch (NumberFormatException ignored) {}
                }
            }

            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeResponse(out, 413, "Payload Too Large", "{\"error\":\"body too large\"}");
                return;
            }

            byte[] body = new byte[contentLength];
            if (contentLength > 0) {
                new DataInputStream(in).readFully(body);
            }

            if (!"POST".equalsIgnoreCase(method)) {
                writeResponse(out, 405, "Method Not Allowed", "{\"error\":\"only POST is supported\"}");
                return;
            }

            String pathOnly = path;
            int q = pathOnly.indexOf('?');
            if (q >= 0) pathOnly = pathOnly.substring(0, q);

            String json = new String(body, UTF8);
            try {
                if ("/notify".equals(pathOnly)) {
                    forwardNotify(json);
                    writeResponse(out, 200, "OK", "{\"ok\":true}");
                } else if ("/location".equals(pathOnly)) {
                    forwardLocation(json);
                    writeResponse(out, 200, "OK", "{\"ok\":true}");
                } else if ("/wifi".equals(pathOnly)) {
                    forwardWifi(json);
                    writeResponse(out, 200, "OK", "{\"ok\":true}");
                } else {
                    writeResponse(out, 404, "Not Found", "{\"error\":\"unknown endpoint\"}");
                }
            } catch (Exception e) {
                Log.w(TAG, "Handler error for " + pathOnly + ": " + e.getMessage());
                writeResponse(out, 400, "Bad Request", "{\"error\":\"invalid payload\"}");
            }
        } catch (EOFException ignored) {
        } catch (IOException e) {
            Log.d(TAG, "Client I/O error: " + e.getMessage());
        } finally {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void forwardNotify(String json) throws Exception {
        JSONObject obj = new JSONObject(json);
        NotificationData n = new NotificationData(
                obj.optString("app", ""),
                obj.optString("title", ""),
                obj.optString("text", ""),
                obj.optLong("time", System.currentTimeMillis()));
        BridgeService.enqueue(appCtx, n.toJson());
        if (listener != null) listener.onNotificationForwarded(n);
    }

    private void forwardLocation(String json) throws Exception {
        JSONObject obj = new JSONObject(json);
        LocationData l = new LocationData(
                obj.getDouble("lat"),
                obj.getDouble("lon"),
                obj.optDouble("alt", 0),
                (float) obj.optDouble("acc", 0),
                obj.optLong("time", System.currentTimeMillis()));
        BridgeService.enqueue(appCtx, l.toJson());
        if (listener != null) listener.onLocationForwarded(l);
    }

    private void forwardWifi(String json) throws Exception {
        JSONObject obj = new JSONObject(json);
        boolean enabled = obj.optBoolean("enabled", false);
        JSONObject frame = new JSONObject();
        frame.put("type", Wire.TYPE_WIFI);
        frame.put("enabled", enabled);
        BridgeService.enqueue(appCtx, frame.toString());
        if (listener != null) listener.onWifiForwarded(enabled);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (prev == '\r' && b == '\n') {
                byte[] arr = buf.toByteArray();
                return new String(arr, 0, arr.length - 1, UTF8);
            }
            buf.write(b);
            prev = b;
            if (buf.size() > 8192) throw new IOException("header line too long");
        }
        throw new EOFException();
    }

    private static void writeResponse(OutputStream out, int status, String reason, String body) throws IOException {
        byte[] bodyBytes = body.getBytes(UTF8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(UTF8));
        out.write(bodyBytes);
        out.flush();
    }
}
