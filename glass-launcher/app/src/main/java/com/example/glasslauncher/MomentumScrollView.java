package com.example.glasslauncher;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.OverScroller;

/**
 * HorizontalScrollView that drives its own OverScroller for fling and smooth-scroll
 * animations. This avoids the parent class's hidden mScroller, so stopFling() can
 * cleanly abort any animation, and a settle callback can fire when motion ends —
 * which the launcher uses to snap-center the closest card.
 */
public class MomentumScrollView extends HorizontalScrollView {

    public interface OnScrollListener {
        void onScrollChanged(int x);
    }

    // Higher than the default (~0.015) so flings shed velocity faster.
    private static final float FLING_FRICTION = 0.05f;

    private OnScrollListener scrollListener;
    private final OverScroller scroller;

    public MomentumScrollView(Context context) {
        this(context, null);
    }

    public MomentumScrollView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public MomentumScrollView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        scroller = new OverScroller(context);
        scroller.setFriction(FLING_FRICTION);
    }

    public void setOnScrollListener(OnScrollListener listener) {
        this.scrollListener = listener;
    }

    public void startFling(int velocityX) {
        scroller.forceFinished(true);
        removeCallbacks(tick);
        scroller.fling(getScrollX(), 0, velocityX, 0, 0, getScrollRange(), 0, 0);
        postOnAnimation(tick);
    }

    public void smoothScrollToX(int targetX, int duration) {
        scroller.forceFinished(true);
        removeCallbacks(tick);
        int dx = targetX - getScrollX();
        if (dx == 0) return;
        scroller.startScroll(getScrollX(), 0, dx, 0, duration);
        postOnAnimation(tick);
    }

    public void stopFling() {
        scroller.forceFinished(true);
        removeCallbacks(tick);
    }

    public boolean isAnimating() {
        return !scroller.isFinished();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (scroller.computeScrollOffset()) {
                int x = scroller.getCurrX();
                int dx = x - getScrollX();
                if (dx != 0) {
                    scrollBy(dx, 0);
                }
                postOnAnimation(this);
            }
        }
    };

    private int getScrollRange() {
        if (getChildCount() == 0) return 0;
        View child = getChildAt(0);
        return Math.max(0, child.getWidth()
                - (getWidth() - getPaddingLeft() - getPaddingRight()));
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        if (scrollListener != null) scrollListener.onScrollChanged(l);
    }
}
