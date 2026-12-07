package org.telegram.ytmusic

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeDescription
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.FragmentContextView
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.RecyclerListView

internal class YtMusicActivity : BaseFragment(), NotificationCenter.NotificationCenterDelegate {

    private var scope: CoroutineScope? = null
    private var searchJob: Job? = null
    private var radioJob: Job? = null

    private lateinit var rootLayout: FrameLayout
    private lateinit var filterBar: LinearLayout
    private lateinit var listView: RecyclerListView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: TracksAdapter
    private lateinit var emptyTextView: TextView
    private lateinit var progressView: RadialProgressView
    private var fragmentContextView: FragmentContextView? = null
    private var searchItem: ActionBarMenuItem? = null

    private val filterViews = ArrayList<TextView>(3)
    private var currentFilter = YtSearchFilter.ALL
    private var currentQuery = ""
    private var continuationToken: String? = null
    private var isLoadingMore = false
    private val tracks = ArrayList<YtTrack>()

    override fun onFragmentCreate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidReset)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidReset)
        scope?.cancel()
        scope = null
        super.onFragmentDestroy()
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setTitle(LocaleController.getString(R.string.YtMusic))
        actionBar.setAllowOverlayTitle(true)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) {
                    finishFragment()
                }
            }
        })

        val menu = actionBar.createMenu()
        searchItem = menu.addItem(1, R.drawable.ic_ab_search)
            .setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    searchItem?.searchField?.hint = LocaleController.getString(R.string.YtMusicSearchHint)
                }

                override fun onSearchCollapse() {
                    if (tracks.isEmpty()) {
                        updateState(loading = false, message = LocaleController.getString(R.string.YtMusicEmptyHint))
                    }
                }

                override fun onTextChanged(editText: EditText?) {
                    val q = editText?.text?.toString()?.trim().orEmpty()
                    if (q.isEmpty()) {
                        searchJob?.cancel()
                        searchJob = null
                        isLoadingMore = false
                        currentQuery = ""
                        continuationToken = null
                        tracks.clear()
                        adapter.notifyDataSetChanged()
                        updateState(loading = false, message = LocaleController.getString(R.string.YtMusicEmptyHint))
                    }
                }

                override fun onSearchPressed(editText: EditText?) {
                    val q = editText?.text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) {
                        AndroidUtilities.hideKeyboard(editText)
                        performSearch(q, reset = true)
                    }
                }
            })
        searchItem?.setSearchFieldHint(LocaleController.getString(R.string.YtMusicSearchHint))

        rootLayout = FrameLayout(context)
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        fragmentView = rootLayout

        filterBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        }
        val filters = listOf(
            YtSearchFilter.ALL to LocaleController.getString(R.string.YtMusicTabAll),
            YtSearchFilter.SONGS to LocaleController.getString(R.string.YtMusicTabSongs),
            YtSearchFilter.VIDEOS to LocaleController.getString(R.string.YtMusicTabVideos),
        )
        filterViews.clear()
        for ((filter, label) in filters) {
            val chip = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                setOnClickListener {
                    if (currentFilter != filter) {
                        currentFilter = filter
                        updateFilterChips()
                        if (currentQuery.isNotEmpty()) {
                            performSearch(currentQuery, reset = true)
                        }
                    }
                }
            }
            filterViews.add(chip)
            filterBar.addView(
                chip,
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 8f, 0f),
            )
        }
        updateFilterChips()
        rootLayout.addView(filterBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP))

        listView = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).also {
                this@YtMusicActivity.layoutManager = it
            }
            adapter = TracksAdapter(context).also {
                this@YtMusicActivity.adapter = it
            }
            setOnItemClickListener { _, position ->
                if (position in tracks.indices) {
                    playTrackAt(position)
                }
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || isLoadingMore || continuationToken.isNullOrBlank()) return
                    val total = this@YtMusicActivity.layoutManager.itemCount
                    val lastVisible = this@YtMusicActivity.layoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 5) {
                        performSearch(currentQuery, reset = false)
                    }
                }
            })
        }
        rootLayout.addView(
            listView,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.TOP, 0f, 48f, 0f, 0f),
        )

        emptyTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            gravity = Gravity.CENTER
            setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            text = LocaleController.getString(R.string.YtMusicEmptyHint)
        }
        rootLayout.addView(
            emptyTextView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER, 32f, 24f, 32f, 0f),
        )

        progressView = RadialProgressView(context).apply {
            setSize(dp(32f))
            setProgressColor(getThemedColor(Theme.key_progressCircle))
            visibility = View.GONE
        }
        rootLayout.addView(
            progressView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER),
        )

        fragmentContextView = FragmentContextView(context, this, false).also { ctxView ->
            rootLayout.addView(
                ctxView,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 38f, Gravity.TOP, 0f, 48f, 0f, 0f),
            )
        }

        updateState(loading = false, message = LocaleController.getString(R.string.YtMusicEmptyHint))
        return fragmentView
    }

    override fun onResume() {
        super.onResume()
        if (currentQuery.isEmpty() && tracks.isEmpty()) {
            actionBar.openSearchField("", false)
        }
        updateListTopPadding()
    }

    private fun updateListTopPadding() {
        if (!::listView.isInitialized) return
        val ctxVisible = fragmentContextView?.visibility == View.VISIBLE
        val desiredTopMargin = dp(48f) + if (ctxVisible) dp(38f) else 0
        val lp = listView.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.topMargin != desiredTopMargin) {
            lp.topMargin = desiredTopMargin
            listView.layoutParams = lp
        }
    }

    private fun updateFilterChips() {
        val activeBg = getThemedColor(Theme.key_featuredStickers_addButton)
        val activeText = getThemedColor(Theme.key_featuredStickers_buttonText)
        val inactiveBg = ColorUtils.setAlphaComponent(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2), 28)
        val inactiveText = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        val filters = listOf(YtSearchFilter.ALL, YtSearchFilter.SONGS, YtSearchFilter.VIDEOS)
        for (i in filterViews.indices) {
            val selected = filters[i] == currentFilter
            val chip = filterViews[i]
            chip.background = Theme.createRoundRectDrawable(dp(16f), if (selected) activeBg else inactiveBg)
            chip.setTextColor(if (selected) activeText else inactiveText)
        }
    }

    private fun performSearch(query: String, reset: Boolean) {
        if (query.isBlank()) return
        if (reset) {
            searchJob?.cancel()
            isLoadingMore = false
            currentQuery = query
            continuationToken = null
            tracks.clear()
            adapter.notifyDataSetChanged()
            updateState(loading = true, message = null)
        } else {
            if (isLoadingMore || continuationToken.isNullOrBlank()) return
            isLoadingMore = true
        }

        val tokenToLoad = if (reset) null else continuationToken
        val filterToUse = currentFilter
        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val res = withContext(Dispatchers.IO) {
                    InnerTubeClient.search(query, filterToUse, tokenToLoad)
                }
                if (searchJob !== jobRef) return@launch
                if (reset) {
                    tracks.clear()
                }
                val existingIds = tracks.mapTo(HashSet()) { it.videoId }
                val newTracks = res.tracks.filter { existingIds.add(it.videoId) }
                tracks.addAll(newTracks)
                continuationToken = res.continuation
                adapter.notifyDataSetChanged()
                isLoadingMore = false
                updateState(
                    loading = false,
                    message = if (tracks.isEmpty()) LocaleController.getString(R.string.YtMusicNoResults) else null,
                )
            } catch (e: CancellationException) {
                if (searchJob === jobRef) {
                    isLoadingMore = false
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity search failed", e)
                if (searchJob === jobRef) {
                    isLoadingMore = false
                    if (reset && tracks.isEmpty()) {
                        updateState(loading = false, message = LocaleController.getString(R.string.YtMusicLoadError))
                    } else {
                        BulletinFactory.of(this@YtMusicActivity)
                            .createErrorBulletin(LocaleController.getString(R.string.YtMusicLoadError))
                            .show()
                    }
                }
            }
        }
        searchJob = jobRef
        jobRef?.start()
    }

    private fun playTrackAt(position: Int) {
        val snapshot = ArrayList(tracks.subList(position, tracks.size))
        if (snapshot.isEmpty()) return
        val msgs = YtMusicMessageFactory.buildPlaylistMessages(snapshot, currentAccount)
        if (msgs.isEmpty()) return
        MediaController.getInstance().setPlaylist(msgs, msgs[0], 0L, false, null)
        updateListTopPadding()
        adapter.notifyDataSetChanged()
    }

    private fun startRadio(track: YtTrack) {
        radioJob?.cancel()
        radioJob = scope?.launch {
            try {
                val radioTracks = withContext(Dispatchers.IO) {
                    InnerTubeClient.fetchRadioQueue(track.videoId)
                }
                val queue = if (radioTracks.isNotEmpty()) {
                    if (radioTracks.any { it.videoId == track.videoId }) {
                        val idx = radioTracks.indexOfFirst { it.videoId == track.videoId }
                        radioTracks.drop(idx)
                    } else {
                        listOf(track) + radioTracks
                    }
                } else {
                    listOf(track)
                }
                val msgs = YtMusicMessageFactory.buildPlaylistMessages(queue, currentAccount)
                if (msgs.isNotEmpty()) {
                    MediaController.getInstance().setPlaylist(msgs, msgs[0], 0L, false, null)
                    updateListTopPadding()
                    adapter.notifyDataSetChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity startRadio failed", e)
                BulletinFactory.of(this@YtMusicActivity)
                    .createErrorBulletin(LocaleController.getString(R.string.YtMusicStreamError))
                    .show()
            }
        }
    }

    private fun showTrackMenu(anchor: View, position: Int) {
        val track = tracks.getOrNull(position) ?: return
        val options = ItemOptions.makeOptions(this, anchor)
        options.add(R.drawable.msg_round_play_m, LocaleController.getString(R.string.AccActionPlay)) {
            options.dismiss()
            playTrackAt(position)
        }
        options.add(R.drawable.msg_forward, LocaleController.getString(R.string.YtMusicPlayNext)) {
            options.dismiss()
            val msg = YtMusicMessageFactory.createSingleMessage(track, currentAccount)
            MediaController.getInstance().addToMusicQueue(msg, true)
            updateListTopPadding()
            BulletinFactory.of(this).createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicPlayNext)).show()
        }
        options.add(R.drawable.msg_add, LocaleController.getString(R.string.YtMusicAddToQueue)) {
            options.dismiss()
            val msg = YtMusicMessageFactory.createSingleMessage(track, currentAccount)
            MediaController.getInstance().addToMusicQueue(msg, false)
            updateListTopPadding()
            BulletinFactory.of(this).createSimpleBulletin(R.raw.saved_messages, LocaleController.getString(R.string.YtMusicAddToQueue)).show()
        }
        options.add(R.drawable.msg_channel, LocaleController.getString(R.string.YtMusicStartRadio)) {
            options.dismiss()
            startRadio(track)
        }
        options.show()
    }

    private fun updateState(loading: Boolean, message: String?) {
        if (!::progressView.isInitialized) return
        progressView.visibility = if (loading) View.VISIBLE else View.GONE
        if (!loading && !message.isNullOrBlank()) {
            emptyTextView.text = message
            emptyTextView.visibility = View.VISIBLE
        } else {
            emptyTextView.visibility = View.GONE
        }
        listView.visibility = if (tracks.isEmpty()) View.INVISIBLE else View.VISIBLE
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.messagePlayingDidStart ||
            id == NotificationCenter.messagePlayingPlayStateChanged ||
            id == NotificationCenter.messagePlayingDidReset
        ) {
            updateListTopPadding()
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
    }

    override fun getThemeDescriptions(): ArrayList<ThemeDescription> {
        val list = ArrayList<ThemeDescription>()
        val delegate = ThemeDescription.ThemeDescriptionDelegate {
            updateFilterChips()
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
        list.add(ThemeDescription(rootLayout, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(filterBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, delegate, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR, null, null, null, null, Theme.key_actionBarDefaultIcon))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR, null, null, null, null, Theme.key_actionBarDefaultTitle))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR, null, null, null, null, Theme.key_actionBarDefaultSelector))
        list.add(ThemeDescription(emptyTextView, ThemeDescription.FLAG_TEXTCOLOR, null, null, null, null, Theme.key_windowBackgroundWhiteGrayText2))
        list.add(ThemeDescription(listView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteBlackText))
        list.add(ThemeDescription(listView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteGrayText2))
        list.add(ThemeDescription(listView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteBlueText))
        return list
    }

    private inner class TracksAdapter(private val context: Context) : RecyclerListView.SelectionAdapter() {

        override fun getItemCount(): Int = tracks.size

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = true

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val cell = YtMusicTrackCell(context, resourceProvider)
            cell.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return RecyclerListView.Holder(cell)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val cell = holder.itemView as YtMusicTrackCell
            val track = tracks[position]
            val playingMsg = MediaController.getInstance().playingMessageObject
            val playingTrack = YtMusicMessageFactory.getTrack(playingMsg)
            val isCurrent = playingTrack != null && playingTrack.videoId == track.videoId
            cell.bind(track, isCurrent, position + 1 < tracks.size)
            cell.optionsButton.setOnClickListener { v ->
                val adapterPos = holder.adapterPosition
                if (adapterPos in tracks.indices) {
                    showTrackMenu(v, adapterPos)
                }
            }
        }
    }
}
