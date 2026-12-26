package org.telegram.ytmusic

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageLocation
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.LayoutHelper

internal class YtMusicCardCell(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : LinearLayout(context), Theme.Colorable {

    private val coverView: BackupImageView
    private val titleView: TextView
    private val subtitleView: TextView

    private var isPlaying = false
    private var isArtist = false

    init {
        orientation = VERTICAL
        setPadding(dp(6f), dp(6f), dp(6f), dp(8f))
        background = Theme.createRadSelectorDrawable(
            getThemedColor(Theme.key_listSelector),
            dp(10f),
            dp(10f),
        )

        coverView = BackupImageView(context).apply {
            setRoundRadius(dp(10f))
        }
        addView(coverView, LayoutHelper.createLinear(132, 132, Gravity.CENTER_HORIZONTAL))

        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            typeface = AndroidUtilities.bold()
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2f, 8f, 2f, 0f))

        subtitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2f, 2f, 2f, 0f))

        updateColors()
    }

    fun bind(item: YtItem, playing: Boolean) {
        isPlaying = playing
        isArtist = item is YtItem.Artist

        coverView.setRoundRadius(if (isArtist) dp(66f) else dp(10f))
        val textGravity = if (isArtist) Gravity.CENTER_HORIZONTAL else Gravity.START
        titleView.gravity = textGravity
        subtitleView.gravity = textGravity

        titleView.text = item.title
        val sub = item.subtitle.orEmpty()
        subtitleView.text = sub
        subtitleView.visibility = if (sub.isNotBlank()) VISIBLE else GONE

        val placeholder = ColorDrawable(getThemedColor(Theme.key_windowBackgroundGray))
        val thumbUrl = item.thumbnailUrl ?: item.largeThumbnailUrl
        if (!thumbUrl.isNullOrBlank()) {
            coverView.setImage(ImageLocation.getForPath(thumbUrl), "240_240", placeholder, item)
        } else {
            coverView.setImageDrawable(placeholder)
        }
        updateColors()
    }

    override fun updateColors() {
        background = Theme.createRadSelectorDrawable(
            getThemedColor(Theme.key_listSelector),
            dp(10f),
            dp(10f),
        )
        titleView.setTextColor(
            getThemedColor(
                if (isPlaying) Theme.key_windowBackgroundWhiteBlueText else Theme.key_windowBackgroundWhiteBlackText,
            ),
        )
        subtitleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(dp(144f), MeasureSpec.EXACTLY),
            heightMeasureSpec,
        )
    }

    private fun getThemedColor(key: Int): Int = Theme.getColor(key, resourcesProvider)
}
