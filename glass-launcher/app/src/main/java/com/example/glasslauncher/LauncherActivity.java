package com.example.glasslauncher;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import com.example.glasslauncher.gesture.GestureActionMap;
import com.example.glasslauncher.gesture.GlassGestureHandler;
import com.example.glasslauncher.util.AppLaunchHelper;
import com.example.glasslauncher.util.PrefsManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Home screen launcher for Google Glass.
 * Displays installed apps as horizontally scrolling cards.
 * Handles Glass touchpad gestures for navigation and app launching.
 */
public class LauncherActivity extends Activity implements GlassGestureHandler.GestureListener {

    private static final String TAG = "GlassLauncher";

    // Pinned apps in display order (first = position 0, second = position 1, etc.)
    private static final List<String> PINNED_PACKAGES = Arrays.asList(
            "com.glassdisplay",
            "com.android.settings",
            "com.vescglass",
            "com.example.glassstream"
    );

    private static final long STATUS_UPDATE_INTERVAL_MS = 30000;

    private static final String ACCESSIBILITY_SERVICE_ID =
            "com.example.glasslauncher/com.example.glasslauncher.service.ButtonRemapService";

    // Touchpad-x to scroll-x scaling. Higher = faster scroll for the same
    // finger travel.
    private static final float DRAG_SCALE = 4.0f;
    private static final float MIN_FLING_VELOCITY = 50f;
    // Cap fling speed (px/sec, post-scale) so a hard flick doesn't fly off the
    // end at unreadable speed.
    private static final int MAX_FLING_VELOCITY_PX = 6000;
    private static final int SNAP_DURATION_MS = 220;
    // Cross-fade duration for selected/unselected card highlight.
    private static final int HIGHLIGHT_FADE_MS = 140;

    private MomentumScrollView scrollView;
    private LinearLayout appContainer;
    private TextView emptyText;
    private TextView dateTimeText;
    private TextView wifiText;
    private TextView batteryText;
    private TextView setupBanner;

    private final SimpleDateFormat dateTimeFormat =
            new SimpleDateFormat("EEE, MMM d  h:mm a", Locale.getDefault());

    private static final long LONG_PRESS_THRESHOLD_MS = 500;

    private List<AppInfo> apps;
    private int selectedIndex = 0;
    private GlassGestureHandler gestureHandler;
    private GestureActionMap gestureActionMap;
    private PrefsManager prefsManager;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean cameraLongPressHandled;

    private final Runnable statusUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, STATUS_UPDATE_INTERVAL_MS);
        }
    };

    private final Runnable cameraLongPressRunnable = new Runnable() {
        @Override
        public void run() {
            cameraLongPressHandled = true;
            Log.d(TAG, "Camera long press — going home");
            AppLaunchHelper.goHome(LauncherActivity.this);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launcher);

        scrollView = (MomentumScrollView) findViewById(R.id.scroll_view);
        appContainer = (LinearLayout) findViewById(R.id.app_container);
        emptyText = (TextView) findViewById(R.id.empty_text);
        dateTimeText = (TextView) findViewById(R.id.date_time_text);
        wifiText = (TextView) findViewById(R.id.wifi_text);
        batteryText = (TextView) findViewById(R.id.battery_text);
        setupBanner = (TextView) findViewById(R.id.setup_banner);

        prefsManager = new PrefsManager(this);
        gestureActionMap = new GestureActionMap(this);
        gestureHandler = new GlassGestureHandler(this);

        scrollView.setOnScrollListener(new MomentumScrollView.OnScrollListener() {
            @Override
            public void onScrollChanged(int x) {
                updateSelectedFromScroll();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadApps();
        selectedIndex = prefsManager.getSelectedIndex();
        if (selectedIndex >= apps.size()) {
            selectedIndex = 0;
        }
        populateAppCards();
        updateHighlight();
        scrollToSelected(false);
        handler.removeCallbacks(statusUpdateRunnable);
        statusUpdateRunnable.run();

        // Show setup banner if accessibility service is not enabled
        if (isAccessibilityServiceEnabled()) {
            setupBanner.setVisibility(View.GONE);
        } else {
            setupBanner.setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        prefsManager.setSelectedIndex(selectedIndex);
        handler.removeCallbacks(statusUpdateRunnable);
    }

    private void updateStatus() {
        dateTimeText.setText(dateTimeFormat.format(new Date()));

        // WiFi status \u2014 signal as filled/empty dots, e.g. "Home \u25cf\u25cf\u25cf\u25cb"
        WifiManager wifiManager = (WifiManager) getSystemService(WIFI_SERVICE);
        if (wifiManager != null && wifiManager.isWifiEnabled()) {
            WifiInfo wifiInfo = wifiManager.getConnectionInfo();
            if (wifiInfo != null && wifiInfo.getNetworkId() != -1) {
                String ssid = wifiInfo.getSSID();
                if (ssid != null) {
                    ssid = ssid.replace("\"", "");
                }
                int rssi = wifiInfo.getRssi();
                int bars = WifiManager.calculateSignalLevel(rssi, 4);
                StringBuilder signal = new StringBuilder(4);
                for (int i = 0; i < 4; i++) {
                    signal.append(i <= bars ? '\u2022' : '\u00b7');
                }
                wifiText.setText(ssid + "  " + signal);
            } else {
                wifiText.setText("No Wi-Fi");
            }
        } else {
            wifiText.setText("Wi-Fi off");
        }

        // Battery status
        Intent batteryStatus = registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batteryStatus != null) {
            int level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level >= 0 && scale > 0) {
                batteryText.setText((level * 100 / scale) + "%");
            }
        }
    }

    private void loadApps() {
        apps = new ArrayList<AppInfo>();
        PackageManager pm = getPackageManager();

        Intent mainIntent = new Intent(Intent.ACTION_MAIN);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolveInfos = pm.queryIntentActivities(mainIntent, 0);

        for (ResolveInfo ri : resolveInfos) {
            // Skip our own launcher from the list
            if (ri.activityInfo.packageName.equals(getPackageName())) {
                continue;
            }

            String label = ri.loadLabel(pm).toString();
            String packageName = ri.activityInfo.packageName;
            String activityName = ri.activityInfo.name;
            Drawable icon = ri.loadIcon(pm);

            apps.add(new AppInfo(label, packageName, activityName, icon));
        }

        // Sort: pinned apps first (in defined order), then alphabetically
        Collections.sort(apps, new Comparator<AppInfo>() {
            @Override
            public int compare(AppInfo a, AppInfo b) {
                int posA = PINNED_PACKAGES.indexOf(a.getPackageName());
                int posB = PINNED_PACKAGES.indexOf(b.getPackageName());
                if (posA >= 0 && posB >= 0) return posA - posB;
                if (posA >= 0) return -1;
                if (posB >= 0) return 1;
                return a.getLabel().compareToIgnoreCase(b.getLabel());
            }
        });

        Log.d(TAG, "Loaded " + apps.size() + " launchable apps");
    }

    private void populateAppCards() {
        appContainer.removeAllViews();

        if (apps.isEmpty()) {
            emptyText.setVisibility(View.VISIBLE);
            return;
        }
        emptyText.setVisibility(View.GONE);

        LayoutInflater inflater = getLayoutInflater();
        for (int i = 0; i < apps.size(); i++) {
            AppInfo app = apps.get(i);
            View card = inflater.inflate(R.layout.item_app, appContainer, false);

            ImageView icon = (ImageView) card.findViewById(R.id.app_icon);
            TextView label = (TextView) card.findViewById(R.id.app_label);

            icon.setImageDrawable(app.getIcon());
            label.setText(app.getLabel());

            applyLayeredBackground(card);
            card.setTag(i);
            appContainer.addView(card);
        }
    }

    /** Stack the selected drawable on top of the unselected; animate its alpha. */
    private void applyLayeredBackground(View card) {
        Drawable unselected = getResources().getDrawable(R.drawable.bg_app_card).mutate();
        Drawable selected = getResources().getDrawable(R.drawable.bg_app_card_selected).mutate();
        selected.setAlpha(0);
        LayerDrawable layered = new LayerDrawable(new Drawable[]{unselected, selected});
        card.setBackground(layered);
    }

    private void updateHighlight() {
        if (apps.isEmpty()) return;
        for (int i = 0; i < appContainer.getChildCount(); i++) {
            animateCardHighlight(appContainer.getChildAt(i), i == selectedIndex);
        }
    }

    private void animateCardHighlight(final View card, boolean selected) {
        Drawable bg = card.getBackground();
        if (!(bg instanceof LayerDrawable)) return;
        final Drawable selectedLayer = ((LayerDrawable) bg).getDrawable(1);
        int currentAlpha = selectedLayer.getAlpha();
        int targetAlpha = selected ? 255 : 0;
        if (currentAlpha == targetAlpha) return;

        Object prior = card.getTag(R.id.card_alpha_animator);
        if (prior instanceof ValueAnimator) {
            ((ValueAnimator) prior).cancel();
        }

        ValueAnimator anim = ValueAnimator.ofInt(currentAlpha, targetAlpha);
        anim.setDuration(HIGHLIGHT_FADE_MS);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                selectedLayer.setAlpha((int) a.getAnimatedValue());
                card.invalidate();
            }
        });
        card.setTag(R.id.card_alpha_animator, anim);
        anim.start();
    }

    private void scrollToSelected(final boolean smooth) {
        if (apps.isEmpty()) return;
        final View selected = appContainer.getChildAt(selectedIndex);
        if (selected == null) return;
        scrollView.post(new Runnable() {
            @Override
            public void run() {
                int target = centerScrollFor(selected);
                if (smooth) {
                    scrollView.smoothScrollToX(target, SNAP_DURATION_MS);
                } else {
                    scrollView.scrollTo(target, 0);
                }
            }
        });
    }

    private int centerScrollFor(View card) {
        int target = card.getLeft()
                - (scrollView.getWidth() / 2)
                + (card.getWidth() / 2);
        target = Math.max(0, target);
        int max = Math.max(0, appContainer.getWidth() - scrollView.getWidth());
        return Math.min(target, max);
    }

    /** Update selectedIndex to the card whose center is closest to the viewport center. */
    private void updateSelectedFromScroll() {
        if (apps.isEmpty()) return;
        int viewportCenter = scrollView.getScrollX() + scrollView.getWidth() / 2;
        int closestIdx = 0;
        int closestDist = Integer.MAX_VALUE;
        for (int i = 0; i < appContainer.getChildCount(); i++) {
            View card = appContainer.getChildAt(i);
            int cardCenter = card.getLeft() + card.getWidth() / 2;
            int dist = Math.abs(cardCenter - viewportCenter);
            if (dist < closestDist) {
                closestDist = dist;
                closestIdx = i;
            }
        }
        if (closestIdx != selectedIndex) {
            selectedIndex = closestIdx;
            updateHighlight();
        }
    }

    // --- Gesture handling ---

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        interceptDownForFlingStop(event);
        if (gestureHandler.onMotionEvent(event)) {
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        interceptDownForFlingStop(event);
        if (gestureHandler.onMotionEvent(event)) {
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    /** Halt any in-flight fling the instant the user touches down. */
    private void interceptDownForFlingStop(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            scrollView.stopFling();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // D-pad / keyboard fallback for testing on emulator
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                navigateNext();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                navigatePrev();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                launchSelected();
                return true;
            case KeyEvent.KEYCODE_CAMERA:
                if (event.getRepeatCount() == 0) {
                    cameraLongPressHandled = false;
                    handler.postDelayed(cameraLongPressRunnable, LONG_PRESS_THRESHOLD_MS);
                }
                return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_CAMERA) {
            handler.removeCallbacks(cameraLongPressRunnable);
            if (!cameraLongPressHandled) {
                Log.d(TAG, "Camera short press — opening camera");
                AppLaunchHelper.openCamera(this);
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // --- GestureListener implementation ---

    @Override
    public void onTap() {
        if (setupBanner.getVisibility() == View.VISIBLE) {
            openAccessibilitySettings();
            return;
        }
        int action = gestureActionMap.getAction(GestureActionMap.GESTURE_TAP);
        performAction(action);
    }

    @Override
    public void onHorizontalDragStart() {
        // Touch-down already stopped any animation; nothing to do here.
    }

    @Override
    public void onHorizontalDrag(float dx) {
        scrollView.scrollBy(Math.round(dx * DRAG_SCALE), 0);
    }

    @Override
    public void onHorizontalDragEnd(float velocityX) {
        if (Math.abs(velocityX) > MIN_FLING_VELOCITY) {
            int scaled = Math.round(velocityX * DRAG_SCALE);
            if (scaled > MAX_FLING_VELOCITY_PX) scaled = MAX_FLING_VELOCITY_PX;
            else if (scaled < -MAX_FLING_VELOCITY_PX) scaled = -MAX_FLING_VELOCITY_PX;
            scrollView.startFling(scaled);
        }
        // No snap — selection follows whichever card is closest to the
        // viewport center, updated continuously via the scroll listener.
    }

    @Override
    public void onSwipeDown() {
        int action = gestureActionMap.getAction(GestureActionMap.GESTURE_SWIPE_DOWN);
        performAction(action);
    }

    @Override
    public void onTwoFingerTap() {
        int action = gestureActionMap.getAction(GestureActionMap.GESTURE_TWO_FINGER_TAP);
        performAction(action);
    }

    @Override
    public void onLongPress() {
        int action = gestureActionMap.getAction(GestureActionMap.GESTURE_LONG_PRESS);
        performAction(action);
    }

    private void performAction(int action) {
        switch (action) {
            case GestureActionMap.ACTION_LAUNCH_APP:
                launchSelected();
                break;
            case GestureActionMap.ACTION_NAVIGATE_NEXT:
                navigateNext();
                break;
            case GestureActionMap.ACTION_NAVIGATE_PREV:
                navigatePrev();
                break;
            case GestureActionMap.ACTION_OPEN_SETTINGS:
                AppLaunchHelper.openSettings(this);
                break;
            case GestureActionMap.ACTION_GO_HOME:
                // Already home, no-op
                break;
            case GestureActionMap.ACTION_APP_INFO:
                showAppInfo();
                break;
        }
    }

    private void navigateNext() {
        if (apps.isEmpty()) return;
        if (selectedIndex >= apps.size() - 1) return;
        selectedIndex++;
        updateHighlight();
        scrollToSelected(true);
    }

    private void navigatePrev() {
        if (apps.isEmpty()) return;
        if (selectedIndex <= 0) return;
        selectedIndex--;
        updateHighlight();
        scrollToSelected(true);
    }

    private void launchSelected() {
        if (apps.isEmpty() || selectedIndex >= apps.size()) return;
        AppInfo app = apps.get(selectedIndex);
        Log.d(TAG, "Launching: " + app.getLabel());
        AppLaunchHelper.launchApp(this, app.getPackageName(), app.getActivityName());
    }

    private boolean isAccessibilityServiceEnabled() {
        String enabledServices = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabledServices)) return false;
        return enabledServices.contains(ACCESSIBILITY_SERVICE_ID);
    }

    private void openAccessibilitySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to open accessibility settings", e);
        }
    }

    private void showAppInfo() {
        if (apps.isEmpty() || selectedIndex >= apps.size()) return;
        AppInfo app = apps.get(selectedIndex);
        try {
            Intent intent = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(android.net.Uri.parse("package:" + app.getPackageName()));
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to show app info for " + app.getPackageName(), e);
        }
    }
}
