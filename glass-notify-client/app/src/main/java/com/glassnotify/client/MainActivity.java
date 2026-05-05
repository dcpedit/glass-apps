package com.glassnotify.client;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int MAX_LOG_LINES = 50;

    private EditText editHost;
    private EditText editInterval;
    private Button btnToggle;
    private Button btnTest;
    private TextView textStatus;
    private LinearLayout logList;
    private ScrollView logScroll;

    private int logCount = 0;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String status = intent.getStringExtra(GlassClient.EXTRA_STATUS);
            if (status != null) {
                textStatus.setText(status);
                addLog(status);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        editHost = (EditText) findViewById(R.id.edit_host);
        editInterval = (EditText) findViewById(R.id.edit_interval);
        btnToggle = (Button) findViewById(R.id.btn_toggle);
        btnTest = (Button) findViewById(R.id.btn_test);
        textStatus = (TextView) findViewById(R.id.text_status);
        logList = (LinearLayout) findViewById(R.id.log_list);
        logScroll = (ScrollView) findViewById(R.id.log_scroll);

        // Restore saved host, GPS interval, and GPS-active flag
        SharedPreferences prefs = Prefs.get(this);
        editHost.setText(prefs.getString(Prefs.KEY_HOST, ""));
        editInterval.setText(String.valueOf(Prefs.gpsIntervalMinutes(this)));
        applyActiveState(prefs.getBoolean(Prefs.KEY_GPS_ACTIVE, false));

        btnToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Prefs.isGpsActive(MainActivity.this)) {
                    stopGps();
                } else {
                    startGps();
                }
            }
        });

        btnTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendTest();
            }
        });

        // Request permissions
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
        }
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, 2);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(GlassClient.ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(statusReceiver, filter);
        }
        checkNotificationAccess();
    }

    @Override
    protected void onPause() {
        super.onPause();
        unregisterReceiver(statusReceiver);
    }

    private void startGps() {
        String host = editHost.getText().toString().trim();
        if (host.isEmpty()) {
            textStatus.setText("Enter Glass IP address");
            return;
        }

        int interval = parseIntervalOrDefault();
        editInterval.setText(String.valueOf(interval));

        Prefs.get(this).edit()
                .putString(Prefs.KEY_HOST, host)
                .putInt(Prefs.KEY_GPS_INTERVAL_MIN, interval)
                .putBoolean(Prefs.KEY_GPS_ACTIVE, true)
                .apply();

        LocationAlarmReceiver.schedule(this);
        applyActiveState(true);
        textStatus.setText("GPS forwarding every " + interval + " min");
        addLog("GPS forwarding enabled (" + interval + " min, " + host + ")");
    }

    private void stopGps() {
        Prefs.get(this).edit().putBoolean(Prefs.KEY_GPS_ACTIVE, false).apply();
        LocationAlarmReceiver.cancel(this);
        applyActiveState(false);
        textStatus.setText("GPS forwarding stopped");
        addLog("GPS forwarding disabled");
    }

    private void sendTest() {
        String host = editHost.getText().toString().trim();
        if (host.isEmpty()) {
            textStatus.setText("Enter Glass IP address");
            return;
        }
        // Persist host so the test reflects what the user just typed
        Prefs.get(this).edit().putString(Prefs.KEY_HOST, host).apply();
        addLog("Sending test to " + host);
        GlassClient.postTest(this, host);
    }

    private void applyActiveState(boolean active) {
        btnToggle.setText(active ? "Stop GPS" : "Start GPS");
        editInterval.setEnabled(!active);
    }

    private int parseIntervalOrDefault() {
        try {
            int n = Integer.parseInt(editInterval.getText().toString().trim());
            return Math.max(Prefs.MIN_INTERVAL_MIN, n);
        } catch (NumberFormatException e) {
            return Prefs.DEFAULT_INTERVAL_MIN;
        }
    }

    private void checkNotificationAccess() {
        if (!isNotificationAccessGranted()) {
            textStatus.setText("Notification access required — tap status to grant");
            textStatus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openNotificationAccessSettings();
                }
            });
        } else {
            textStatus.setOnClickListener(null);
        }
    }

    private boolean isNotificationAccessGranted() {
        String listeners = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        if (TextUtils.isEmpty(listeners)) return false;
        ComponentName cn = new ComponentName(this, NotificationCaptureService.class);
        return listeners.contains(cn.flattenToString());
    }

    private void openNotificationAccessSettings() {
        startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
    }

    private void addLog(String message) {
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
        String time = sdf.format(new Date());

        TextView tv = new TextView(this);
        tv.setText(time + "  " + message);
        tv.setTextSize(12);
        tv.setPadding(0, 2, 0, 2);
        logList.addView(tv);
        logCount++;

        // Trim old entries
        while (logCount > MAX_LOG_LINES) {
            logList.removeViewAt(0);
            logCount--;
        }

        logScroll.post(new Runnable() {
            @Override
            public void run() {
                logScroll.fullScroll(ScrollView.FOCUS_DOWN);
            }
        });
    }
}
