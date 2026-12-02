package org.telegram.ui.Components;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;

public class AudioPlayerLyricsPager extends FrameLayout {

    public interface Delegate {
        void onBeginMoveToLyrics();
        void onPageOffsetChanged(float offset);
        void onPageSettled(int page);
        void onBackdropTap();
    }

    private final View page0;
    private final AudioPlayerLyricsView page1;
    private final IndicatorView indicatorView;
    private final Theme.ResourcesProvider resourcesProvider;
    private final Delegate delegate;
    private final int touchSlop;

    private boolean swipeEnabled;
    private int currentPage;
    private float pageOffset;
    private boolean dragging;
    private boolean maybeDragging;
    private boolean pendingBackdropTap;
    private boolean notifiedMoveToLyrics;
    private float downX;
    private float downY;
    private float dragStartOffset;
    private VelocityTracker velocityTracker;
    private ValueAnimator settleAnimator;

    public AudioPlayerLyricsPager(Context context, View page0, AudioPlayerLyricsView page1, Theme.ResourcesProvider resourcesProvider, Delegate delegate) {
        super(context);
        this.page0 = page0;
        this.page1 = page1;
        this.resourcesProvider = resourcesProvider;
        this.delegate = delegate;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        addView(page0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        addView(page1, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        indicatorView = new IndicatorView(context);
        addView(indicatorView, LayoutHelper.createFrame(56, 18, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, 4));
    }

    public boolean isSwipeEnabled() {
        return swipeEnabled;
    }

    public int getCurrentPage() {
        return currentPage;
    }

    public float getPageOffset() {
        return pageOffset;
    }

    public void setSwipeEnabled(boolean enabled) {
        swipeEnabled = enabled;
        indicatorView.setVisibility(enabled ? View.VISIBLE : View.GONE);
        if (!enabled) {
            cancelAnimator();
            dragging = false;
            maybeDragging = false;
            pendingBackdropTap = false;
            notifiedMoveToLyrics = false;
            releaseVelocityTracker();
            currentPage = 0;
            pageOffset = 0f;
            page1.setVisibility(View.GONE);
            applyTranslations();
            indicatorView.invalidate();
        }
    }

    public void setPageImmediate(int page) {
        cancelAnimator();
        dragging = false;
        maybeDragging = false;
        pendingBackdropTap = false;
        notifiedMoveToLyrics = page == 1;
        currentPage = page == 1 ? 1 : 0;
        pageOffset = currentPage;
        applyTranslations();
        indicatorView.invalidate();
    }

    public void animateToPage(int targetPage) {
        if (!swipeEnabled && targetPage != 0) {
            return;
        }
        cancelAnimator();
        final int target = targetPage == 1 ? 1 : 0;
        if (target == 1 && !notifiedMoveToLyrics) {
            notifiedMoveToLyrics = true;
            delegate.onBeginMoveToLyrics();
        }
        if (pageOffset == target) {
            currentPage = target;
            notifiedMoveToLyrics = false;
            delegate.onPageSettled(target);
            return;
        }
        settleAnimator = ValueAnimator.ofFloat(pageOffset, target);
        settleAnimator.setDuration(220);
        settleAnimator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        settleAnimator.addUpdateListener(anim -> {
            pageOffset = (float) anim.getAnimatedValue();
            applyTranslations();
            delegate.onPageOffsetChanged(pageOffset);
        });
        settleAnimator.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;

            @Override
            public void onAnimationCancel(Animator animation) {
                canceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                settleAnimator = null;
                if (!canceled) {
                    currentPage = target;
                    pageOffset = target;
                    notifiedMoveToLyrics = false;
                    applyTranslations();
                    delegate.onPageSettled(target);
                }
            }
        });
        settleAnimator.start();
    }

    public void updateColors(int sheetBackground) {
        page1.updateColors(sheetBackground);
        indicatorView.invalidate();
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        applyTranslations();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!swipeEnabled) {
            return false;
        }
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            maybeDragging = false;
            dragging = false;
            if (isTouchOnIndicator(ev)) {
                return false;
            }
            downX = ev.getX();
            downY = ev.getY();
            maybeDragging = true;
            initVelocityTracker(ev);
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (dragging) {
                return true;
            }
            if (!maybeDragging) {
                return false;
            }
            if (velocityTracker != null) {
                velocityTracker.addMovement(ev);
            }
            float dx = ev.getX() - downX;
            float dy = ev.getY() - downY;
            if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx)) {
                maybeDragging = false;
                releaseVelocityTracker();
                return false;
            }
            if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                if ((pageOffset <= 0f && dx > 0f) || (pageOffset >= 1f && dx < 0f)) {
                    maybeDragging = false;
                    releaseVelocityTracker();
                    return false;
                }
                startHorizontalDrag(ev);
                return true;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            maybeDragging = false;
            releaseVelocityTracker();
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!swipeEnabled) {
            return false;
        }
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = ev.getX();
            downY = ev.getY();
            maybeDragging = true;
            dragging = false;
            pendingBackdropTap = page0.getVisibility() != View.VISIBLE && currentPage == 0;
            initVelocityTracker(ev);
            return true;
        }
        if (velocityTracker != null) {
            velocityTracker.addMovement(ev);
        }
        if (action == MotionEvent.ACTION_MOVE) {
            float dx = ev.getX() - downX;
            float dy = ev.getY() - downY;
            if (!dragging) {
                if (!maybeDragging) {
                    return false;
                }
                if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx)) {
                    maybeDragging = false;
                    pendingBackdropTap = false;
                    releaseVelocityTracker();
                    return false;
                }
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                    if ((pageOffset <= 0f && dx > 0f) || (pageOffset >= 1f && dx < 0f)) {
                        return false;
                    }
                    startHorizontalDrag(ev);
                }
            }
            if (dragging) {
                int w = Math.max(1, getWidth());
                float newOffset = Math.max(0f, Math.min(1f, dragStartOffset - (ev.getX() - downX) / w));
                if (newOffset > 0f && !notifiedMoveToLyrics) {
                    notifiedMoveToLyrics = true;
                    delegate.onBeginMoveToLyrics();
                }
                pageOffset = newOffset;
                applyTranslations();
                delegate.onPageOffsetChanged(pageOffset);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                float vx = 0f;
                if (action == MotionEvent.ACTION_UP && velocityTracker != null) {
                    velocityTracker.computeCurrentVelocity(1000);
                    vx = velocityTracker.getXVelocity();
                }
                int target;
                if (vx < -AndroidUtilities.dp(350)) {
                    target = 1;
                } else if (vx > AndroidUtilities.dp(350)) {
                    target = 0;
                } else {
                    target = pageOffset >= 0.5f ? 1 : 0;
                }
                dragging = false;
                maybeDragging = false;
                releaseVelocityTracker();
                animateToPage(target);
                return true;
            }
            if (pendingBackdropTap && action == MotionEvent.ACTION_UP) {
                float dist = (float) Math.hypot(ev.getX() - downX, ev.getY() - downY);
                pendingBackdropTap = false;
                maybeDragging = false;
                releaseVelocityTracker();
                if (dist <= touchSlop * 1.5f) {
                    delegate.onBackdropTap();
                }
                return true;
            }
            pendingBackdropTap = false;
            maybeDragging = false;
            releaseVelocityTracker();
        }
        return dragging;
    }

    private void startHorizontalDrag(MotionEvent ev) {
        cancelAnimator();
        dragging = true;
        maybeDragging = false;
        pendingBackdropTap = false;
        dragStartOffset = pageOffset;
        downX = ev.getX();
        downY = ev.getY();
        if (getParent() != null) {
            getParent().requestDisallowInterceptTouchEvent(true);
        }
    }

    private void applyTranslations() {
        int w = getWidth();
        if (w <= 0) {
            return;
        }
        page0.setTranslationX(-pageOffset * w);
        page1.setTranslationX((1f - pageOffset) * w);
        indicatorView.invalidate();
    }

    private boolean isTouchOnIndicator(MotionEvent ev) {
        if (indicatorView.getVisibility() != View.VISIBLE) {
            return false;
        }
        float x = ev.getX();
        float y = ev.getY();
        return x >= indicatorView.getLeft() && x <= indicatorView.getRight()
                && y >= indicatorView.getTop() && y <= indicatorView.getBottom();
    }

    private void cancelAnimator() {
        if (settleAnimator != null) {
            settleAnimator.cancel();
            settleAnimator = null;
        }
    }

    private void initVelocityTracker(MotionEvent ev) {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain();
        } else {
            velocityTracker.clear();
        }
        velocityTracker.addMovement(ev);
    }

    private void releaseVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private class IndicatorView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float tapDownX;
        private float tapDownY;

        IndicatorView(Context context) {
            super(context);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!swipeEnabled || getVisibility() != View.VISIBLE) {
                return false;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                tapDownX = event.getX();
                tapDownY = event.getY();
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (Math.hypot(event.getX() - tapDownX, event.getY() - tapDownY) <= touchSlop) {
                    int target = event.getX() < getWidth() / 2f ? 0 : 1;
                    animateToPage(target);
                }
                return true;
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float t0 = 1f - pageOffset;
            float t1 = pageOffset;
            float w0 = AndroidUtilities.lerp(AndroidUtilities.dp(12), AndroidUtilities.dp(18), t0);
            float w1 = AndroidUtilities.lerp(AndroidUtilities.dp(12), AndroidUtilities.dp(18), t1);
            float gap = AndroidUtilities.dp(6);
            float h = AndroidUtilities.dp(3);
            float r = AndroidUtilities.dp(1.5f);
            float totalW = w0 + gap + w1;
            float x = (getWidth() - totalW) / 2f;
            float y = (getHeight() - h) / 2f;

            int activeColor = Theme.getColor(Theme.key_player_actionBarTitle, resourcesProvider);
            int inactiveColor = Theme.multAlpha(Theme.getColor(Theme.key_player_time, resourcesProvider), 0.35f);

            paint.setColor(ColorUtils.blendARGB(inactiveColor, activeColor, t0));
            rect.set(x, y, x + w0, y + h);
            canvas.drawRoundRect(rect, r, r, paint);

            paint.setColor(ColorUtils.blendARGB(inactiveColor, activeColor, t1));
            rect.set(x + w0 + gap, y, x + totalW, y + h);
            canvas.drawRoundRect(rect, r, r, paint);
        }
    }
}
