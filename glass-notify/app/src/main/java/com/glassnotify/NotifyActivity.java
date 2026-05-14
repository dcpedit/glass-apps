package com.glassnotify;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public class NotifyActivity extends Activity {

    private static final long SCREEN_ON_DURATION_MS = 8000;
    private static final long PAGE_ANIM_DURATION_MS = 160;
    private static final float PAGE_SLIDE_FRACTION = 0.30f;
    private static final int COLOR_UNREAD = 0xFFFFAB40;
    private static final int COLOR_READ = 0xFF666666;
    private static final int COLOR_TITLE_LIST = 0xFFFFAB40;
    private static final int COLOR_TITLE_DETAIL = 0xFFFFFFFF;
    private static final int SUMMARY_BODY_MAX_LINES = 4;
    public static final String EXTRA_APP = "n_app";
    public static final String EXTRA_TITLE = "n_title";
    public static final String EXTRA_TEXT = "n_text";
    public static final String EXTRA_TIME = "n_time";
    public static final String EXTRA_CARD_TAG = "n_card_tag";

    private PowerManager.WakeLock wakeLock;
    private Handler handler;

    private View notificationView;
    private TextView textTitle;
    private TextView textBody;
    private ScrollView bodyScroll;
    private View detailDivider;
    private TextView detailClose;
    private TextView textTime;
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

    private List<NotificationData> history = new ArrayList<>();
    private int currentIndex = 0;
    private boolean detailMode = false;
    private boolean isResumed = false;
    private boolean pageAnimating = false;
    private boolean confirmingClear = false;
    private boolean confirmYesHighlighted = false;
    private boolean detailFromCardTap = false;
    private float detailDownX;
    private float detailDownY;
    private long detailDownTime;
    private int detailScrollStart = 0;
    // Detail-mode gesture direction lock. 0=undecided, 1=horizontal, 2=vertical.
    // We don't apply text scrolling until direction is committed.
    private static final int DIR_UNDECIDED = 0;
    private static final int DIR_HORIZONTAL = 1;
    private static final int DIR_VERTICAL = 2;
    private static final float DIR_LOCK_THRESHOLD = 22f;
    private static final float JITTER_DEADZONE = 1f;
    private int detailDirection = DIR_UNDECIDED;
    // X position when direction committed to horizontal. Scroll math is anchored
    // here (not at touch-down) so the dead-zone units before commit don't
    // produce a jump when scroll engages.
    private float detailCommitX;
    private float detailLastAppliedX;
    private final float[] detailMedianBuf = new float[3];
    private int detailMedianCount = 0;
    // List-view direction lock. Tracks whether the gesture exceeded threshold
    // in either axis during MOVE, so a short-but-decisive swipe is classified
    // as a swipe at UP even when start-to-end displacement looks tap-sized.
    private int listDirection = DIR_UNDECIDED;
    private final SimpleDateFormat timeFormat =
            new SimpleDateFormat("h:mm a · MMM d", Locale.US);
    private final SimpleDateFormat shortTimeFormat =
            new SimpleDateFormat("h:mm a", Locale.US);

    private float touchStartX, touchStartY;
    private long touchStartTime;

    private final Runnable dimScreen = new Runnable() {
        @Override
        public void run() {
            if (wakeLock.isHeld()) wakeLock.release();
        }
    };

    private final BroadcastReceiver serviceReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (BtServerService.ACTION_HISTORY_CHANGED.equals(action)) {
                onHistoryChanged();
            } else if (BtServerService.ACTION_STATUS_CHANGED.equals(action)) {
                updateStatus();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_notify);

        handler = new Handler();

        notificationView = findViewById(R.id.notification_view);
        textTitle = (TextView) findViewById(R.id.text_title);
        textBody = (TextView) findViewById(R.id.text_body);
        bodyScroll = (ScrollView) findViewById(R.id.body_scroll);
        detailDivider = findViewById(R.id.detail_divider);
        detailClose = (TextView) findViewById(R.id.detail_close);
        detailClose.setSelected(true);
        textTime = (TextView) findViewById(R.id.text_time);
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

        // Make sure the background service is alive — it owns the BT acceptor,
        // the notification history and the time-sync handler.
        startService(new Intent(this, BtServerService.class));

        refreshHistorySnapshot();
        renderCurrent();
        updateStatus();
        handleNotificationIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        IntentFilter f = new IntentFilter();
        f.addAction(BtServerService.ACTION_HISTORY_CHANGED);
        f.addAction(BtServerService.ACTION_STATUS_CHANGED);
        registerReceiver(serviceReceiver, f);
        refreshHistorySnapshot();
        renderCurrent();
        updateStatus();
        if (currentIndex >= 0) markIndexRead(currentIndex);
    }

    @Override
    protected void onPause() {
        super.onPause();
        isResumed = false;
        try { unregisterReceiver(serviceReceiver); }
        catch (IllegalArgumentException ignored) {}
    }

    private void refreshHistorySnapshot() {
        history = BtServerService.snapshotHistory();
    }

    private void onHistoryChanged() {
        refreshHistorySnapshot();
        if (detailMode) {
            // Don't yank the user out of detail mode mid-read.
            updateStatus();
            return;
        }
        if (confirmingClear) exitClearConfirmImmediate();
        if (isResumed) {
            currentIndex = 0;
            renderCurrent();
            markIndexRead(0);
        } else {
            updateStatus();
        }
        wakeScreen();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNotificationIntent(intent);
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null || !intent.hasExtra(EXTRA_TIME)) {
            // Generic re-entry (voice trigger, launcher, etc.). If we previously
            // left the activity in detail mode from a card-tap session,
            // detailMode and detailFromCardTap would still be set — making a
            // subsequent list-view dismiss jump to the timeline instead of to
            // the list. Reset to list view so the user lands where they expect.
            if (detailMode) exitDetailMode();
            return;
        }
        if (confirmingClear) exitClearConfirmImmediate();
        if (detailMode) exitDetailMode();
        long time = intent.getLongExtra(EXTRA_TIME, System.currentTimeMillis());
        refreshHistorySnapshot();
        NotificationData target = null;
        currentIndex = 0;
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
        showNotification(target);
        markIndexRead(currentIndex);
        wakeScreen();
        detailFromCardTap = true;
        enterDetailModeImmediate(target);

        String cardTag = intent.getStringExtra(EXTRA_CARD_TAG);
        if (cardTag != null) {
            Intent unpub = new Intent(this, CardPublisherService.class);
            unpub.setAction(CardPublisherService.ACTION_UNPUBLISH);
            unpub.putExtra(CardPublisherService.EXTRA_TAG, cardTag);
            startService(unpub);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(dimScreen);
        if (wakeLock.isHeld()) wakeLock.release();
        // Do NOT stop BtServerService here — it owns the persistent BT link and
        // must survive the activity going away. The user can stop it via the
        // app launcher / system kill if they really want to.
    }

    // --- UI ---

    private void showNotification(NotificationData n) {
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        notificationView.setVisibility(View.VISIBLE);
        textTime.setVisibility(View.VISIBLE);
        textTitle.setText(n.title);
        // Title colour now carries the read/unread signal (used to live on the
        // app-name row which has been removed).
        textTitle.setTextColor(n.read ? COLOR_READ : COLOR_UNREAD);
        textBody.setText(n.text);
        timeFormat.setTimeZone(TimeZone.getDefault());
        textTime.setText(n.time > 0 ? timeFormat.format(new Date(n.time)) : "");
    }

    private void showEmptyState() {
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        notificationView.setVisibility(View.VISIBLE);
        textTime.setVisibility(View.GONE);
        textTitle.setText("No notifications");
        textTitle.setTextColor(COLOR_TITLE_LIST);
        textBody.setText("");
    }

    private void showClearScreen() {
        notificationView.setVisibility(View.GONE);
        statusView.setVisibility(View.GONE);
        clearView.setVisibility(View.VISIBLE);
        int count = history.size();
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
        if (history.isEmpty()) {
            showEmptyState();
            return;
        }
        if (currentIndex < 0) currentIndex = 0;
        if (currentIndex >= history.size()) currentIndex = history.size() - 1;
        showNotification(history.get(currentIndex));
    }

    private void showStatusScreen() {
        notificationView.setVisibility(View.GONE);
        clearView.setVisibility(View.GONE);
        statusView.setVisibility(View.VISIBLE);
        updateStatus();
    }

    private void clearAllHistory() {
        BtServerService.clearAllHistory(this);
        // The broadcast will refresh our snapshot and re-render, but kick the
        // UI immediately too so the action feels instant.
        refreshHistorySnapshot();
        currentIndex = 0;
        renderCurrent();
        updateStatus();
        wakeScreen();
    }

    private void markIndexRead(int i) {
        if (i < 0 || i >= history.size()) return;
        NotificationData n = history.get(i);
        if (n.read) return;
        // Mark in service (canonical store + persistence + broadcast). The
        // snapshot we hold also gets flipped so this paint cycle reflects it.
        BtServerService.markIndexRead(i);
        n.read = true;
        if (currentIndex >= 0 && currentIndex < history.size() && !detailMode) {
            // Only update list-mode tint here. Detail mode uses
            // COLOR_TITLE_DETAIL and recolors itself on next showNotification.
            textTitle.setTextColor(COLOR_READ);
        }
        updateStatus();
    }

    private int historySize() {
        return history.size();
    }

    private void wakeScreen() {
        handler.removeCallbacks(dimScreen);
        if (!wakeLock.isHeld()) wakeLock.acquire();
        handler.postDelayed(dimScreen, SCREEN_ON_DURATION_MS);
    }

    private void updateStatus() {
        statusIp.setText(getBtAdapterLabel());
        String peer = BtServerService.connectedPeer();
        long lastReq = BtServerService.lastRequestTime();
        if (peer != null) {
            statusConnection.setText("Linked: " + peer);
            statusConnection.setTextColor(0xFF4CAF50);
        } else if (lastReq > 0) {
            shortTimeFormat.setTimeZone(TimeZone.getDefault());
            statusConnection.setText("Last frame: " + shortTimeFormat.format(new Date(lastReq)));
            statusConnection.setTextColor(0xFF4CAF50);
        } else {
            statusConnection.setText("Listening...");
            statusConnection.setTextColor(0xFFFFAB40);
        }
        StringBuilder extras = new StringBuilder();
        if (BtServerService.gpsActive()) extras.append("GPS");
        int unread = BtServerService.unreadCount();
        if (unread > 0) {
            if (extras.length() > 0) extras.append(" · ");
            extras.append(unread).append(" unread");
        }
        statusExtras.setText(extras.toString());
        statusExtras.setVisibility(extras.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private String getBtAdapterLabel() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return "No Bluetooth";
        if (!adapter.isEnabled()) return "Bluetooth off";
        String name = adapter.getName();
        if (name == null || name.isEmpty()) name = "Glass";
        return "BT: " + name;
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
        if (processMotionEvent(event)) return true;
        return super.dispatchTouchEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        // Glass touchpad has InputDevice.SOURCE_TOUCHPAD, so its motion events
        // arrive here, not through dispatchTouchEvent.
        if (processMotionEvent(event)) return true;
        return super.onGenericMotionEvent(event);
    }

    private boolean processMotionEvent(MotionEvent event) {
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
                listDirection = DIR_UNDECIDED;
                break;
            case MotionEvent.ACTION_MOVE: {
                // Commit direction the first time motion clearly exceeds the
                // lock threshold in either axis. Same machinery as detail mode:
                // horizontal needs a 1.5x dominance margin so a slight sideways
                // wander on a downward swipe doesn't lock as horizontal.
                if (listDirection == DIR_UNDECIDED) {
                    float mdx = event.getX() - touchStartX;
                    float mdy = event.getY() - touchStartY;
                    if (Math.abs(mdx) > DIR_LOCK_THRESHOLD
                            && Math.abs(mdx) > Math.abs(mdy) * 1.5f) {
                        listDirection = DIR_HORIZONTAL;
                    } else if (Math.abs(mdy) > DIR_LOCK_THRESHOLD
                            && Math.abs(mdy) > Math.abs(mdx)) {
                        listDirection = DIR_VERTICAL;
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
                float dx = event.getX() - touchStartX;
                float dy = event.getY() - touchStartY;
                long dt = System.currentTimeMillis() - touchStartTime;

                // Direction committed mid-gesture: classify as a swipe even if
                // start-to-end displacement is now small (e.g., short flick).
                if (listDirection == DIR_VERTICAL) {
                    moveTaskToBack(true);
                    return true;
                }
                if (listDirection == DIR_HORIZONTAL) {
                    stepHistory(dx < 0 ? +1 : -1);
                    return true;
                }

                // No direction committed: gesture stayed inside the lock zone.
                // Distinguish long-press dismiss from tap-to-open-detail.
                if (dt > 800) {
                    moveTaskToBack(true);
                    return true;
                }
                if (currentIndex == -1) {
                    enterClearConfirm();
                } else if (currentIndex >= 0 && historySize() > 0) {
                    enterDetailMode();
                }
                return true;
        }
        return false;
    }

    private boolean handleDetailTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                detailDownX = event.getX();
                detailDownY = event.getY();
                detailDownTime = event.getDownTime();
                detailScrollStart = bodyScroll.getScrollY();
                detailDirection = DIR_UNDECIDED;
                detailMedianCount = 0;
                detailLastAppliedX = detailDownX;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float currentX = detailMedianFilter(event.getX());
                float dx = currentX - detailDownX;
                float dy = event.getY() - detailDownY;

                if (detailDirection == DIR_UNDECIDED) {
                    // Horizontal needs a 1.5x dominance margin so a vertical
                    // dismiss with slight finger wander doesn't lock as scroll.
                    if (Math.abs(dx) > DIR_LOCK_THRESHOLD
                            && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        detailDirection = DIR_HORIZONTAL;
                        detailCommitX = currentX;
                        detailLastAppliedX = currentX;
                    } else if (Math.abs(dy) > DIR_LOCK_THRESHOLD && Math.abs(dy) > Math.abs(dx)) {
                        detailDirection = DIR_VERTICAL;
                    } else {
                        return true;
                    }
                }

                if (detailDirection == DIR_HORIZONTAL
                        && Math.abs(currentX - detailLastAppliedX) >= JITTER_DEADZONE) {
                    // Forward swipe (currentX > commitX) reveals more body.
                    // scrollY grows as content moves up under the viewport.
                    int target = detailScrollStart + (int) (currentX - detailCommitX);
                    if (target < 0) target = 0;
                    int max = maxBodyScroll();
                    if (target > max) target = max;
                    bodyScroll.scrollTo(0, target);
                    detailLastAppliedX = currentX;
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                float dx = event.getX() - detailDownX;
                float dy = event.getY() - detailDownY;
                long dt = event.getEventTime() - detailDownTime;

                // Once the gesture committed to horizontal scrolling, lifting
                // never dismisses — even if the finger ended back near the
                // start position (which would otherwise look like a tap).
                if (detailDirection == DIR_HORIZONTAL) {
                    return true;
                }

                boolean smallMove = Math.abs(dx) < 50 && Math.abs(dy) < 50;
                boolean fastDownFlick = dt > 0 && dy > 30 && dy * 1000f / dt > 600f;
                boolean verticalSwipe = dy > Math.abs(dx) && (dy > 60 || fastDownFlick);
                if (smallMove && dt < 800) {
                    exitDetailModeAnimated();
                    return true;
                }
                if (verticalSwipe) {
                    exitDetailModeAnimated();
                    return true;
                }
                if (dt > 800 && smallMove) {
                    exitDetailModeAnimated();
                    return true;
                }
                // Horizontal swipe already applied during MOVE; nothing more to do.
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                return true;
        }
        return false;
    }

    private float detailMedianFilter(float x) {
        if (detailMedianCount < 3) {
            detailMedianBuf[detailMedianCount++] = x;
            return x;
        }
        detailMedianBuf[0] = detailMedianBuf[1];
        detailMedianBuf[1] = detailMedianBuf[2];
        detailMedianBuf[2] = x;
        float a = detailMedianBuf[0], b = detailMedianBuf[1], c = detailMedianBuf[2];
        if (a > b) { float t = a; a = b; b = t; }
        if (b > c) { float t = b; b = c; c = t; }
        if (a > b) { float t = a; a = b; b = t; }
        return b;
    }

    private int maxBodyScroll() {
        if (bodyScroll.getChildCount() == 0) return 0;
        View child = bodyScroll.getChildAt(0);
        return Math.max(0, child.getHeight() - bodyScroll.getHeight());
    }

    private View visiblePageView() {
        if (currentIndex == -2) return statusView;
        if (currentIndex == -1) return clearView;
        return notificationView;
    }

    private void stepHistory(final int delta) {
        if (pageAnimating) return;
        final int newIndex;
        {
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

    private void enterDetailModeImmediate(NotificationData n) {
        if (detailMode || n == null) return;
        cancelDetailAnims();
        pageAnimating = false;
        detailMode = true;
        applyDetailLayout(n);
    }

    private void enterDetailMode() {
        if (detailMode || pageAnimating) return;
        detailFromCardTap = false;
        if (currentIndex < 0 || currentIndex >= history.size()) return;
        final NotificationData n = history.get(currentIndex);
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
        detailFromCardTap = false;
        applyListLayout();
        if (currentIndex < 0 || currentIndex >= history.size()) return;
        showNotification(history.get(currentIndex));
        wakeScreen();
    }

    private void exitDetailModeAnimated() {
        if (!detailMode) {
            return;
        }
        if (detailFromCardTap) {
            // User came from a timeline card tap; swipe should return to timeline,
            // not surface an unrelated summary in this activity.
            detailFromCardTap = false;
            detailMode = false;
            applyListLayout();
            moveTaskToBack(true);
            return;
        }
        if (pageAnimating) {
            exitDetailMode();
            return;
        }
        if (currentIndex < 0 || currentIndex >= history.size()) {
            exitDetailMode();
            return;
        }
        final NotificationData n = history.get(currentIndex);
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
        int count = history.size();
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

                        int hist = history.size();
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
