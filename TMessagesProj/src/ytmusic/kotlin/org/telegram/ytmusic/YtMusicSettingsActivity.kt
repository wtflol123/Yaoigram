package org.telegram.ytmusic

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCell
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Cells.TextSettingsCell
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import tw.nekomimi.nekogram.settings.BaseNekoSettingsActivity
import tw.nekomimi.nekogram.ui.cells.HeaderCell

internal class YtMusicSettingsActivity : BaseNekoSettingsActivity() {

    companion object {
        private const val TYPE_ACCOUNT_CARD = 100
    }

    private var scope: CoroutineScope? = null
    private var brandAccountsJob: Job? = null
    private var credentials: YtMusicCredentials? = null
    private val brandAccounts = ArrayList<YtBrandAccount>()

    private var accountHeaderRow = -1
    private var accountProfileRow = -1
    private var signInRow = -1
    private var brandAccountRow = -1
    private var signOutRow = -1
    private var accountEndRow = -1

    private var playbackHeaderRow = -1
    private var audioQualityRow = -1
    private var videoQualityRow = -1
    private var autoplayRow = -1
    private var preferVideoRow = -1
    private var videoWifiOnlyRow = -1
    private var historyReportingRow = -1
    private var showChatsFabRow = -1
    private var playbackEndRow = -1

    private var dataHeaderRow = -1
    private var clearHistoryRow = -1
    private var clearCacheRow = -1

    private val credsListener = Runnable {
        AndroidUtilities.runOnUIThread {
            reloadAccountState()
        }
    }

    override fun onFragmentCreate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        YtMusicCredentialStore.addChangeListener(credsListener)
        credentials = YtMusicCredentialStore.load(currentAccount)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        YtMusicCredentialStore.removeChangeListener(credsListener)
        scope?.cancel()
        scope = null
        super.onFragmentDestroy()
    }

    override fun onResume() {
        super.onResume()
        reloadAccountState()
    }

    override fun useSimpleActionBar(): Boolean = true

    override fun getActionBarTitle(): String = LocaleController.getString(R.string.YtMusic)

    override fun updateRows() {
        super.updateRows()

        accountHeaderRow = addRow()
        if (credentials != null) {
            accountProfileRow = addRow()
            signInRow = -1
            brandAccountRow = if (brandAccounts.size > 1) addRow() else -1
            signOutRow = addRow()
        } else {
            accountProfileRow = -1
            signInRow = addRow()
            brandAccountRow = -1
            signOutRow = -1
        }
        accountEndRow = addRow()

        playbackHeaderRow = addRow()
        audioQualityRow = addRow()
        videoQualityRow = addRow()
        autoplayRow = addRow()
        preferVideoRow = addRow()
        videoWifiOnlyRow = addRow()
        historyReportingRow = addRow()
        showChatsFabRow = addRow()
        playbackEndRow = addRow()

        dataHeaderRow = addRow()
        clearHistoryRow = addRow()
        clearCacheRow = addRow()
    }

    private fun reloadAccountState() {
        val loaded = YtMusicCredentialStore.load(currentAccount)
        val authChanged = (loaded == null) != (credentials == null) || loaded?.delegatedSessionId != credentials?.delegatedSessionId
        credentials = loaded
        if (loaded == null) {
            brandAccountsJob?.cancel()
            brandAccounts.clear()
        } else if (brandAccounts.isEmpty() || authChanged) {
            fetchBrandAccounts()
        }
        updateRows()
        val lv = listView
        if (lv != null && lv.isComputingLayout) {
            lv.post { listAdapter?.notifyDataSetChanged() }
        } else {
            listAdapter?.notifyDataSetChanged()
        }
    }

    private fun fetchBrandAccounts() {
        if (credentials == null) return
        brandAccountsJob?.cancel()
        brandAccountsJob = scope?.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    InnerTubeClient.fetchBrandAccounts(currentAccount)
                }
                brandAccounts.clear()
                brandAccounts.addAll(list)
                updateRows()
                listAdapter?.notifyDataSetChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicSettingsActivity fetchBrandAccounts failed", e)
            }
        }
    }

    override fun createAdapter(context: Context): BaseListAdapter = ListAdapter(context)

    override fun onItemClick(view: View, position: Int, x: Float, y: Float) {
        when (position) {
            signInRow -> {
                presentFragment(
                    YtMusicLoginActivity {
                        reloadAccountState()
                    },
                )
            }
            brandAccountRow -> showBrandAccountDialog()
            signOutRow -> showSignOutDialog()
            audioQualityRow -> showQualityDialog()
            videoQualityRow -> showVideoQualityDialog()
            autoplayRow -> {
                val next = !YtMusicSettings.isAutoplayEnabled()
                YtMusicSettings.setAutoplayEnabled(next)
                (view as? TextCheckCell)?.setChecked(next)
            }
            preferVideoRow -> {
                val next = !YtMusicSettings.isPreferVideoEnabled()
                YtMusicSettings.setPreferVideoEnabled(next)
                (view as? TextCheckCell)?.setChecked(next)
            }
            videoWifiOnlyRow -> {
                val next = !YtMusicSettings.isVideoWifiOnly()
                YtMusicSettings.setVideoWifiOnly(next)
                (view as? TextCheckCell)?.setChecked(next)
            }
            historyReportingRow -> {
                val next = !YtMusicSettings.isHistoryReportingEnabled()
                YtMusicSettings.setHistoryReportingEnabled(next)
                (view as? TextCheckCell)?.setChecked(next)
            }
            showChatsFabRow -> {
                val next = !YtMusicSettings.isShowChatsFabEnabled()
                YtMusicSettings.setShowChatsFabEnabled(next)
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

    private fun showBrandAccountDialog() {
        val activity = parentActivity ?: return
        if (brandAccounts.size <= 1) return
        val labels = brandAccounts.map { acct ->
            if (!acct.subtitle.isNullOrBlank()) "${acct.name} (${acct.subtitle})" else acct.name
        }.toTypedArray()
        val builder = AlertDialog.Builder(activity, resourcesProvider)
        builder.setTitle("Brand account")
        builder.setItems(labels) { _, which ->
            val chosen = brandAccounts.getOrNull(which) ?: return@setItems
            YtMusicCredentialStore.updateDelegatedSession(
                account = currentAccount,
                delegatedSessionId = chosen.pageId,
                displayName = chosen.name,
                avatarUrl = chosen.avatarUrl,
            )
            InnerTubeClient.invalidateHomeFeedCache(currentAccount)
            InnerTubeClient.clearStreamCache()
            reloadAccountState()
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null)
        showDialog(builder.create())
    }

    private fun showSignOutDialog() {
        val activity = parentActivity ?: return
        val builder = AlertDialog.Builder(activity, resourcesProvider)
        builder.setTitle("Sign out")
        builder.setMessage("Sign out of YouTube Music for this Telegram account?")
        builder.setPositiveButton("Sign out") { _, _ ->
            YtMusicCredentialStore.wipe(currentAccount)
            InnerTubeClient.invalidateHomeFeedCache(currentAccount)
            InnerTubeClient.clearStreamCache()
            YtMusicLoginActivity.clearWebViewSession()
            brandAccounts.clear()
            reloadAccountState()
            BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.saved_messages, "Signed out of YouTube Music")
                .show()
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null)
        showDialog(builder.create())
    }

    private fun showVideoQualityDialog() {
        val activity = parentActivity ?: return
        val qualities = YtVideoQuality.entries
        val labels = qualities.map { it.label }.toTypedArray()
        val builder = AlertDialog.Builder(activity, resourcesProvider)
        builder.setTitle(LocaleController.getString(R.string.YtMusicVideoQuality))
        builder.setItems(labels) { _, which ->
            val selected = qualities.getOrNull(which) ?: return@setItems
            YtMusicSettings.setVideoQuality(selected)
            listAdapter?.notifyItemChanged(videoQualityRow)
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null)
        showDialog(builder.create())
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

    private inner class AccountProfileCell(context: Context) : FrameLayout(context) {
        private val avatarView = BackupImageView(context).apply {
            setRoundRadius(dp(22f))
        }
        private val nameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            typeface = AndroidUtilities.bold()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val subView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            addView(avatarView, LayoutHelper.createFrame(44, 44f, Gravity.START or Gravity.CENTER_VERTICAL, 16f, 0f, 0f, 0f))
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
                addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 2f, 0f, 0f))
            }
            addView(textCol, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER_VERTICAL, 74f, 0f, 16f, 0f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(64f), MeasureSpec.EXACTLY),
            )
        }

        fun bind(creds: YtMusicCredentials?) {
            nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
            subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider))
            nameView.text = creds?.displayName ?: "YouTube Music"
            subView.text = if (!creds?.delegatedSessionId.isNullOrBlank()) "Brand account active" else "Signed in"
            val placeholder = ColorDrawable(Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider))
            val avatar = creds?.avatarUrl
            if (!avatar.isNullOrBlank()) {
                avatarView.setImage(ImageLocation.getForPath(avatar), "120_120", placeholder, creds)
            } else {
                avatarView.setImageDrawable(placeholder)
            }
        }
    }

    private inner class ListAdapter(context: Context) : BaseListAdapter(context) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == TYPE_ACCOUNT_CARD) {
                val cell = AccountProfileCell(mContext).apply {
                    setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider))
                }
                cell.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                return RecyclerListView.Holder(cell)
            }
            return super.onCreateViewHolder(parent, viewType)
        }

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean {
            if (holder.itemViewType == TYPE_ACCOUNT_CARD) return false
            return super.isEnabled(holder)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, partial: Boolean) {
            when (holder.itemViewType) {
                TYPE_ACCOUNT_CARD -> {
                    (holder.itemView as AccountProfileCell).bind(credentials)
                }
                TYPE_SHADOW -> {
                    holder.itemView.background = Theme.getThemedDrawable(
                        mContext,
                        R.drawable.greydivider,
                        Theme.key_windowBackgroundGrayShadow,
                    )
                }
                TYPE_HEADER -> {
                    val header = holder.itemView as HeaderCell
                    when (position) {
                        accountHeaderRow -> header.setText("Account")
                        playbackHeaderRow -> header.setText("Playback")
                        dataHeaderRow -> header.setText("Search & Cache")
                    }
                }
                TYPE_SETTINGS -> {
                    val cell = holder.itemView as TextSettingsCell
                    if (position == audioQualityRow) {
                        cell.setTextAndValue("Audio quality", YtMusicSettings.getAudioQuality().label, true)
                    } else if (position == videoQualityRow) {
                        cell.setTextAndValue(LocaleController.getString(R.string.YtMusicVideoQuality), YtMusicSettings.getVideoQuality().label, true)
                    } else if (position == brandAccountRow) {
                        val activeName = brandAccounts.firstOrNull {
                            it.pageId == credentials?.delegatedSessionId
                        }?.name ?: credentials?.displayName ?: "Default"
                        cell.setTextAndValue("Brand account", activeName, true)
                    }
                }
                TYPE_CHECK -> {
                    val cell = holder.itemView as TextCheckCell
                    when (position) {
                        autoplayRow -> cell.setTextAndCheck("Autoplay", YtMusicSettings.isAutoplayEnabled(), true)
                        preferVideoRow -> cell.setTextAndCheck(LocaleController.getString(R.string.YtMusicPreferVideo), YtMusicSettings.isPreferVideoEnabled(), true)
                        videoWifiOnlyRow -> cell.setTextAndCheck(LocaleController.getString(R.string.YtMusicVideoWifiOnly), YtMusicSettings.isVideoWifiOnly(), true)
                        historyReportingRow -> cell.setTextAndValueAndCheck(
                            LocaleController.getString(R.string.YtMusicHistoryReporting),
                            LocaleController.getString(R.string.YtMusicHistoryReportingDesc),
                            YtMusicSettings.isHistoryReportingEnabled(),
                            true,
                            true,
                        )
                        showChatsFabRow -> cell.setTextAndValueAndCheck(
                            LocaleController.getString(R.string.YtMusicShowChatsFab),
                            LocaleController.getString(R.string.YtMusicShowChatsFabDesc),
                            YtMusicSettings.isShowChatsFabEnabled(),
                            true,
                            false,
                        )
                    }
                }
                TYPE_TEXT -> {
                    val cell = holder.itemView as TextCell
                    when (position) {
                        signInRow -> {
                            cell.setColors(Theme.key_windowBackgroundWhiteBlueText4, Theme.key_windowBackgroundWhiteBlueText4)
                            cell.setTextAndIcon("Sign in", R.drawable.msg_add, false)
                        }
                        signOutRow -> {
                            cell.setColors(Theme.key_text_RedRegular, Theme.key_text_RedRegular)
                            cell.setTextAndIcon("Sign out", R.drawable.msg_delete, false)
                        }
                        clearHistoryRow -> {
                            cell.setColors(Theme.key_windowBackgroundWhiteGrayIcon, Theme.key_windowBackgroundWhiteBlackText)
                            cell.setTextAndIcon(LocaleController.getString(R.string.ClearHistory), R.drawable.msg_delete, true)
                        }
                        clearCacheRow -> {
                            cell.setColors(Theme.key_windowBackgroundWhiteGrayIcon, Theme.key_windowBackgroundWhiteBlackText)
                            cell.setTextAndIcon("Clear stream & feed cache", R.drawable.msg_clear, false)
                        }
                    }
                }
            }
        }

        override fun getItemViewType(position: Int): Int = when (position) {
            accountHeaderRow, playbackHeaderRow, dataHeaderRow -> TYPE_HEADER
            accountProfileRow -> TYPE_ACCOUNT_CARD
            brandAccountRow, audioQualityRow, videoQualityRow -> TYPE_SETTINGS
            autoplayRow, preferVideoRow, videoWifiOnlyRow, historyReportingRow -> TYPE_CHECK
            signInRow, signOutRow, clearHistoryRow, clearCacheRow -> TYPE_TEXT
            accountEndRow, playbackEndRow -> TYPE_SHADOW
            else -> TYPE_SHADOW
        }
    }
}
