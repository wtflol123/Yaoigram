package org.telegram.ytmusic

import android.content.Context
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeBind
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.LayoutHelper

internal class YtMusicTrackCell(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : FrameLayout(context), Theme.Colorable {

    private val coverView: BackupImageView
    private val titleView: TextView
    private val subtitleView: TextView
    private val durationView: TextView
    val optionsButton: ImageView

    private var needDivider = false
    private var isPlaying = false

    init {
        setWillNotDraw(false)

        coverView = BackupImageView(context).apply {
            setRoundRadius(dp(8f))
        }
        addView(
            coverView,
            LayoutHelper.createFrame(
                48,
                48f,
                (if (LocaleController.isRTL) Gravity.RIGHT else Gravity.LEFT) or Gravity.CENTER_VERTICAL,
                14f,
                0f,
                14f,
                0f,
            ),
        )

        val textLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            typeface = AndroidUtilities.bold()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        subtitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 2f, 0f, 0f))

        addView(
            textLayout,
            LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT,
                LayoutHelper.WRAP_CONTENT.toFloat(),
                Gravity.CENTER_VERTICAL,
                if (LocaleController.isRTL) 84f else 74f,
                0f,
                if (LocaleController.isRTL) 74f else 84f,
                0f,
            ),
        )

        durationView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            maxLines = 1
        }
        addView(
            durationView,
            LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT,
                LayoutHelper.WRAP_CONTENT.toFloat(),
                (if (LocaleController.isRTL) Gravity.LEFT else Gravity.RIGHT) or Gravity.CENTER_VERTICAL,
                48f,
                0f,
                48f,
                0f,
            ),
        )

        optionsButton = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_ab_other)
            ThemeBind.colorFilter(this, Theme.key_windowBackgroundWhiteGrayIcon, resourcesProvider, PorterDuff.Mode.SRC_IN)
            ThemeBind.selectorBackground(
                this,
                Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP),
                null,
                ThemeBind.of(Theme.key_listSelector),
                resourcesProvider,
            )
        }
        addView(
            optionsButton,
            LayoutHelper.createFrame(
                40,
                40f,
                (if (LocaleController.isRTL) Gravity.LEFT else Gravity.RIGHT) or Gravity.CENTER_VERTICAL,
                4f,
                0f,
                4f,
                0f,
            ),
        )

        updateColors()
    }

    fun bind(track: YtTrack, playing: Boolean, divider: Boolean) {
        isPlaying = playing
        needDivider = divider

        titleView.text = track.title
        val sub = buildString {
            append(track.artist)
            if (!track.album.isNullOrBlank()) {
                append(" • ")
                append(track.album)
            }
        }
        subtitleView.text = sub
        durationView.text = if (track.durationSec > 0) AndroidUtilities.formatShortDuration(track.durationSec) else ""

        val placeholder = ColorDrawable(getThemedColor(Theme.key_windowBackgroundGray))
        val thumbUrl = track.thumbnailUrl ?: track.largeThumbnailUrl
        if (!thumbUrl.isNullOrBlank()) {
            coverView.setImage(ImageLocation.getForPath(thumbUrl), "120_120", placeholder, track)
        } else {
            coverView.setImageDrawable(placeholder)
        }
        updateColors()
        invalidate()
    }

    override fun updateColors() {
        titleView.setTextColor(
            getThemedColor(
                if (isPlaying) Theme.key_windowBackgroundWhiteBlueText else Theme.key_windowBackgroundWhiteBlackText,
            ),
        )
        val gray = getThemedColor(Theme.key_windowBackgroundWhiteGrayText2)
        subtitleView.setTextColor(gray)
        durationView.setTextColor(gray)
        optionsButton.colorFilter = PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.SRC_IN)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(64f), MeasureSpec.EXACTLY),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (needDivider) {
            val paint = Theme.getThemePaint(Theme.key_paint_divider, resourcesProvider) ?: return
            if (LocaleController.isRTL) {
                canvas.drawRect(0f, (height - 1).toFloat(), (width - dp(74f)).toFloat(), height.toFloat(), paint)
            } else {
                canvas.drawRect(dp(74f).toFloat(), (height - 1).toFloat(), width.toFloat(), height.toFloat(), paint)
            }
        }
    }

    private fun getThemedColor(key: Int): Int = Theme.getColor(key, resourcesProvider)
}
