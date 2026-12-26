package org.telegram.ytmusic

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import kotlin.math.abs
import kotlin.math.min

/**
 * Lightweight pull-to-refresh container using Telegram's themed [RadialProgressView]
 * (androidx.swiperefreshlayout is not bundled in this project).
 */
internal class YtPullToRefreshLayout(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : FrameLayout(context), Theme.Colorable {

    private var targetView: View? = null
    private val indicatorContainer: FrameLayout
    private val progressView: RadialProgressView
    private val bgDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val maxPullPx = dp(116f).toFloat()
    private val triggerPullPx = dp(72f).toFloat()
    private val restOffsetPx = dp(14f).toFloat()
    private val hiddenOffsetPx = -dp(52f).toFloat()

    private var initialDownX = 0f
    private var initialDownY = 0f
    private var hasDown = false
    private var isDragging = false
    private var currentPullPx = 0f

    var isRefreshing: Boolean = false
        private set

    var onRefreshListener: (() -> Unit)? = null

    init {
        progressView = RadialProgressView(context).apply {
            setSize(dp(22f))
        }
        indicatorContainer = FrameLayout(context).apply {
            background = bgDrawable
            elevation = dp(4f).toFloat()
            translationY = hiddenOffsetPx
            visibility = View.GONE
            addView(progressView, LayoutHelper.createFrame(28, 28, Gravity.CENTER))
        }
        updateColors()
    }

    fun setContentView(view: View) {
        targetView = view
        addView(view, 0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        if (indicatorContainer.parent == null) {
            addView(
                indicatorContainer,
                LayoutHelper.createFrame(40, 40f, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0f, 0f, 0f, 0f),
            )
        }
    }

    fun setRefreshing(refreshing: Boolean) {
        if (isRefreshing == refreshing) return
        isRefreshing = refreshing
        if (refreshing) {
            indicatorContainer.animate().cancel()
            indicatorContainer.visibility = View.VISIBLE
            indicatorContainer.animate()
                .translationY(restOffsetPx)
                .alpha(1f)
                .setDuration(180L)
                .start()
        } else {
            isDragging = false
            currentPullPx = 0f
            indicatorContainer.animate().cancel()
            indicatorContainer.animate()
                .translationY(hiddenOffsetPx)
                .alpha(0f)
                .setDuration(180L)
                .withEndAction {
                    if (!isRefreshing && !isDragging) {
                        indicatorContainer.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    override fun updateColors() {
        bgDrawable.setColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider))
        progressView.setProgressColor(Theme.getColor(Theme.key_progressCircle, resourcesProvider))
    }

    private fun canTargetScrollUp(): Boolean {
        val target = targetView ?: return false
        return target.canScrollVertically(-1)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            hasDown = false
            isDragging = false
            return false
        }
        if (action == MotionEvent.ACTION_DOWN) {
            hasDown = false
            isDragging = false
            currentPullPx = 0f
        }
        if (!isEnabled || isRefreshing || canTargetScrollUp()) {
            hasDown = false
            isDragging = false
            return false
        }
        if (action == MotionEvent.ACTION_DOWN || !hasDown) {
            initialDownX = ev.x
            initialDownY = ev.y
            hasDown = true
            return false
        }
        if (action == MotionEvent.ACTION_MOVE) {
            val dx = ev.x - initialDownX
            val dy = ev.y - initialDownY
            if (dy > touchSlop && dy > abs(dx) * 1.25f) {
                isDragging = true
                indicatorContainer.animate().cancel()
                indicatorContainer.visibility = View.VISIBLE
                indicatorContainer.alpha = 1f
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled || isRefreshing) {
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                val dy = (ev.y - initialDownY - touchSlop).coerceAtLeast(0f)
                currentPullPx = min(maxPullPx, dy * 0.5f)
                val targetY = hiddenOffsetPx + currentPullPx
                indicatorContainer.visibility = View.VISIBLE
                indicatorContainer.translationY = targetY
                indicatorContainer.alpha = (currentPullPx / triggerPullPx).coerceIn(0.25f, 1f)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val shouldRefresh = ev.actionMasked == MotionEvent.ACTION_UP && currentPullPx >= triggerPullPx
                hasDown = false
                isDragging = false
                currentPullPx = 0f
                if (shouldRefresh && onRefreshListener != null) {
                    setRefreshing(true)
                    onRefreshListener?.invoke()
                } else {
                    indicatorContainer.animate()
                        .translationY(hiddenOffsetPx)
                        .alpha(0f)
                        .setDuration(180L)
                        .withEndAction {
                            if (!isRefreshing) {
                                indicatorContainer.visibility = View.GONE
                            }
                        }
                        .start()
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
