package com.glassnotify.client;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends JSON to the Glass HTTP server. Each call POSTs once and disconnects.
 * Runs on a single background executor so callers (notification listener,
 * alarm receiver, UI thread) never block.
 */
public final class GlassClient {

    public static final String ACTION_STATUS = "com.glassnotify.client.STATUS";
    public static final String EXTRA_STATUS = "status";

    private static final String TAG = "GlassClient";
    private static final int PORT = 9876;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private GlassClient() {}

    public static void postNotification(Context ctx, String host, NotificationData data) {
        post(ctx, host, "/notify", data.toJson(), "notify " + safe(data.title));
    }

    public static void postLocation(Context ctx, String host, LocationData data) {
        post(ctx, host, "/location", data.toJson(),
                String.format("location %.4f,%.4f", data.lat, data.lon));
    }

    public static void postTest(Context ctx, String host) {
        NotificationData test = new NotificationData(
                "Glass Notify",
                "Test",
                "Test notification from phone",
                System.currentTimeMillis());
        postNotification(ctx, host, test);
    }

    private static void post(final Context ctx, final String host, final String path,
                             final String json, final String label) {
        if (host == null || host.isEmpty()) {
            broadcast(ctx, "No Glass host configured");
            return;
        }
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                doPost(ctx, host, path, json, label);
            }
        });
    }

    private static void doPost(Context ctx, String host, String path, String json, String label) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + host + ":" + PORT + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            byte[] body = json.getBytes(UTF8);
            conn.setFixedLengthStreamingMode(body.length);

            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }

            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                broadcast(ctx, "Sent " + label);
            } else {
                Log.w(TAG, "HTTP " + code + " for " + path);
                broadcast(ctx, "HTTP " + code + " for " + label);
            }
        } catch (IOException e) {
            Log.w(TAG, "POST " + path + " failed: " + e.getMessage());
            broadcast(ctx, "Failed " + label + ": " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void broadcast(Context ctx, String status) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.putExtra(EXTRA_STATUS, status);
        intent.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(intent);
    }

    private static String safe(String s) {
        if (s == null || s.isEmpty()) return "(no title)";
        if (s.length() > 40) return s.substring(0, 40) + "...";
        return s;
    }
}
