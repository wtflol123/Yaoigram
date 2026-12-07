package org.telegram.ytmusic

import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView

internal class YtMusicShelfCell(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : LinearLayout(context), Theme.Colorable {

    private val straplineView: TextView
    private val titleView: TextView
    private val horizontalList: RecyclerListView
    private val adapter: CardsAdapter

    private var currentShelf: YtShelf? = null
    private var currentPlayingVideoId: String? = null

    var onItemClick: ((shelf: YtShelf, item: YtItem, index: Int) -> Unit)? = null
    var onItemLongClick: ((shelf: YtShelf, item: YtItem, index: Int, anchor: YtMusicCardCell) -> Unit)? = null

    init {
        orientation = VERTICAL
        setPadding(0, dp(10f), 0, dp(6f))

        straplineView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16f), 0, dp(16f), 0)
            visibility = GONE
        }
        addView(straplineView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f)
            typeface = AndroidUtilities.bold()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16f), dp(2f), dp(16f), dp(6f))
        }
        addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        adapter = CardsAdapter(context)
        horizontalList = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = this@YtMusicShelfCell.adapter
            clipToPadding = false
            setPadding(dp(10f), 0, dp(10f), 0)
            isNestedScrollingEnabled = false
            setOnItemClickListener { _, position ->
                val shelf = currentShelf ?: return@setOnItemClickListener
                val item = shelf.items.getOrNull(position) ?: return@setOnItemClickListener
                onItemClick?.invoke(shelf, item, position)
            }
            setOnItemLongClickListener { view, position ->
                val shelf = currentShelf ?: return@setOnItemLongClickListener false
                val item = shelf.items.getOrNull(position) ?: return@setOnItemLongClickListener false
                val card = view as? YtMusicCardCell ?: return@setOnItemLongClickListener false
                onItemLongClick?.invoke(shelf, item, position, card)
                true
            }
        }
        addView(horizontalList, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        updateColors()
    }

    fun bind(shelf: YtShelf, playingVideoId: String?) {
        val shelfChanged = currentShelf !== shelf
        currentShelf = shelf
        currentPlayingVideoId = playingVideoId

        val strap = shelf.subtitle?.takeIf { it.isNotBlank() }
        if (strap != null) {
            straplineView.text = strap
            straplineView.visibility = VISIBLE
        } else {
            straplineView.visibility = GONE
        }
        titleView.text = shelf.title
        if (shelfChanged) {
            horizontalList.scrollToPosition(0)
        }
        adapter.notifyDataSetChanged()
        applyColors(notifyAdapter = false)
    }

    override fun updateColors() {
        applyColors(notifyAdapter = true)
    }

    private fun applyColors(notifyAdapter: Boolean) {
        straplineView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText))
        if (notifyAdapter) {
            adapter.notifyDataSetChanged()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
            heightMeasureSpec,
        )
    }

    private fun getThemedColor(key: Int): Int = Theme.getColor(key, resourcesProvider)

    private inner class CardsAdapter(private val context: Context) : RecyclerListView.SelectionAdapter() {

        override fun getItemCount(): Int = currentShelf?.items?.size ?: 0

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = true

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val cell = YtMusicCardCell(context, resourcesProvider).apply {
                layoutParams = RecyclerView.LayoutParams(dp(144f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            return RecyclerListView.Holder(cell)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val cell = holder.itemView as YtMusicCardCell
            val item = currentShelf?.items?.getOrNull(position) ?: return
            val isPlaying = item is YtItem.Song && currentPlayingVideoId == item.videoId
            cell.bind(item, isPlaying)
        }
    }
}
