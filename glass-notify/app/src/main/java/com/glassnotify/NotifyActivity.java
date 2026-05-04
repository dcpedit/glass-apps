package com.glassnotify;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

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

public class NotifyActivity extends Activity implements GlassServer.Listener {

    private static final int MAX_HISTORY = 50;
    private static final long SCREEN_ON_DURATION_MS = 8000;
    private static final long PAGE_ANIM_DURATION_MS = 160;
    private static final float PAGE_SLIDE_FRACTION = 0.30f;
    private static final String CHANNEL_ID = "glass_notify_main";
    private static final String HISTORY_FILE = "history.json";
    private static final int COLOR_UNREAD = 0xFFFFAB40;
    private static final int COLOR_READ = 0xFF666666;
    private static final int COLOR_TITLE_LIST = 0xFFFFAB40;
    private static final int COLOR_TITLE_DETAIL = 0xFFFFFFFF;
    private static final int SUMMARY_BODY_MAX_LINES = 4;
    private static final String EXTRA_APP = "n_app";
    private static final String EXTRA_TITLE = "n_title";
    private static final String EXTRA_TEXT = "n_text";
    private static final String EXTRA_TIME = "n_time";

    private GlassServer server;
    private MockGPS mockGPS;
    private PowerManager.WakeLock wakeLock;
    private Handler handler;
    private boolean gpsActive;

    private View notificationView;
    private TextView textApp;
    private TextView textTitle;
    private TextView textBody;
    private ScrollView bodyScroll;
    private View detailDivider;
    private TextView detailClose;
    private TextView textTime;
    private View navigationView;
    private TextView navInstruction;
    private TextView navDistance;
    private TextView navEta;
    private View clearView;
    private TextView clearMessage;
    private View confirmView;
    private TextView confirmMessage;
    private TextView confirmBtnYes;
    private TextView confirmBtnNo;
    private View statusView;
    private TextView statusIp;
    private TextView statusConnection;
    private TextView statusExtras;

    private boolean navigationActive = false;
    private final List<NotificationData> history = new ArrayList<>();
    private int currentIndex = 0;
    private boolean detailMode = false;
    private boolean isResumed = false;
    private boolean pageAnimating = false;
    private boolean confirmingClear = false;
    private boolean confirmYesHighlighted = false;
    private static final float DETAIL_ANCHOR_Y = 1000f;
    private float detailDownX;
    private float detailDownY;
    private long detailDownTime;
    private boolean detailDispatching = false;
    private String clientAddress = null;
    private final SimpleDateFormat timeFormat =
            new SimpleDateFormat("h:mm a · MMM d", Locale.US);

    private float touchStartX, touchStartY;
    private long touchStartTime;

    private final Runnable dimScreen = new Runnable() {
        @Override
        public void run() {
            if (wakeLock.isHeld()) wakeLock.release();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_notify);

        handler = new Handler();

        notificationView = findViewById(R.id.notification_view);
        textApp = (TextView) findViewById(R.id.text_app);
        textTitle = (TextView) findViewById(R.id.text_title);
        textBody = (TextView) findViewById(R.id.text_body);
        bodyScroll = (ScrollView) findViewById(R.id.body_scroll);
        detailDivider = findViewById(R.id.detail_divider);
        detailClose = (TextView) findViewById(R.id.detail_close);
        detailClose.setSelected(true);
        textTime = (TextView) findViewById(R.id.text_time);
        navigationView = findViewById(R.id.navigation_view);
        navInstruction = (TextView) findViewById(R.id.nav_instruction);
        navDistance = (TextView) findViewById(R.id.nav_distance);
        navEta = (TextView) findViewById(R.id.nav_eta);
        clearView = findViewById(R.id.clear_view);
        clearMessage = (TextView) findViewById(R.id.clear_message);
        confirmView = findViewById(R.id.confirm_view);
        confirmMessage = (TextView) findViewById(R.id.confirm_message);
        confirmBtnYes = (TextView) findViewById(R.id.confirm_yes);
        confirmBtnNo = (TextView) findViewById(R.id.confirm_no);
        statusView = findViewById(R.id.status_view);
        statusIp = (TextView) findViewById(R.id.status_ip);
        statusConnection = (TextView) findViewById(R.id.status_connection);
        statusExtras = (TextView) findViewById(R.id.status_extras);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "glassnotify:screen");

        mockGPS = new MockGPS(this);
        mockGPS.start();

        server = new GlassServer(this);
        server.start();

        startService(new Intent(this, TiltToWakeService.class));

        ensureNotificationChannel();
        loadHistory();
        renderCurrent();
        updateStatus();
        handleNotificationIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        markIndexRead(currentIndex);
    }

    @Override
    protected void onPause() {
        super.onPause();
        isResumed = false;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNotificationIntent(intent);
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null || !intent.hasExtra(EXTRA_TIME)) return;
        if (confirmingClear) exitClearConfirmImmediate();
        if (detailMode) exitDetailMode();
        long time = intent.getLongExtra(EXTRA_TIME, System.currentTimeMillis());
        NotificationData target;
        synchronized (history) {
            currentIndex = 0;
            target = null;
            for (int i = 0; i < history.size(); i++) {
                if (history.get(i).time == time) {
                    currentIndex = i;
                    target = history.get(i);
                    break;
                }
            }
            if (target == null) {
                target = new NotificationData(
                        intent.getStringExtra(EXTRA_APP),
                        intent.getStringExtra(EXTRA_TITLE),
                        intent.getStringExtra(EXTRA_TEXT),
                        time);
            }
        }
        showNotification(target);
        markIndexRead(currentIndex);
        wakeScreen();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(dimScreen);
        if (wakeLock.isHeld()) wakeLock.release();
        server.stop();
        mockGPS.stop();
        stopService(new Intent(this, TiltToWakeService.class));
    }

    // --- NotificationServer.Listener ---

    @Override
    public void onNotificationReceived(final NotificationData notification) {
        synchronized (history) {
            history.add(0, notification);
            while (history.size() > MAX_HISTORY) {
                history.remove(history.size() - 1);
            }
        }
        saveHistory();

        postSystemNotification(notification);

        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                currentIndex = 0;
                if (confirmingClear) exitClearConfirmImmediate();
                if (detailMode) exitDetailMode();
                renderCurrent();
                if (isResumed) markIndexRead(0);
                else updateStatus();
                wakeScreen();
            }
        });
    }

    @Override
    public void onLocationReceived(double lat, double lon, double alt, float accuracy, long time) {
        mockGPS.publish(lat, lon, alt, accuracy, time);
        if (!gpsActive) {
            gpsActive = true;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    updateStatus();
                }
            });
        }
    }

    @Override
    public void onNavigationReceived(final String instruction, final String distance, final String eta, long time) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                navigationActive = true;
                navInstruction.setText(instruction);
                navDistance.setText(distance);
                navEta.setText(eta);
                notificationView.setVisibility(View.GONE);
                clearView.setVisibility(View.GONE);
                statusView.setVisibility(View.GONE);
                navigationView.setVisibility(View.VISIBLE);
                // Wake screen and keep it on during navigation
                handler.removeCallbacks(dimScreen);
                if (!wakeLock.isHeld()) wakeLock.acquire();
            }
        });
    }

    @Override
    public void onNavigationEnded() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                navigationActive = false;
                navigationView.setVisibility(View.GONE);
                renderCurrent();
                handler.removeCallbacks(dimScreen);
                handler.postDelayed(dimScreen, SCREEN_ON_DURATION_MS);
            }
        });
    }

    @Override
    public void onClientConnected(String address) {
        clientAddress = address;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                updateStatus();
            }
        });
    }

    @Override
    public void onClientDisconnected() {
        clientAddress = null;
        gpsActive = false;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                updateStatus();
            }
        });
    }

    // --- UI ---

    private void showNotification(NotificationData n) {
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        notificationView.setVisibility(View.VISIBLE);
        textApp.setVisibility(View.VISIBLE);
        textTime.setVisibility(View.VISIBLE);
        textApp.setText(n.app);
        textApp.setTextColor(n.read ? COLOR_READ : COLOR_UNREAD);
        textTitle.setText(n.title);
        textTitle.setTextColor(COLOR_TITLE_LIST);
        textBody.setText(n.text);
        textTime.setText(n.time > 0 ? timeFormat.format(new Date(n.time)) : "");
    }

    private void showEmptyState() {
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        notificationView.setVisibility(View.VISIBLE);
        textApp.setVisibility(View.GONE);
        textTime.setVisibility(View.GONE);
        textTitle.setText("No notifications");
        textTitle.setTextColor(COLOR_TITLE_LIST);
        textBody.setText("");
    }

    private void showClearScreen() {
        notificationView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        clearView.setVisibility(View.VISIBLE);
        int count;
        synchronized (history) {
            count = history.size();
        }
        clearMessage.setText(count == 1
                ? "Tap to clear 1 notification"
                : "Tap to clear " + count + " notifications");
    }

    private void renderCurrent() {
        if (currentIndex == -2) {
            showStatusScreen();
            return;
        }
        if (currentIndex == -1) {
            showClearScreen();
            return;
        }
        NotificationData n;
        synchronized (history) {
            if (history.isEmpty()) {
                showEmptyState();
                return;
            }
            if (currentIndex < 0) currentIndex = 0;
            if (currentIndex >= history.size()) currentIndex = history.size() - 1;
            n = history.get(currentIndex);
        }
        showNotification(n);
    }

    private void showStatusScreen() {
        notificationView.setVisibility(View.GONE);
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.VISIBLE);
        updateStatus();
    }

    private void clearAllHistory() {
        synchronized (history) {
            history.clear();
        }
        currentIndex = 0;
        saveHistory();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancelAll();
        renderCurrent();
        updateStatus();
        wakeScreen();
    }

    private void markIndexRead(int i) {
        boolean changed = false;
        synchronized (history) {
            if (i < 0 || i >= history.size()) return;
            NotificationData n = history.get(i);
            if (!n.read) {
                n.read = true;
                changed = true;
            }
        }
        if (changed) {
            saveHistory();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (currentIndex >= 0 && currentIndex < historySize()) {
                        textApp.setTextColor(COLOR_READ);
                    }
                    updateStatus();
                }
            });
        }
    }

    private int historySize() {
        synchronized (history) {
            return history.size();
        }
    }

    private int unreadCount() {
        int count = 0;
        synchronized (history) {
            for (NotificationData n : history) {
                if (!n.read) count++;
            }
        }
        return count;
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
                } catch (Exception ignored) {
                }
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
        if (!tmp.renameTo(f)) {
            tmp.delete();
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Notifications", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Forwarded notifications from connected clients");
        nm.createNotificationChannel(ch);
    }

    private void postSystemNotification(NotificationData n) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        int id = (int) (n.time & 0x7FFFFFFF);

        Intent open = new Intent(this, NotifyActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(EXTRA_APP, n.app);
        open.putExtra(EXTRA_TITLE, n.title);
        open.putExtra(EXTRA_TEXT, n.text);
        open.putExtra(EXTRA_TIME, n.time);

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, id, open, piFlags);

        String header = n.app.isEmpty() ? "Notify" : n.app;
        if (!n.title.isEmpty()) header = header + " · " + n.title;

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
            b.setPriority(Notification.PRIORITY_HIGH);
            b.setDefaults(Notification.DEFAULT_ALL);
        }
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(header)
                .setContentText(n.text)
                .setStyle(new Notification.BigTextStyle().bigText(n.text))
                .setAutoCancel(true)
                .setWhen(n.time)
                .setContentIntent(pi);

        nm.notify(id, b.build());
    }

    private void wakeScreen() {
        handler.removeCallbacks(dimScreen);
        if (!wakeLock.isHeld()) wakeLock.acquire();
        // During navigation, keep screen on indefinitely
        if (!navigationActive) {
            handler.postDelayed(dimScreen, SCREEN_ON_DURATION_MS);
        }
    }

    private void updateStatus() {
        String ip = getWifiIpAddress();
        statusIp.setText(ip + ":9876");
        if (clientAddress != null) {
            statusConnection.setText("Connected: " + clientAddress);
            statusConnection.setTextColor(0xFF4CAF50);
        } else {
            statusConnection.setText("Waiting for client...");
            statusConnection.setTextColor(0xFFFFAB40);
        }
        StringBuilder extras = new StringBuilder();
        if (gpsActive) extras.append("GPS");
        int unread = unreadCount();
        if (unread > 0) {
            if (extras.length() > 0) extras.append(" · ");
            extras.append(unread).append(" unread");
        }
        statusExtras.setText(extras.toString());
        statusExtras.setVisibility(extras.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private String getWifiIpAddress() {
        WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifiManager == null) return "?.?.?.?";
        WifiInfo wifiInfo = wifiManager.getConnectionInfo();
        int ip = wifiInfo.getIpAddress();
        if (ip == 0) return "no wifi";
        return String.format(Locale.US, "%d.%d.%d.%d",
                ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
    }

    // --- Input handling ---

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (confirmingClear) {
                    exitClearConfirmAnimated(null);
                } else if (detailMode) {
                    exitDetailModeAnimated();
                } else {
                    moveTaskToBack(true);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (pageAnimating) return true;
        if (confirmingClear) {
            return handleConfirmTouch(event);
        }
        if (detailMode) {
            return handleDetailTouch(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchStartX = event.getX();
                touchStartY = event.getY();
                touchStartTime = System.currentTimeMillis();
                break;
            case MotionEvent.ACTION_UP:
                float dx = event.getX() - touchStartX;
                float dy = event.getY() - touchStartY;
                long dt = System.currentTimeMillis() - touchStartTime;

                if (Math.abs(dy) > 100 && Math.abs(dy) > Math.abs(dx)) {
                    moveTaskToBack(true);
                    return true;
                }
                if (Math.abs(dx) > 100 && Math.abs(dx) > Math.abs(dy) * 1.5
                        && !navigationActive) {
                    stepHistory(dx < 0 ? +1 : -1);
                    return true;
                }
                if (dt > 800) {
                    moveTaskToBack(true);
                    return true;
                }
                if (Math.abs(dx) < 50 && Math.abs(dy) < 50) {
                    if (currentIndex == -1) {
                        enterClearConfirm();
                    } else if (currentIndex >= 0 && historySize() > 0) {
                        enterDetailMode();
                    }
                    return true;
                }
                break;
        }
        return super.dispatchTouchEvent(event);
    }

    private boolean handleDetailTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                detailDownX = event.getX();
                detailDownY = event.getY();
                detailDownTime = event.getDownTime();
                detailDispatching = true;
                forwardToScroll(MotionEvent.ACTION_DOWN, event);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (detailDispatching) {
                    forwardToScroll(MotionEvent.ACTION_MOVE, event);
                }
                return true;
            case MotionEvent.ACTION_UP: {
                float dx = event.getX() - detailDownX;
                float dy = event.getY() - detailDownY;
                long dt = event.getEventTime() - detailDownTime;
                boolean smallMove = Math.abs(dx) < 50 && Math.abs(dy) < 50;
                boolean verticalSwipe = Math.abs(dy) > 100 && Math.abs(dy) > Math.abs(dx);
                if (smallMove && dt < 800) {
                    cancelDetailDispatch(event);
                    exitDetailModeAnimated();
                    return true;
                }
                if (verticalSwipe) {
                    cancelDetailDispatch(event);
                    exitDetailModeAnimated();
                    return true;
                }
                if (dt > 800 && smallMove) {
                    cancelDetailDispatch(event);
                    exitDetailModeAnimated();
                    return true;
                }
                forwardToScroll(MotionEvent.ACTION_UP, event);
                detailDispatching = false;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                cancelDetailDispatch(event);
                return true;
        }
        return super.dispatchTouchEvent(event);
    }

    private void forwardToScroll(int action, MotionEvent source) {
        float syntheticY = DETAIL_ANCHOR_Y + (source.getX() - detailDownX);
        MotionEvent fake = MotionEvent.obtain(
                detailDownTime,
                source.getEventTime(),
                action,
                source.getX(),
                syntheticY,
                source.getMetaState());
        bodyScroll.dispatchTouchEvent(fake);
        fake.recycle();
    }

    private void cancelDetailDispatch(MotionEvent source) {
        if (!detailDispatching) return;
        forwardToScroll(MotionEvent.ACTION_CANCEL, source);
        detailDispatching = false;
    }

    private View visiblePageView() {
        if (currentIndex == -2) return statusView;
        if (currentIndex == -1) return clearView;
        return notificationView;
    }

    private void stepHistory(final int delta) {
        if (pageAnimating) return;
        final int newIndex;
        synchronized (history) {
            int next = currentIndex + delta;
            if (next < -2) next = -2;
            if (history.isEmpty()) {
                // Skip the clear-all screen when there's nothing to clear.
                if (next == -1) next = (delta < 0) ? -2 : 0;
                if (next > 0) next = 0;
            } else {
                if (next > history.size() - 1) next = history.size() - 1;
            }
            if (next == currentIndex) return;
            newIndex = next;
        }
        if (detailMode) exitDetailMode();

        final View oldView = visiblePageView();
        final int width = Math.max(oldView.getWidth(), 1);
        final float exitTx = -delta * width * PAGE_SLIDE_FRACTION;
        final float enterTx = delta * width * PAGE_SLIDE_FRACTION;

        pageAnimating = true;
        oldView.animate()
                .translationX(exitTx)
                .alpha(0f)
                .setDuration(PAGE_ANIM_DURATION_MS)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        oldView.setTranslationX(0f);
                        oldView.setAlpha(1f);

                        currentIndex = newIndex;
                        renderCurrent();

                        final View newView = visiblePageView();
                        newView.setTranslationX(enterTx);
                        newView.setAlpha(0f);
                        newView.animate()
                                .translationX(0f)
                                .alpha(1f)
                                .setDuration(PAGE_ANIM_DURATION_MS)
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageAnimating = false;
                                    }
                                })
                                .start();

                        if (currentIndex >= 0) markIndexRead(currentIndex);
                    }
                })
                .start();
        wakeScreen();
    }

    private void applyDetailLayout(NotificationData n) {
        textApp.setVisibility(View.GONE);
        detailDivider.setVisibility(View.VISIBLE);
        detailClose.setVisibility(View.VISIBLE);
        textTitle.setTextColor(COLOR_TITLE_DETAIL);
        textBody.setMaxLines(Integer.MAX_VALUE);
        textBody.setEllipsize(null);
        textBody.setText(n.text);
        ViewGroup.LayoutParams lp = bodyScroll.getLayoutParams();
        lp.height = (int) (150 * getResources().getDisplayMetrics().density);
        bodyScroll.setLayoutParams(lp);
        bodyScroll.scrollTo(0, 0);
    }

    private void applyListLayout() {
        textApp.setVisibility(View.VISIBLE);
        detailDivider.setVisibility(View.GONE);
        detailClose.setVisibility(View.GONE);
        detailClose.setAlpha(1f);
        detailClose.setScaleX(1f);
        detailClose.setScaleY(1f);
        textBody.setMaxLines(SUMMARY_BODY_MAX_LINES);
        textBody.setEllipsize(TextUtils.TruncateAt.END);
        ViewGroup.LayoutParams lp = bodyScroll.getLayoutParams();
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        bodyScroll.setLayoutParams(lp);
        bodyScroll.scrollTo(0, 0);
    }

    private void cancelDetailAnims() {
        notificationView.animate().cancel();
        detailDivider.animate().cancel();
        detailClose.animate().cancel();
        notificationView.setAlpha(1f);
        notificationView.setScaleX(1f);
        notificationView.setScaleY(1f);
        detailDivider.setScaleX(1f);
        detailClose.setAlpha(1f);
        detailClose.setScaleX(1f);
        detailClose.setScaleY(1f);
    }

    private void enterDetailMode() {
        if (detailMode || pageAnimating) return;
        final NotificationData n;
        synchronized (history) {
            if (currentIndex < 0 || currentIndex >= history.size()) return;
            n = history.get(currentIndex);
        }
        detailMode = true;
        pageAnimating = true;
        notificationView.animate()
                .alpha(0f)
                .scaleX(0.96f)
                .scaleY(0.96f)
                .setDuration(110)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        applyDetailLayout(n);
                        notificationView.setScaleX(0.96f);
                        notificationView.setScaleY(0.96f);
                        detailDivider.setPivotX(0f);
                        detailDivider.setScaleX(0f);
                        detailClose.setAlpha(0f);
                        detailClose.setScaleX(0.7f);
                        detailClose.setScaleY(0.7f);
                        notificationView.animate()
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(180)
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageAnimating = false;
                                    }
                                })
                                .start();
                        detailDivider.animate()
                                .scaleX(1f)
                                .setDuration(220)
                                .start();
                        detailClose.animate()
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(180)
                                .start();
                    }
                })
                .start();
        wakeScreen();
    }

    private void exitDetailMode() {
        if (!detailMode) return;
        cancelDetailAnims();
        pageAnimating = false;
        detailMode = false;
        applyListLayout();
        NotificationData n;
        synchronized (history) {
            if (currentIndex < 0 || currentIndex >= history.size()) return;
            n = history.get(currentIndex);
        }
        showNotification(n);
        wakeScreen();
    }

    private void exitDetailModeAnimated() {
        if (!detailMode) {
            return;
        }
        if (pageAnimating) {
            exitDetailMode();
            return;
        }
        final NotificationData n;
        synchronized (history) {
            if (currentIndex < 0 || currentIndex >= history.size()) {
                exitDetailMode();
                return;
            }
            n = history.get(currentIndex);
        }
        pageAnimating = true;
        detailDivider.setPivotX(0f);
        detailDivider.animate()
                .scaleX(0f)
                .setDuration(110)
                .start();
        detailClose.animate()
                .alpha(0f)
                .scaleX(0.7f)
                .scaleY(0.7f)
                .setDuration(140)
                .start();
        notificationView.animate()
                .alpha(0f)
                .scaleX(0.97f)
                .scaleY(0.97f)
                .setDuration(140)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        detailMode = false;
                        applyListLayout();
                        showNotification(n);
                        notificationView.setScaleX(1.03f);
                        notificationView.setScaleY(1.03f);
                        notificationView.animate()
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(160)
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageAnimating = false;
                                    }
                                })
                                .start();
                    }
                })
                .start();
        wakeScreen();
    }

    // --- Clear-all confirmation ---

    private void updateConfirmHighlight() {
        confirmBtnYes.setSelected(confirmYesHighlighted);
        confirmBtnNo.setSelected(!confirmYesHighlighted);
    }

    private void enterClearConfirm() {
        if (confirmingClear || pageAnimating) return;
        int count;
        synchronized (history) {
            count = history.size();
        }
        if (count == 0) return;

        confirmingClear = true;
        confirmYesHighlighted = false;
        confirmMessage.setText(count == 1
                ? "Clear 1 notification?"
                : "Clear " + count + " notifications?");
        updateConfirmHighlight();

        pageAnimating = true;
        clearView.animate()
                .alpha(0f)
                .scaleX(0.96f)
                .scaleY(0.96f)
                .setDuration(110)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        clearView.setVisibility(View.GONE);
                        clearView.setAlpha(1f);
                        clearView.setScaleX(1f);
                        clearView.setScaleY(1f);

                        confirmView.setVisibility(View.VISIBLE);
                        confirmView.setAlpha(0f);
                        confirmView.setScaleX(0.96f);
                        confirmView.setScaleY(0.96f);
                        confirmView.animate()
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(180)
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageAnimating = false;
                                    }
                                })
                                .start();
                    }
                })
                .start();
        wakeScreen();
    }

    private void exitClearConfirmImmediate() {
        if (!confirmingClear) return;
        confirmView.animate().cancel();
        clearView.animate().cancel();
        confirmView.setVisibility(View.GONE);
        confirmView.setAlpha(1f);
        confirmView.setScaleX(1f);
        confirmView.setScaleY(1f);
        clearView.setAlpha(1f);
        clearView.setScaleX(1f);
        clearView.setScaleY(1f);
        pageAnimating = false;
        confirmingClear = false;
    }

    private void exitClearConfirmAnimated(final Runnable beforeShow) {
        if (!confirmingClear) {
            if (beforeShow != null) beforeShow.run();
            return;
        }
        if (pageAnimating) {
            exitClearConfirmImmediate();
            if (beforeShow != null) beforeShow.run();
            renderCurrent();
            return;
        }
        pageAnimating = true;
        confirmView.animate()
                .alpha(0f)
                .scaleX(0.97f)
                .scaleY(0.97f)
                .setDuration(140)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        confirmingClear = false;
                        confirmView.setVisibility(View.GONE);
                        confirmView.setAlpha(1f);
                        confirmView.setScaleX(1f);
                        confirmView.setScaleY(1f);

                        if (beforeShow != null) beforeShow.run();

                        int hist;
                        synchronized (history) {
                            hist = history.size();
                        }
                        final View target;
                        if (hist == 0) {
                            target = notificationView;
                        } else {
                            clearView.setVisibility(View.VISIBLE);
                            target = clearView;
                        }
                        target.setAlpha(0f);
                        target.setScaleX(1.03f);
                        target.setScaleY(1.03f);
                        target.animate()
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(160)
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageAnimating = false;
                                    }
                                })
                                .start();
                    }
                })
                .start();
        wakeScreen();
    }

    private boolean handleConfirmTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchStartX = event.getX();
                touchStartY = event.getY();
                touchStartTime = System.currentTimeMillis();
                break;
            case MotionEvent.ACTION_UP: {
                float dx = event.getX() - touchStartX;
                float dy = event.getY() - touchStartY;
                long dt = System.currentTimeMillis() - touchStartTime;

                if (Math.abs(dy) > 100 && Math.abs(dy) > Math.abs(dx)) {
                    exitClearConfirmAnimated(null);
                    return true;
                }
                if (Math.abs(dx) > 100 && Math.abs(dx) > Math.abs(dy) * 1.5) {
                    confirmYesHighlighted = !confirmYesHighlighted;
                    updateConfirmHighlight();
                    wakeScreen();
                    return true;
                }
                if (dt > 800) {
                    exitClearConfirmAnimated(null);
                    return true;
                }
                if (Math.abs(dx) < 50 && Math.abs(dy) < 50) {
                    if (confirmYesHighlighted) {
                        exitClearConfirmAnimated(new Runnable() {
                            @Override
                            public void run() {
                                clearAllHistory();
                            }
                        });
                    } else {
                        exitClearConfirmAnimated(null);
                    }
                    return true;
                }
                break;
            }
        }
        return true;
    }

}
