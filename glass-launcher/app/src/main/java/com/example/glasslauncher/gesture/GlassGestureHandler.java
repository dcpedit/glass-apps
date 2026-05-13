package com.example.glasslauncher.gesture;

import android.util.Log;
import android.view.MotionEvent;

/**
 * Handles Glass touchpad gestures by interpreting raw MotionEvents
 * from onGenericMotionEvent(). Uses simple velocity/distance thresholds
 * instead of the GDK GestureDetector (which may not be available at compile time).
 *
 * Glass touchpad delivers MotionEvents via the generic motion event path.
 * The touchpad coordinate space is roughly 0-1000 in X and 0-1000 in Y.
 *
 * Horizontal motion is delivered to the listener as a real-time drag stream:
 * onHorizontalDragStart -> onHorizontalDrag(dx)... -> onHorizontalDragEnd(velocityX).
 *
 * Jitter rejection uses a windowed net-motion check: a ring buffer of recent
 * (timestamp, x) samples is queried for the signed sum of motion over the last
 * ~80ms. Sign-flip noise (+1, -1, +1, -1) sums to ~0 and is rejected. Sustained
 * motion accumulates linearly and crosses the threshold. Velocity at lift is
 * computed from the same window, so a finger that paused before lifting yields
 * zero velocity (no fling).
 */
public class GlassGestureHandler {

    private static final String TAG = "GlassLauncher";

    private static final float SCROLL_START_THRESHOLD = 4f;
    // Motion below this radius from touch-down could still be a tap. A gesture
    // only commits to scroll mode once it crosses this OR exceeds the tap
    // decision timeout — so a tap with a few units of natural finger wobble
    // (which clears SCROLL_START_THRESHOLD) is still treated as a tap.
    private static final float TAP_RADIUS = 12f;
    private static final long TAP_DECISION_TIMEOUT_MS = 150L;
    // Minimum cumulative dx vs lastAppliedX before we apply a scrollBy. Sub-pixel
    // safety net; the real jitter rejection is the windowed + stillness checks.
    private static final float JITTER_DEADZONE = 1f;
    // Window used by the freeze check: long enough that a slow steady drag
    // (down to ~30 units/sec) still accumulates above WINDOW_NET_THRESHOLD,
    // short enough that the post-flick "active hangover" is barely visible.
    // The median filter is what actually suppresses jitter, so this can be wider.
    private static final int ACTIVE_WINDOW_MS = 100;
    // Window used to compute fling velocity at UP: wider, so a sparse touch
    // event stream still leaves more than one sample inside the window.
    private static final int VELOCITY_WINDOW_MS = 120;
    // Net motion (signed sum of dx over window) at or above this counts as
    // intentional movement. Random ±1 jitter sums near 0 over ~5 samples.
    private static final float WINDOW_NET_THRESHOLD = 3f;
    private static final int SAMPLE_BUFFER_SIZE = 16;

    // Inter-event delta below this counts as "still". The user described this:
    // touchpads emit micro-deltas of ±0.1–1 units even with a stationary finger.
    private static final float STILL_DELTA_THRESHOLD = 1.5f;
    // After this many consecutive still inter-event deltas, freeze immediately —
    // overrides the windowed check, which lags after a fast flick stops.
    private static final int STILL_STREAK_TO_FREEZE = 2;

    // Vertical motion past this AND clearly dominating horizontal locks the
    // gesture into "non-scroll" (so the UP phase can detect swipe-down).
    // Higher than SCROLL_START_THRESHOLD so slight y-drift during a slow
    // horizontal drag doesn't lock the user out of scrolling.
    private static final float VERTICAL_LOCK_THRESHOLD = 30f;
    private static final float VERTICAL_LOCK_DOMINANCE = 1.5f;

    private static final float SWIPE_DOWN_THRESHOLD = 100f;
    private static final long LONG_PRESS_THRESHOLD_MS = 500;
    private static final long TAP_TIMEOUT_MS = 300;

    public interface GestureListener {
        void onTap();
        void onSwipeDown();
        void onTwoFingerTap();
        void onLongPress();
        void onHorizontalDragStart();
        void onHorizontalDrag(float dx);
        void onHorizontalDragEnd(float velocityX);
    }

    private final GestureListener listener;

    private float downX;
    private float downY;
    private long downTime;
    private int pointerCount;
    private boolean handled;
    private boolean inScrollMode;
    private boolean lockedNonScroll;
    private float lastAppliedX;
    private float lastEventX;
    private int smallDeltaStreak;

    // 3-element median filter on raw x. Single-event impulse noise (a stray
    // ±3 unit event in an otherwise still stream) is fully rejected by the
    // median; real motion passes through with ~1 event of lag.
    private final float[] medianBuf = new float[3];
    private int medianCount;

    // Ring buffer of recent samples (filtered x).
    private final long[] sampleTimes = new long[SAMPLE_BUFFER_SIZE];
    private final float[] sampleXs = new float[SAMPLE_BUFFER_SIZE];
    private int sampleCount;
    private int sampleHead;

    public GlassGestureHandler(GestureListener listener) {
        this.listener = listener;
    }

    public boolean onMotionEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                downTime = event.getEventTime();
                pointerCount = 1;
                handled = false;
                inScrollMode = false;
                lockedNonScroll = false;
                lastAppliedX = downX;
                lastEventX = downX;
                smallDeltaStreak = 0;
                medianCount = 0;
                resetSamples();
                recordSample(downTime, downX);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                pointerCount = Math.max(pointerCount, event.getPointerCount());
                lockedNonScroll = true;
                if (inScrollMode) {
                    inScrollMode = false;
                    listener.onHorizontalDragEnd(0f);
                }
                return true;

            case MotionEvent.ACTION_MOVE: {
                if (handled) return true;

                long now = event.getEventTime();
                float currentX = medianFilter(event.getX());

                // Stillness streak: how many consecutive inter-event deltas
                // have been below the still threshold. Lets us freeze in 2
                // events (~10–20ms) instead of waiting for the window to clear.
                float instantDelta = currentX - lastEventX;
                lastEventX = currentX;
                if (Math.abs(instantDelta) < STILL_DELTA_THRESHOLD) {
                    smallDeltaStreak++;
                } else {
                    smallDeltaStreak = 0;
                }

                recordSample(now, currentX);

                if (!inScrollMode && !lockedNonScroll
                        && (now - downTime) > LONG_PRESS_THRESHOLD_MS) {
                    float moveDist = distance(currentX, event.getY(), downX, downY);
                    if (moveDist < TAP_RADIUS) {
                        handled = true;
                        Log.d(TAG, "Gesture: long press");
                        listener.onLongPress();
                        return true;
                    }
                }

                if (!inScrollMode && !lockedNonScroll && pointerCount == 1) {
                    float adx = Math.abs(currentX - downX);
                    float ady = Math.abs(event.getY() - downY);
                    long elapsed = now - downTime;
                    boolean horizontalIntent = adx > SCROLL_START_THRESHOLD && adx > ady;
                    boolean pastTapWindow = adx > TAP_RADIUS
                            || elapsed > TAP_DECISION_TIMEOUT_MS;
                    if (horizontalIntent && pastTapWindow) {
                        inScrollMode = true;
                        lastAppliedX = downX;
                        Log.d(TAG, "Gesture: drag start");
                        listener.onHorizontalDragStart();
                    } else if (ady > VERTICAL_LOCK_THRESHOLD
                            && ady > adx * VERTICAL_LOCK_DOMINANCE) {
                        // Clearly vertical motion — let UP detect swipe-down,
                        // do not scroll. Requires both an absolute amount of
                        // vertical travel AND clear vertical dominance, so
                        // slight y-drift on a slow horizontal drag can't lock.
                        lockedNonScroll = true;
                    }
                }

                if (inScrollMode) {
                    // Use windowed motion alone to gate scroll application.
                    // Stillness streak is NOT used here: it falsely fires on a
                    // slow steady drag (small deltas with consistent direction
                    // look the same as jitter to a per-event check). The median
                    // filter handles jitter at the position level instead.
                    if (isActive(now)) {
                        float dx = currentX - lastAppliedX;
                        if (Math.abs(dx) >= JITTER_DEADZONE) {
                            listener.onHorizontalDrag(dx);
                            lastAppliedX = currentX;
                        }
                    } else {
                        // Frozen: track currentX so when motion resumes the next
                        // dx is a local delta, not a stale accumulated jump.
                        lastAppliedX = currentX;
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                if (handled) return true;

                if (inScrollMode) {
                    // Note: do NOT add the UP event to samples — lift naturally
                    // produces a near-zero sample that drags the windowed
                    // velocity down. Use the velocity from the last MOVE window.
                    boolean stillAtLift = smallDeltaStreak >= STILL_STREAK_TO_FREEZE;
                    float velocityX = stillAtLift
                            ? 0f
                            : computeWindowedVelocity(event.getEventTime());
                    Log.d(TAG, "Gesture: drag end, velocityX=" + velocityX
                            + (stillAtLift ? " (still)" : ""));
                    listener.onHorizontalDragEnd(velocityX);
                    return true;
                }

                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                long duration = event.getEventTime() - downTime;

                if (pointerCount >= 2 && Math.abs(dx) < SWIPE_DOWN_THRESHOLD
                        && Math.abs(dy) < SWIPE_DOWN_THRESHOLD) {
                    Log.d(TAG, "Gesture: two-finger tap");
                    listener.onTwoFingerTap();
                    return true;
                }

                if (Math.abs(dy) > SWIPE_DOWN_THRESHOLD
                        && Math.abs(dy) > Math.abs(dx) && dy > 0) {
                    Log.d(TAG, "Gesture: swipe down");
                    listener.onSwipeDown();
                    return true;
                }

                if (duration < TAP_TIMEOUT_MS && pointerCount == 1
                        && Math.abs(dx) < TAP_RADIUS
                        && Math.abs(dy) < TAP_RADIUS) {
                    Log.d(TAG, "Gesture: tap");
                    listener.onTap();
                    return true;
                }

                return false;
            }

            case MotionEvent.ACTION_CANCEL:
                if (inScrollMode) {
                    inScrollMode = false;
                    listener.onHorizontalDragEnd(0f);
                }
                return true;

            default:
                return false;
        }
    }

    // --- Sample buffer & windowed motion math ---

    private void resetSamples() {
        sampleCount = 0;
        sampleHead = 0;
    }

    private void recordSample(long t, float x) {
        if (sampleCount < SAMPLE_BUFFER_SIZE) {
            int idx = (sampleHead + sampleCount) % SAMPLE_BUFFER_SIZE;
            sampleTimes[idx] = t;
            sampleXs[idx] = x;
            sampleCount++;
        } else {
            sampleTimes[sampleHead] = t;
            sampleXs[sampleHead] = x;
            sampleHead = (sampleHead + 1) % SAMPLE_BUFFER_SIZE;
        }
    }

    private int newestIdx() {
        return (sampleHead + sampleCount - 1) % SAMPLE_BUFFER_SIZE;
    }

    /** Index of the oldest sample whose timestamp is within the given window. */
    private int oldestInWindow(long now, int windowMs) {
        long cutoff = now - windowMs;
        for (int i = 0; i < sampleCount; i++) {
            int idx = (sampleHead + i) % SAMPLE_BUFFER_SIZE;
            if (sampleTimes[idx] >= cutoff) return idx;
        }
        return newestIdx();
    }

    private boolean isActive(long now) {
        if (sampleCount < 2) return false;
        int n = newestIdx();
        int o = oldestInWindow(now, ACTIVE_WINDOW_MS);
        if (n == o) return false;
        return Math.abs(sampleXs[n] - sampleXs[o]) >= WINDOW_NET_THRESHOLD;
    }

    /** Velocity (units/sec) over the velocity window, or 0 if motion is too small. */
    private float computeWindowedVelocity(long now) {
        if (sampleCount < 2) return 0f;
        int n = newestIdx();
        int o = oldestInWindow(now, VELOCITY_WINDOW_MS);
        // Fallback: if the velocity window contains only the newest sample
        // (sparse touchpad delivery on a quick flick), use the two most recent
        // samples regardless. Otherwise we'd return 0 for a real flick and the
        // fling never starts.
        if (n == o && sampleCount >= 2) {
            o = (sampleHead + sampleCount - 2) % SAMPLE_BUFFER_SIZE;
        }
        if (n == o) return 0f;
        float dx = sampleXs[n] - sampleXs[o];
        if (Math.abs(dx) < WINDOW_NET_THRESHOLD) return 0f;
        long dt = sampleTimes[n] - sampleTimes[o];
        if (dt <= 0) return 0f;
        return dx * 1000f / dt;
    }

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /** 3-element median filter on x. Pass-through until the buffer fills. */
    private float medianFilter(float x) {
        if (medianCount < 3) {
            medianBuf[medianCount++] = x;
            return x;
        }
        medianBuf[0] = medianBuf[1];
        medianBuf[1] = medianBuf[2];
        medianBuf[2] = x;
        return median3(medianBuf[0], medianBuf[1], medianBuf[2]);
    }

    private static float median3(float a, float b, float c) {
        if (a > b) { float t = a; a = b; b = t; }
        if (b > c) { float t = b; b = c; c = t; }
        if (a > b) { float t = a; a = b; b = t; }
        return b;
    }
}
