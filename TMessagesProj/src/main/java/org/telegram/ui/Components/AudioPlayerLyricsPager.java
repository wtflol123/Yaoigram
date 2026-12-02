package org.telegram.ui.Components;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;

public class AudioPlayerLyricsPager extends FrameLayout {

    public interface Delegate {
        void onBeginMoveToLyrics();
        void onPageOffsetChanged(float offset);
        void onPageSettled(int page);
        void onBackdropTap();
    }

    private static final int TAB_TOP_MARGIN_DP = 8;
    private static final int TAB_HEIGHT_DP = 34;
    private static final int TAB_TOP_INSET_DP = 50;

    private final View page0;
    private final AudioPlayerLyricsView page1;
    private final SegmentedControlView segmentedControl;
    private final Theme.ResourcesProvider resourcesProvider;
    private final Delegate delegate;
    private final int touchSlop;

    private int sheetBackground;
    private boolean swipeEnabled;
    private boolean compactSingleTrack;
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
        this.sheetBackground = Theme.getColor(Theme.key_dialogBackground, resourcesProvider);

        addView(page0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        addView(page1, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        segmentedControl = new SegmentedControlView(context);
        addView(segmentedControl, LayoutHelper.createFrame(200, TAB_HEIGHT_DP, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, TAB_TOP_MARGIN_DP, 0, 0));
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

    public int getTopOverlayInset() {
        return swipeEnabled ? AndroidUtilities.dp(TAB_TOP_INSET_DP) : 0;
    }

    public void setLeftLabel(String label) {
        segmentedControl.setLeftLabel(label);
    }

    public void setCompactSingleTrack(boolean compact) {
        if (compactSingleTrack != compact) {
            compactSingleTrack = compact;
            updateSegmentedControlVisibility();
        }
    }

    public void setSwipeEnabled(boolean enabled) {
        swipeEnabled = enabled;
        page1.setTopPadding(getTopOverlayInset());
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
            segmentedControl.updateProgress();
        }
        updateSegmentedControlVisibility();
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
        segmentedControl.updateProgress();
        updateSegmentedControlVisibility();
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
        this.sheetBackground = sheetBackground;
        page1.updateColors(sheetBackground);
        segmentedControl.updateProgress();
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
            if (isTouchOnSegmentedControl(ev)) {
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
            updateSegmentedControlVisibility();
            return;
        }
        page0.setTranslationX(-pageOffset * w);
        page1.setTranslationX((1f - pageOffset) * w);
        segmentedControl.updateProgress();
        updateSegmentedControlVisibility();
    }

    private void updateSegmentedControlVisibility() {
        if (!swipeEnabled) {
            segmentedControl.setVisibility(View.GONE);
            return;
        }
        if (compactSingleTrack) {
            if (pageOffset <= 0f) {
                segmentedControl.setVisibility(View.GONE);
                segmentedControl.setAlpha(0f);
            } else {
                segmentedControl.setVisibility(View.VISIBLE);
                segmentedControl.setAlpha(pageOffset);
            }
        } else {
            segmentedControl.setVisibility(View.VISIBLE);
            segmentedControl.setAlpha(1f);
        }
    }

    private boolean isTouchOnSegmentedControl(MotionEvent ev) {
        if (segmentedControl.getVisibility() != View.VISIBLE) {
            return false;
        }
        float x = ev.getX();
        float y = ev.getY();
        return x >= segmentedControl.getLeft() && x <= segmentedControl.getRight()
                && y >= segmentedControl.getTop() && y <= segmentedControl.getBottom();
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

    private class SegmentedControlView extends FrameLayout {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final TextView leftLabel;
        private final TextView rightLabel;
        private float tapDownX;
        private float tapDownY;

        SegmentedControlView(Context context) {
            super(context);
            setWillNotDraw(false);
            leftLabel = createTabLabel(context, LocaleController.getString(R.string.PlayerPlaylist));
            rightLabel = createTabLabel(context, LocaleController.getString(R.string.PlayerLyrics));
            addView(leftLabel);
            addView(rightLabel);
            updateProgress();
        }

        private TextView createTabLabel(Context context, String text) {
            TextView tv = new TextView(context);
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setPadding(AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8), 0);
            tv.setText(text);
            return tv;
        }

        void setLeftLabel(String label) {
            if (!TextUtils.equals(leftLabel.getText(), label)) {
                leftLabel.setText(label);
                requestLayout();
                invalidate();
            }
        }

        void updateProgress() {
            int activeColor = Theme.getColor(Theme.key_player_actionBarTitle, resourcesProvider);
            int inactiveColor = Theme.getColor(Theme.key_player_time, resourcesProvider);
            float t0 = 1f - pageOffset;
            float t1 = pageOffset;
            leftLabel.setTextColor(ColorUtils.blendARGB(inactiveColor, activeColor, t0));
            rightLabel.setTextColor(ColorUtils.blendARGB(inactiveColor, activeColor, t1));
            float s0 = AndroidUtilities.lerp(1.0f, 1.08f, t0);
            float s1 = AndroidUtilities.lerp(1.0f, 1.08f, t1);
            leftLabel.setScaleX(s0);
            leftLabel.setScaleY(s0);
            rightLabel.setScaleX(s1);
            rightLabel.setScaleY(s1);
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            int h = MeasureSpec.getSize(heightMeasureSpec);
            int halfSpec = MeasureSpec.makeMeasureSpec(w / 2, MeasureSpec.EXACTLY);
            int hSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
            leftLabel.measure(halfSpec, hSpec);
            rightLabel.measure(halfSpec, hSpec);
            setMeasuredDimension(w, h);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int w = right - left;
            int h = bottom - top;
            int half = w / 2;
            leftLabel.layout(0, 0, half, h);
            rightLabel.layout(half, 0, w, h);
            leftLabel.setPivotX(half / 2f);
            leftLabel.setPivotY(h / 2f);
            rightLabel.setPivotX((w - half) / 2f);
            rightLabel.setPivotY(h / 2f);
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
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float outerRadius = h / 2f;
            int titleColor = Theme.getColor(Theme.key_player_actionBarTitle, resourcesProvider);

            paint.setColor(Theme.multAlpha(sheetBackground, 0.92f));
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, outerRadius, outerRadius, paint);

            paint.setColor(Theme.multAlpha(titleColor, 0.08f));
            canvas.drawRoundRect(rect, outerRadius, outerRadius, paint);

            float inset = AndroidUtilities.dp(3);
            float pillW = (w - inset * 2f) / 2f;
            float pillX = inset + pageOffset * pillW;
            float innerRadius = (h - inset * 2f) / 2f;
            paint.setColor(Theme.multAlpha(titleColor, 0.15f));
            rect.set(pillX, inset, pillX + pillW, h - inset);
            canvas.drawRoundRect(rect, innerRadius, innerRadius, paint);
        }
    }
}
