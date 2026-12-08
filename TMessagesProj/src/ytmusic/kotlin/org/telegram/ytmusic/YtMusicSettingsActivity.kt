package org.telegram.ytmusic

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.HeaderCell
import org.telegram.ui.Cells.TextCell
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Cells.TextSettingsCell
import org.telegram.ui.Components.BulletinFactory
import tw.nekomimi.nekogram.settings.BaseNekoSettingsActivity

internal class YtMusicSettingsActivity : BaseNekoSettingsActivity() {

    private var playbackHeaderRow = -1
    private var audioQualityRow = -1
    private var autoplayRow = -1
    private var playbackEndRow = -1

    private var dataHeaderRow = -1
    private var clearHistoryRow = -1
    private var clearCacheRow = -1

    override fun useSimpleActionBar(): Boolean = true

    override fun getActionBarTitle(): String = LocaleController.getString(R.string.YtMusic)

    override fun updateRows() {
        super.updateRows()
        playbackHeaderRow = addRow()
        audioQualityRow = addRow()
        autoplayRow = addRow()
        playbackEndRow = addRow()

        dataHeaderRow = addRow()
        clearHistoryRow = addRow()
        clearCacheRow = addRow()
    }

    override fun createAdapter(context: Context): BaseListAdapter = ListAdapter(context)

    override fun onItemClick(view: View, position: Int, x: Float, y: Float) {
        when (position) {
            audioQualityRow -> showQualityDialog()
            autoplayRow -> {
                val next = !YtMusicSettings.isAutoplayEnabled()
                YtMusicSettings.setAutoplayEnabled(next)
                (view as? TextCheckCell)?.setChecked(next)
            }
            clearHistoryRow -> {
                YtMusicSearchHistory.clearHistory(currentAccount)
                BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.ClearHistory))
                    .show()
            }
            clearCacheRow -> {
                InnerTubeClient.clearCaches()
                BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.saved_messages, "Cache cleared")
                    .show()
            }
        }
    }

    private fun showQualityDialog() {
        val activity = parentActivity ?: return
        val qualities = YtAudioQuality.entries
        val labels = qualities.map { it.label }.toTypedArray()
        val builder = AlertDialog.Builder(activity, resourcesProvider)
        builder.setTitle("Audio quality")
        builder.setItems(labels) { _, which ->
            val selected = qualities.getOrNull(which) ?: return@setItems
            YtMusicSettings.setAudioQuality(selected)
            listAdapter?.notifyItemChanged(audioQualityRow)
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null)
        showDialog(builder.create())
    }

    private inner class ListAdapter(context: Context) : BaseListAdapter(context) {

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, partial: Boolean) {
            when (holder.itemViewType) {
                TYPE_SHADOW -> {
                    holder.itemView.background = Theme.getThemedDrawable(
                        mContext,
                        R.drawable.greydivider,
                        Theme.key_windowBackgroundGrayShadow,
                    )
                }
                TYPE_HEADER -> {
                    val header = holder.itemView as HeaderCell
                    if (position == playbackHeaderRow) {
                        header.setText("Playback")
                    } else if (position == dataHeaderRow) {
                        header.setText("Search & Cache")
                    }
                }
                TYPE_SETTINGS -> {
                    val cell = holder.itemView as TextSettingsCell
                    if (position == audioQualityRow) {
                        cell.setTextAndValue("Audio quality", YtMusicSettings.getAudioQuality().label, true)
                    }
                }
                TYPE_CHECK -> {
                    val cell = holder.itemView as TextCheckCell
                    if (position == autoplayRow) {
                        cell.setTextAndCheck("Autoplay", YtMusicSettings.isAutoplayEnabled(), false)
                    }
                }
                TYPE_TEXT -> {
                    val cell = holder.itemView as TextCell
                    if (position == clearHistoryRow) {
                        cell.setTextAndIcon(LocaleController.getString(R.string.ClearHistory), R.drawable.msg_delete, true)
                    } else if (position == clearCacheRow) {
                        cell.setTextAndIcon("Clear stream & feed cache", R.drawable.msg_clear, false)
                    }
                }
            }
        }

        override fun getItemViewType(position: Int): Int = when (position) {
            playbackHeaderRow, dataHeaderRow -> TYPE_HEADER
            audioQualityRow -> TYPE_SETTINGS
            autoplayRow -> TYPE_CHECK
            clearHistoryRow, clearCacheRow -> TYPE_TEXT
            playbackEndRow -> TYPE_SHADOW
            else -> TYPE_SHADOW
        }
    }
}
