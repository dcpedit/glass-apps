package com.glassbridge;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 100;
    private static final int MAX_LOG_LINES = 80;

    private TextView textDevice;
    private Button btnPickDevice;
    private Button btnToggleBridge;
    private Button btnOpenBtSettings;
    private Button btnOpenNotifAccess;
    private Button btnOpenBatterySettings;
    private TextView textPhoneIp;
    private EditText editInterval;
    private Button btnToggleGps;
    private Button btnTest;
    private Button btnPushTime;
    private Button btnWifiOff;
    private Button btnWifiOn;
    private TextView textStatus;
    private ScrollView logScroll;
    private LinearLayout logList;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String state = intent.getStringExtra(BridgeService.EXTRA_STATE);
            String detail = intent.getStringExtra(BridgeService.EXTRA_DETAIL);
            renderStatus(state, detail);
            // The button tracks user intent (KEY_BRIDGE_ACTIVE), not link state — but
            // the STOP path flips that pref. Refresh on every status broadcast so the
            // button can't lag behind if the service stops outside this activity.
            refreshBridgeButton();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        textDevice = (TextView) findViewById(R.id.text_device);
        btnPickDevice = (Button) findViewById(R.id.btn_pick_device);
        btnToggleBridge = (Button) findViewById(R.id.btn_toggle_bridge);
        btnOpenBtSettings = (Button) findViewById(R.id.btn_open_bt_settings);
        btnOpenNotifAccess = (Button) findViewById(R.id.btn_open_notif_access);
        btnOpenBatterySettings = (Button) findViewById(R.id.btn_open_battery_settings);
        textPhoneIp = (TextView) findViewById(R.id.text_phone_ip);
        editInterval = (EditText) findViewById(R.id.edit_interval);
        btnToggleGps = (Button) findViewById(R.id.btn_toggle_gps);
        btnTest = (Button) findViewById(R.id.btn_test);
        btnPushTime = (Button) findViewById(R.id.btn_push_time);
        btnWifiOff = (Button) findViewById(R.id.btn_wifi_off);
        btnWifiOn = (Button) findViewById(R.id.btn_wifi_on);
        textStatus = (TextView) findViewById(R.id.text_status);
        logScroll = (ScrollView) findViewById(R.id.log_scroll);
        logList = (LinearLayout) findViewById(R.id.log_list);

        btnPickDevice.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDevicePicker(); }
        });
        btnToggleBridge.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleBridge(); }
        });
        btnOpenBtSettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            }
        });
        btnOpenNotifAccess.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openNotificationAccessSettings();
            }
        });
        btnOpenBatterySettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openBatterySettings();
            }
        });
        btnToggleGps.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleGps(); }
        });
        btnTest.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendTestNotification(); }
        });
        btnPushTime.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pushTimeSync(); }
        });
        btnWifiOff.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendWifiCommand(false); }
        });
        btnWifiOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendWifiCommand(true); }
        });

        editInterval.setText(String.valueOf(Prefs.gpsIntervalMinutes(this)));
        editInterval.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                int n;
                try { n = Integer.parseInt(s.toString().trim()); }
                catch (NumberFormatException e) { return; }
                if (n < Prefs.MIN_INTERVAL_MIN) return;
                Prefs.get(MainActivity.this)
                        .edit()
                        .putInt(Prefs.KEY_GPS_INTERVAL_MIN, n)
                        .apply();
                if (Prefs.isGpsActive(MainActivity.this)) {
                    LocationAlarmReceiver.reschedule(MainActivity.this);
                    appendLog("GPS interval -> " + n + " min, alarm rescheduled");
                }
            }
        });

        requestRuntimePermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerReceiver(statusReceiver, new IntentFilter(BridgeService.ACTION_STATUS));
        refreshDeviceLabel();
        refreshBridgeButton();
        refreshGpsButton();
        refreshPhoneIp();
        renderStatus(BridgeService.currentState(), null);
        maybePromptNotificationAccess();
        maybePromptBatteryWhitelist();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(statusReceiver); }
        catch (IllegalArgumentException ignored) {}
    }

    // --- Device picker ---

    private void showDevicePicker() {
        if (!ensureBtPermission()) return;
        BluetoothAdapter adapter = getAdapter();
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth not available", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!adapter.isEnabled()) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_SHORT).show();
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            return;
        }

        Set<BluetoothDevice> bonded;
        try { bonded = adapter.getBondedDevices(); }
        catch (SecurityException e) {
            Toast.makeText(this, "Bluetooth permission missing", Toast.LENGTH_SHORT).show();
            return;
        }

        if (bonded == null || bonded.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("No paired devices")
                    .setMessage("Pair Glass in Android Bluetooth settings first, then come back here.")
                    .setPositiveButton("Open BT settings", (d, w) ->
                            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        final List<BluetoothDevice> devices = new ArrayList<>(bonded);
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice d = devices.get(i);
            String name;
            try { name = d.getName(); }
            catch (SecurityException e) { name = null; }
            if (name == null || name.isEmpty()) name = d.getAddress();
            labels[i] = name + "\n" + d.getAddress();
        }

        new AlertDialog.Builder(this)
                .setTitle("Choose Glass device")
                .setItems(labels, (dialog, which) -> {
                    BluetoothDevice picked = devices.get(which);
                    String name;
                    try { name = picked.getName(); }
                    catch (SecurityException e) { name = picked.getAddress(); }
                    if (name == null || name.isEmpty()) name = picked.getAddress();
                    Prefs.get(MainActivity.this).edit()
                            .putString(Prefs.KEY_GLASS_MAC, picked.getAddress())
                            .putString(Prefs.KEY_GLASS_NAME, name)
                            .apply();
                    refreshDeviceLabel();
                    appendLog("Picked " + name + " (" + picked.getAddress() + ")");
                    if (Prefs.isBridgeActive(MainActivity.this)) {
                        BridgeService.reconnect(MainActivity.this);
                    }
                })
                .show();
    }

    private void refreshDeviceLabel() {
        String mac = Prefs.glassMac(this);
        if (mac == null || mac.isEmpty()) {
            textDevice.setText("No device selected");
        } else {
            String name = Prefs.glassName(this);
            if (name == null || name.isEmpty()) name = mac;
            textDevice.setText(name + "  ·  " + mac);
        }
    }

    // --- Bridge toggle ---

    private void toggleBridge() {
        if (Prefs.isBridgeActive(this)) {
            BridgeService.stop(this);
            appendLog("Bridge stopped");
        } else {
            String mac = Prefs.glassMac(this);
            if (mac == null || mac.isEmpty()) {
                Toast.makeText(this, "Pick a Glass device first", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!ensureBtPermission()) return;
            BridgeService.start(this);
            appendLog("Bridge starting...");
        }
        refreshBridgeButton();
    }

    private void refreshBridgeButton() {
        btnToggleBridge.setText(Prefs.isBridgeActive(this) ? "Stop link" : "Start link");
    }

    // --- GPS toggle ---

    private void toggleGps() {
        if (Prefs.isGpsActive(this)) {
            Prefs.get(this).edit().putBoolean(Prefs.KEY_GPS_ACTIVE, false).apply();
            LocationAlarmReceiver.cancel(this);
            appendLog("GPS forwarding stopped");
        } else {
            if (!ensureLocationPermission()) return;
            Prefs.get(this).edit().putBoolean(Prefs.KEY_GPS_ACTIVE, true).apply();
            LocationAlarmReceiver.schedule(this);
            appendLog("GPS forwarding every " + Prefs.gpsIntervalMinutes(this) + " min");
        }
        refreshGpsButton();
    }

    private void refreshGpsButton() {
        btnToggleGps.setText(Prefs.isGpsActive(this) ? "Stop GPS" : "Start GPS");
    }

    // --- Test ---

    private void sendTestNotification() {
        String mac = Prefs.glassMac(this);
        if (mac == null || mac.isEmpty()) {
            Toast.makeText(this, "Pick a Glass device first", Toast.LENGTH_SHORT).show();
            return;
        }
        NotificationData test = new NotificationData(
                "Glass Bridge",
                "Test",
                "Hello from " + Build.MODEL + " at " + DateFormat.format("h:mm:ss a", new Date()),
                System.currentTimeMillis());
        BridgeService.enqueueForce(this, test.toJson());
        appendLog("Sent test notification");
    }

    private void sendWifiCommand(boolean enabled) {
        String mac = Prefs.glassMac(this);
        if (mac == null || mac.isEmpty()) {
            Toast.makeText(this, "Pick a Glass device first", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            JSONObject frame = new JSONObject();
            frame.put("type", Wire.TYPE_WIFI);
            frame.put("enabled", enabled);
            BridgeService.enqueueForce(this, frame.toString());
        } catch (org.json.JSONException e) {
            appendLog("Wifi frame build failed: " + e.getMessage());
            return;
        }
        boolean linked = BridgeService.STATE_CONNECTED.equals(BridgeService.currentState());
        String label = "WiFi " + (enabled ? "on" : "off");
        if (linked) {
            appendLog("Sent " + label + " command to Glass");
            Toast.makeText(this, label + " sent", Toast.LENGTH_SHORT).show();
        } else {
            appendLog("Queued " + label + " command (waiting for link)");
            Toast.makeText(this, "Queued — not currently linked", Toast.LENGTH_SHORT).show();
        }
    }

    private void pushTimeSync() {
        String mac = Prefs.glassMac(this);
        if (mac == null || mac.isEmpty()) {
            Toast.makeText(this, "Pick a Glass device first", Toast.LENGTH_SHORT).show();
            return;
        }
        BridgeService.pushTimeSync(this);
        boolean linked = BridgeService.STATE_CONNECTED.equals(BridgeService.currentState());
        if (linked) {
            appendLog("Pushed time sync to Glass");
            Toast.makeText(this, "Time sync sent", Toast.LENGTH_SHORT).show();
        } else {
            appendLog("Queued time sync (waiting for link)");
            Toast.makeText(this, "Queued — not currently linked", Toast.LENGTH_SHORT).show();
        }
    }

    // --- Status ---

    private void renderStatus(String state, String detail) {
        if (state == null) state = BridgeService.STATE_STOPPED;
        String label;
        switch (state) {
            case BridgeService.STATE_CONNECTED:    label = "Connected"; break;
            case BridgeService.STATE_CONNECTING:   label = "Connecting..."; break;
            case BridgeService.STATE_DISCONNECTED: label = "Disconnected"; break;
            case BridgeService.STATE_BT_OFF:       label = "Bluetooth off"; break;
            case BridgeService.STATE_NO_DEVICE:    label = "No device"; break;
            case BridgeService.STATE_NO_PERMISSION: label = "Permission needed"; break;
            case BridgeService.STATE_STOPPED:
            default:                                label = "Stopped"; break;
        }
        if (detail != null && !detail.isEmpty()) label = label + " · " + detail;
        textStatus.setText(label);
    }

    // --- Log ---

    private void appendLog(String msg) {
        TextView line = new TextView(this);
        String stamp = DateFormat.format("HH:mm:ss", new Date()).toString();
        line.setText(stamp + "  " + msg);
        line.setTextSize(12);
        line.setTextColor(0xFF333333);
        logList.addView(line);
        while (logList.getChildCount() > MAX_LOG_LINES) {
            logList.removeViewAt(0);
        }
        logScroll.post(new Runnable() {
            @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
        });
    }

    // --- IP ---

    private void refreshPhoneIp() {
        String ip = lanIpAddress();
        textPhoneIp.setText("http://" + (ip != null ? ip : "?.?.?.?") + ":9876");
    }

    private String lanIpAddress() {
        // Prefer the WiFi address if present; fall back to scanning interfaces (hotspot etc).
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                int raw = wifi.getConnectionInfo().getIpAddress();
                if (raw != 0) return Formatter.formatIpAddress(raw);
            }
        } catch (Exception ignored) {}

        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface iface = ifs.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // --- Permissions ---

    private void requestRuntimePermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private boolean ensureBtPermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED) return true;
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMISSIONS);
        return false;
    }

    private boolean ensureLocationPermission() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED) return true;
        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMISSIONS);
        return false;
    }

    private BluetoothAdapter getAdapter() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null) return bm.getAdapter();
        }
        return BluetoothAdapter.getDefaultAdapter();
    }

    // --- Notification listener access ---

    private void maybePromptNotificationAccess() {
        if (isNotificationListenerEnabled()) return;
        SharedPreferences prefs = Prefs.get(this);
        // Only ask once per install — user may decline and we don't want to nag.
        if (prefs.getBoolean("nl_prompted", false)) return;
        prefs.edit().putBoolean("nl_prompted", true).apply();

        new AlertDialog.Builder(this)
                .setTitle("Notification access")
                .setMessage("Glass Bridge needs notification access to forward notifications to Glass. Open the system setting now?")
                .setPositiveButton("Open settings", (d, w) ->
                        startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")))
                .setNegativeButton("Later", null)
                .show();
    }

    private void openNotificationAccessSettings() {
        Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        try {
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "Notification access page not available on this device",
                    Toast.LENGTH_LONG).show();
        }
    }

    private boolean isNotificationListenerEnabled() {
        ComponentName cn = new ComponentName(this, NotificationCaptureService.class);
        String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        if (enabled == null) return false;
        return enabled.contains(cn.flattenToString());
    }

    // --- Battery / background-activity whitelist ---

    private boolean isIgnoringBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void maybePromptBatteryWhitelist() {
        if (isIgnoringBatteryOptimizations()) return;
        SharedPreferences prefs = Prefs.get(this);
        if (prefs.getBoolean("battery_prompted", false)) return;
        prefs.edit().putBoolean("battery_prompted", true).apply();

        new AlertDialog.Builder(this)
                .setTitle("Background activity")
                .setMessage("Glass Bridge needs to run in the background to keep the Bluetooth link to Glass alive. Allow it to ignore battery optimization?\n\nOn OnePlus / ColorOS you also need to enable \"Allow background activity\" in App info → Battery — tap the Battery button afterwards.")
                .setPositiveButton("Open dialog", (d, w) -> requestIgnoreBatteryOptimizations())
                .setNegativeButton("Later", null)
                .show();
    }

    @SuppressWarnings("BatteryLife")
    private void requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        i.setData(Uri.parse("package:" + getPackageName()));
        try {
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            // Some OEMs hide the direct request screen; fall back to the list.
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (android.content.ActivityNotFoundException e2) {
                openAppDetails();
            }
        }
    }

    private void openBatterySettings() {
        if (!isIgnoringBatteryOptimizations()) {
            // Doze whitelist still missing — fastest path is the system Yes/No dialog.
            requestIgnoreBatteryOptimizations();
            appendLog("Also enable \"Allow background activity\" in App info → Battery");
            return;
        }
        // Doze handled; OEM-specific toggles (OnePlus \"Allow background activity\")
        // live in the per-app settings screen.
        openAppDetails();
        appendLog("Find Battery → \"Allow background activity\" / \"Unrestricted\"");
    }

    private void openAppDetails() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + getPackageName()));
        try {
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "App info screen not available", Toast.LENGTH_LONG).show();
        }
    }
}
