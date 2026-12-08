package org.telegram.ytmusic

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeDescription
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.FragmentContextView
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.RecyclerListView

internal class YtMusicDetailActivity private constructor(
    private val mode: Mode,
    private val browseId: String,
    private val initialTitle: String,
    private val initialSubtitle: String?,
    private val initialThumbnailUrl: String?,
    private val isAlbumHint: Boolean,
) : BaseFragment(), NotificationCenter.NotificationCenterDelegate {

    private enum class Mode {
        ALBUM_OR_PLAYLIST,
        ARTIST,
    }

    private sealed interface Row {
        data object Header : Row
        data class SectionTitle(val title: String) : Row
        data class TrackRow(val track: YtTrack, val trackIndex: Int, val needDivider: Boolean) : Row
        data class ShelfRow(val shelf: YtShelf) : Row
    }

    companion object {
        private const val ARG_TITLE = "yt_detail_title"

        fun forAlbumOrPlaylist(
            browseId: String,
            title: String,
            isAlbum: Boolean,
            thumbnailUrl: String? = null,
            subtitle: String? = null,
        ): YtMusicDetailActivity = YtMusicDetailActivity(
            mode = Mode.ALBUM_OR_PLAYLIST,
            browseId = browseId,
            initialTitle = title,
            initialSubtitle = subtitle,
            initialThumbnailUrl = thumbnailUrl,
            isAlbumHint = isAlbum,
        ).apply {
            arguments = Bundle().apply {
                putString(ARG_TITLE, title)
            }
        }

        fun forArtist(
            browseId: String,
            name: String,
            thumbnailUrl: String? = null,
        ): YtMusicDetailActivity = YtMusicDetailActivity(
            mode = Mode.ARTIST,
            browseId = browseId,
            initialTitle = name,
            initialSubtitle = null,
            initialThumbnailUrl = thumbnailUrl,
            isAlbumHint = false,
        ).apply {
            arguments = Bundle().apply {
                putString(ARG_TITLE, name)
            }
        }
    }

    private var scope: CoroutineScope? = null
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var radioJob: Job? = null

    private lateinit var rootLayout: FrameLayout
    private lateinit var pullRefreshLayout: YtPullToRefreshLayout
    private lateinit var listView: RecyclerListView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: DetailAdapter
    private lateinit var stateLayout: LinearLayout
    private lateinit var stateTextView: TextView
    private lateinit var retryButton: TextView
    private lateinit var progressView: RadialProgressView
    private var fragmentContextView: FragmentContextView? = null

    private var albumDetail: YtAlbumOrPlaylistDetail? = null
    private var artistDetail: YtArtistDetail? = null
    private val tracks = ArrayList<YtTrack>()
    private val rows = ArrayList<Row>()
    private var continuationToken: String? = null
    private var isLoadingMore = false
    private var moreError = false
    private var consecutiveEmptyPages = 0

    private val detailSourceId: String
        get() = "detail:$browseId"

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
        val argTitle = arguments?.getString(ARG_TITLE)?.takeIf { it.isNotBlank() } ?: initialTitle
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(false)
        actionBar.setTitle(argTitle)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) {
                    finishFragment()
                }
            }
        })

        rootLayout = FrameLayout(context)
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        fragmentView = rootLayout

        pullRefreshLayout = YtPullToRefreshLayout(context, resourceProvider).apply {
            onRefreshListener = {
                loadInitial(fromPullRefresh = true)
            }
        }

        listView = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).also {
                this@YtMusicDetailActivity.layoutManager = it
            }
            adapter = DetailAdapter(context).also {
                this@YtMusicDetailActivity.adapter = it
            }
            setOnItemClickListener { _, position ->
                val row = rows.getOrNull(position) ?: return@setOnItemClickListener
                if (row is Row.TrackRow) {
                    YtMusicPlayback.playQueue(tracks, row.trackIndex, currentAccount, sourceId = detailSourceId) {
                        onPlaybackUpdated()
                    }
                }
            }
            setOnItemLongClickListener { view, position ->
                val row = rows.getOrNull(position)
                if (row is Row.TrackRow) {
                    YtMusicPlayback.showTrackMenu(
                        fragment = this@YtMusicDetailActivity,
                        anchor = view,
                        scope = scope,
                        queue = tracks,
                        position = row.trackIndex,
                        currentAccount = currentAccount,
                        ownedPlaylistId = if (albumDetail?.isOwned == true) albumDetail?.playlistId else null,
                        onTrackRemoved = { removedIdx ->
                            if (removedIdx in tracks.indices) {
                                tracks.removeAt(removedIdx)
                                rebuildRows()
                            }
                        },
                        onRadioJobStarted = {
                            radioJob?.cancel()
                            radioJob = it
                        },
                        onPlaybackChanged = { onPlaybackUpdated() },
                    )
                    true
                } else {
                    false
                }
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || isLoadingMore || moreError || continuationToken.isNullOrBlank()) return
                    val total = this@YtMusicDetailActivity.layoutManager.itemCount
                    val lastVisible = this@YtMusicDetailActivity.layoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 3) {
                        if (recyclerView.isComputingLayout) {
                            recyclerView.post {
                                if (::listView.isInitialized && listView.isAttachedToWindow && fragmentView != null) {
                                    loadMorePlaylistTracks()
                                }
                            }
                        } else {
                            loadMorePlaylistTracks()
                        }
                    }
                }
            })
        }
        pullRefreshLayout.setContentView(listView)
        rootLayout.addView(
            pullRefreshLayout,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP),
        )

        stateLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        stateTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            gravity = Gravity.CENTER
            setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
        }
        stateLayout.addView(
            stateTextView,
            LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 32f, 0f, 32f, 12f),
        )
        retryButton = TextView(context).apply {
            text = LocaleController.getString(R.string.Retry)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(20f), dp(9f), dp(20f), dp(9f))
            setOnClickListener {
                loadInitial(fromPullRefresh = false)
            }
        }
        applyRetryButtonTheme()
        stateLayout.addView(retryButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
        rootLayout.addView(stateLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

        progressView = RadialProgressView(context).apply {
            setSize(dp(32f))
            setProgressColor(getThemedColor(Theme.key_progressCircle))
            visibility = View.GONE
        }
        rootLayout.addView(progressView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))

        fragmentContextView = object : FragmentContextView(context, this, false, resourceProvider) {
            override fun setVisibility(visibility: Int) {
                super.setVisibility(visibility)
                updateListTopMargin()
            }
        }.also { ctxView ->
            rootLayout.addView(ctxView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 38, Gravity.TOP))
        }

        loadInitial(fromPullRefresh = false)
        return fragmentView
    }

    override fun onResume() {
        super.onResume()
        updateListTopMargin()
    }

    private fun updateListTopMargin() {
        if (!::pullRefreshLayout.isInitialized) return
        val ctxVisible = fragmentContextView?.visibility == View.VISIBLE
        val desiredTop = if (ctxVisible) dp(38f) else 0
        val lp = pullRefreshLayout.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.topMargin != desiredTop) {
            lp.topMargin = desiredTop
            pullRefreshLayout.layoutParams = lp
        }
    }

    private fun onPlaybackUpdated() {
        updateListTopMargin()
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
    }

    private fun scheduleViewportFillCheck() {
        if (!::listView.isInitialized || mode != Mode.ALBUM_OR_PLAYLIST) return
        listView.post {
            maybeLoadMoreToFillViewport()
        }
    }

    private fun maybeLoadMoreToFillViewport() {
        if (!::listView.isInitialized || mode != Mode.ALBUM_OR_PLAYLIST || isLoadingMore || moreError) {
            return
        }
        if (continuationToken.isNullOrBlank() || consecutiveEmptyPages >= 2) {
            return
        }
        val canScrollDown = listView.canScrollVertically(1)
        val total = layoutManager.itemCount
        val lastVisible = layoutManager.findLastVisibleItemPosition()
        val nearEnd = total > 0 && lastVisible >= total - 3
        if (!canScrollDown || nearEnd) {
            loadMorePlaylistTracks()
        }
    }

    private fun loadInitial(fromPullRefresh: Boolean) {
        loadJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        isLoadingMore = false
        moreError = false
        consecutiveEmptyPages = 0
        if (!fromPullRefresh && rows.isEmpty()) {
            updateState(loading = true, errorMessage = null)
        }
        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                when (mode) {
                    Mode.ALBUM_OR_PLAYLIST -> {
                        val detail = withContext(Dispatchers.IO) {
                            InnerTubeClient.browseAlbumOrPlaylist(browseId, continuation = null, isAlbumHint = isAlbumHint)
                        }
                        if (loadJob !== jobRef) return@launch
                        albumDetail = detail
                        val newTitle = detail.title.takeIf { it.isNotBlank() }
                        if (newTitle != null && newTitle != actionBar.title) {
                            actionBar.setTitle(newTitle)
                        }
                        tracks.clear()
                        tracks.addAll(detail.tracks)
                        continuationToken = detail.continuation
                        rebuildRows()
                    }
                    Mode.ARTIST -> {
                        val detail = withContext(Dispatchers.IO) {
                            InnerTubeClient.browseArtist(browseId)
                        }
                        if (loadJob !== jobRef) return@launch
                        artistDetail = detail
                        val newTitle = detail.name.takeIf { it.isNotBlank() }
                        if (newTitle != null && newTitle != actionBar.title) {
                            actionBar.setTitle(newTitle)
                        }
                        tracks.clear()
                        tracks.addAll(detail.topSongs)
                        continuationToken = null
                        rebuildRows()
                    }
                }
                pullRefreshLayout.setRefreshing(false)
                updateState(loading = false, errorMessage = null)
                scheduleViewportFillCheck()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicDetailActivity loadInitial failed", e)
                if (loadJob === jobRef) {
                    pullRefreshLayout.setRefreshing(false)
                    if (rows.isEmpty()) {
                        updateState(loading = false, errorMessage = LocaleController.getString(R.string.YtMusicLoadError))
                    } else {
                        BulletinFactory.of(this@YtMusicDetailActivity)
                            .createErrorBulletin(LocaleController.getString(R.string.YtMusicLoadError))
                            .show()
                    }
                }
            }
        }
        loadJob = jobRef
        jobRef?.start()
    }

    private fun loadMorePlaylistTracks() {
        if (mode != Mode.ALBUM_OR_PLAYLIST || isLoadingMore || continuationToken.isNullOrBlank()) return
        val token = continuationToken ?: return
        if (::listView.isInitialized && listView.isComputingLayout) {
            listView.post {
                if (::listView.isInitialized && listView.isAttachedToWindow && fragmentView != null) {
                    loadMorePlaylistTracks()
                }
            }
            return
        }
        moreError = false
        isLoadingMore = true
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val more = withContext(Dispatchers.IO) {
                    InnerTubeClient.browseAlbumOrPlaylist(browseId, continuation = token, isAlbumHint = isAlbumHint)
                }
                if (loadMoreJob !== jobRef) return@launch
                val prevRowsSize = rows.size
                val existing = tracks.mapTo(HashSet()) { it.videoId }
                val newTracks = more.tracks.filter { existing.add(it.videoId) }
                tracks.addAll(newTracks)
                if (newTracks.isEmpty()) {
                    consecutiveEmptyPages++
                } else {
                    consecutiveEmptyPages = 0
                }
                val next = more.continuation
                continuationToken = if (next == token) null else next
                isLoadingMore = false
                moreError = false
                rebuildRows(notify = false)
                val insertedCount = rows.size - prevRowsSize
                if (::adapter.isInitialized) {
                    if (insertedCount > 0 && ::listView.isInitialized && !listView.isComputingLayout) {
                        if (prevRowsSize > 0) {
                            adapter.notifyItemChanged(prevRowsSize - 1)
                        }
                        adapter.notifyItemRemoved(prevRowsSize)
                        adapter.notifyItemRangeInserted(prevRowsSize, insertedCount)
                    } else {
                        adapter.notifyDataSetChanged()
                    }
                }
                if (newTracks.isNotEmpty()) {
                    YtMusicPlayback.appendNewTracksToActiveQueue(detailSourceId, newTracks, currentAccount)
                }
                scheduleViewportFillCheck()
            } catch (e: CancellationException) {
                if (loadMoreJob === jobRef) {
                    isLoadingMore = false
                    if (::adapter.isInitialized) {
                        adapter.notifyDataSetChanged()
                    }
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicDetailActivity continuation failed", e)
                if (loadMoreJob === jobRef) {
                    isLoadingMore = false
                    moreError = true
                    if (::adapter.isInitialized) {
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }
        loadMoreJob = jobRef
        jobRef?.start()
    }

    private fun rebuildRows(notify: Boolean = true) {
        rows.clear()
        when (mode) {
            Mode.ALBUM_OR_PLAYLIST -> {
                if (albumDetail != null) {
                    rows.add(Row.Header)
                    for (i in tracks.indices) {
                        rows.add(Row.TrackRow(tracks[i], i, i + 1 < tracks.size))
                    }
                }
            }
            Mode.ARTIST -> {
                val detail = artistDetail
                if (detail != null) {
                    rows.add(Row.Header)
                    if (tracks.isNotEmpty()) {
                        rows.add(Row.SectionTitle(detail.topSongsTitle ?: "Top songs"))
                        for (i in tracks.indices) {
                            rows.add(Row.TrackRow(tracks[i], i, i + 1 < tracks.size))
                        }
                    }
                    for (shelf in detail.shelves) {
                        if (shelf.items.isNotEmpty()) {
                            rows.add(Row.ShelfRow(shelf))
                        }
                    }
                }
            }
        }
        if (notify) {
            adapter.notifyDataSetChanged()
        }
    }

    private fun updateState(loading: Boolean, errorMessage: String?) {
        if (!::progressView.isInitialized) return
        progressView.visibility = if (loading) View.VISIBLE else View.GONE
        if (!loading && !errorMessage.isNullOrBlank()) {
            stateTextView.text = errorMessage
            stateLayout.visibility = View.VISIBLE
        } else {
            stateLayout.visibility = View.GONE
        }
        pullRefreshLayout.visibility = if (rows.isEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private fun applyRetryButtonTheme() {
        retryButton.background = Theme.createSimpleSelectorRoundRectDrawable(
            dp(18f),
            getThemedColor(Theme.key_featuredStickers_addButton),
            getThemedColor(Theme.key_featuredStickers_addButtonPressed),
        )
        retryButton.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText))
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.messagePlayingDidStart ||
            id == NotificationCenter.messagePlayingPlayStateChanged ||
            id == NotificationCenter.messagePlayingDidReset
        ) {
            onPlaybackUpdated()
        }
    }

    override fun getThemeDescriptions(): ArrayList<ThemeDescription> {
        val list = ArrayList<ThemeDescription>()
        val delegate = ThemeDescription.ThemeDescriptionDelegate {
            applyRetryButtonTheme()
            stateTextView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            progressView.setProgressColor(getThemedColor(Theme.key_progressCircle))
            pullRefreshLayout.updateColors()
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
        list.add(ThemeDescription(rootLayout, ThemeDescription.FLAG_BACKGROUND, null, null, null, delegate, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR, null, null, null, null, Theme.key_actionBarDefaultIcon))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR, null, null, null, null, Theme.key_actionBarDefaultTitle))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR, null, null, null, null, Theme.key_actionBarDefaultSelector))
        return list
    }

    private inner class DetailAdapter(private val context: Context) : RecyclerListView.SelectionAdapter() {

        private val TYPE_HEADER = 0
        private val TYPE_SECTION_TITLE = 1
        private val TYPE_TRACK = 2
        private val TYPE_SHELF = 3
        private val TYPE_LOADING_FOOTER = 4
        private val TYPE_RETRY_FOOTER = 5

        private val hasFooter: Boolean
            get() = mode == Mode.ALBUM_OR_PLAYLIST && (isLoadingMore || (moreError && !continuationToken.isNullOrBlank()))

        override fun getItemCount(): Int = rows.size + if (hasFooter) 1 else 0

        override fun getItemViewType(position: Int): Int = if (position < rows.size) {
            when (rows[position]) {
                is Row.Header -> TYPE_HEADER
                is Row.SectionTitle -> TYPE_SECTION_TITLE
                is Row.TrackRow -> TYPE_TRACK
                is Row.ShelfRow -> TYPE_SHELF
            }
        } else if (isLoadingMore) {
            TYPE_LOADING_FOOTER
        } else {
            TYPE_RETRY_FOOTER
        }

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = holder.itemViewType == TYPE_TRACK

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = when (viewType) {
                TYPE_HEADER -> DetailHeaderView(context)
                TYPE_SECTION_TITLE -> SectionTitleView(context)
                TYPE_LOADING_FOOTER -> FrameLayout(context).apply {
                    setPadding(0, dp(14f), 0, dp(14f))
                    addView(
                        RadialProgressView(context).apply {
                            setSize(dp(24f))
                            setProgressColor(getThemedColor(Theme.key_progressCircle))
                        },
                        LayoutHelper.createFrame(24, 24, Gravity.CENTER),
                    )
                }
                TYPE_RETRY_FOOTER -> LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
                    addView(
                        TextView(context).apply {
                            text = LocaleController.getString(R.string.YtMusicLoadError)
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                            setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
                        },
                        LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 12f, 0f),
                    )
                    addView(
                        TextView(context).apply {
                            text = LocaleController.getString(R.string.Retry)
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                            typeface = AndroidUtilities.bold()
                            setPadding(dp(16f), dp(7f), dp(16f), dp(7f))
                            background = Theme.createSimpleSelectorRoundRectDrawable(
                                dp(16f),
                                getThemedColor(Theme.key_featuredStickers_addButton),
                                getThemedColor(Theme.key_featuredStickers_addButtonPressed),
                            )
                            setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText))
                            setOnClickListener { loadMorePlaylistTracks() }
                        },
                        LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT),
                    )
                }
                TYPE_SHELF -> YtMusicShelfCell(context, resourceProvider).apply {
                    onItemClick = { shelf, item, _ ->
                        YtMusicPlayback.openItem(this@YtMusicDetailActivity, shelf, item, currentAccount) {
                            onPlaybackUpdated()
                        }
                    }
                    onItemLongClick = { shelf, item, _, anchor ->
                        if (item is YtItem.Song) {
                            val queue = shelf.items.filterIsInstance<YtItem.Song>().map { it.toYtTrack() }
                            val idx = queue.indexOfFirst { it.videoId == item.videoId }
                            if (idx >= 0) {
                                YtMusicPlayback.showTrackMenu(
                                    fragment = this@YtMusicDetailActivity,
                                    anchor = anchor,
                                    scope = scope,
                                    queue = queue,
                                    position = idx,
                                    currentAccount = currentAccount,
                                    onRadioJobStarted = {
                                        radioJob?.cancel()
                                        radioJob = it
                                    },
                                    onPlaybackChanged = { onPlaybackUpdated() },
                                )
                            }
                        }
                    }
                }
                else -> YtMusicTrackCell(context, resourceProvider)
            }
            view.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (position !in rows.indices) return
            when (val row = rows[position]) {
                is Row.Header -> (holder.itemView as DetailHeaderView).bind()
                is Row.SectionTitle -> (holder.itemView as SectionTitleView).bind(row.title)
                is Row.TrackRow -> {
                    val cell = holder.itemView as YtMusicTrackCell
                    val playingTrack = YtMusicMessageFactory.getTrack(MediaController.getInstance().playingMessageObject)
                    val isCurrent = playingTrack != null && playingTrack.videoId == row.track.videoId
                    cell.bind(row.track, isCurrent, row.needDivider)
                    cell.optionsButton.setOnClickListener { v ->
                        YtMusicPlayback.showTrackMenu(
                            fragment = this@YtMusicDetailActivity,
                            anchor = v,
                            scope = scope,
                            queue = tracks,
                            position = row.trackIndex,
                            currentAccount = currentAccount,
                            ownedPlaylistId = if (albumDetail?.isOwned == true) albumDetail?.playlistId else null,
                            onTrackRemoved = { removedIdx ->
                                if (removedIdx in tracks.indices) {
                                    tracks.removeAt(removedIdx)
                                    rebuildRows()
                                }
                            },
                            onRadioJobStarted = {
                                radioJob?.cancel()
                                radioJob = it
                            },
                            onPlaybackChanged = { onPlaybackUpdated() },
                        )
                    }
                }
                is Row.ShelfRow -> {
                    val playingTrack = YtMusicMessageFactory.getTrack(MediaController.getInstance().playingMessageObject)
                    (holder.itemView as YtMusicShelfCell).bind(row.shelf, playingTrack?.videoId)
                }
            }
        }
    }

    private inner class SectionTitleView(context: Context) : LinearLayout(context) {
        private val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(16f), dp(14f), dp(16f), dp(4f))
        }

        init {
            orientation = VERTICAL
            addView(textView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        }

        fun bind(title: String) {
            textView.text = title
            textView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText))
        }
    }

    private inner class DetailHeaderView(context: Context) : LinearLayout(context) {
        private val coverView: BackupImageView
        private val titleView: TextView
        private val subtitleView: TextView
        private val metaView: TextView
        private val actionsRow: LinearLayout
        private var savedState = false
        private val playAllBtn: TextView
        private val shuffleBtn: TextView
        private val playNextBtn: TextView
        private val saveBtn: TextView

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16f), dp(16f), dp(16f), dp(12f))

            coverView = BackupImageView(context)
            addView(coverView, LayoutHelper.createLinear(136, 136, Gravity.CENTER_HORIZONTAL))

            titleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 8f, 12f, 8f, 0f))

            subtitleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 8f, 4f, 8f, 0f))

            metaView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                gravity = Gravity.CENTER
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(metaView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 8f, 4f, 8f, 0f))

            actionsRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            playAllBtn = createActionPill(context, "Play all", R.drawable.msg_round_play_m, primary = true) {
                YtMusicPlayback.playQueue(tracks, 0, currentAccount, sourceId = detailSourceId) { onPlaybackUpdated() }
            }
            shuffleBtn = createActionPill(context, "Shuffle", R.drawable.player_new_repeat_shuffle, primary = false) {
                YtMusicPlayback.playShuffled(tracks, currentAccount, sourceId = detailSourceId) { onPlaybackUpdated() }
            }
            playNextBtn = createActionPill(context, LocaleController.getString(R.string.YtMusicPlayNext), R.drawable.msg_forward, primary = false) {
                YtMusicPlayback.playNextTracks(this@YtMusicDetailActivity, tracks, currentAccount) { onPlaybackUpdated() }
            }
            saveBtn = createActionPill(context, LocaleController.getString(R.string.YtMusicSaveToLibrary), R.drawable.msg_add, primary = false) {
                val pid = albumDetail?.playlistId ?: return@createActionPill
                val targetSave = !savedState
                savedState = targetSave
                updateSaveBtnLabel()
                scope?.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            InnerTubeClient.setPlaylistOrAlbumSaved(pid, targetSave)
                        }
                        albumDetail = albumDetail?.copy(isSaved = targetSave)
                    } catch (e: Exception) {
                        FileLog.e("YtMusicDetailActivity save toggle failed", e)
                        savedState = !targetSave
                        updateSaveBtnLabel()
                        BulletinFactory.of(this@YtMusicDetailActivity)
                            .createErrorBulletin(LocaleController.getString(R.string.YtMusicActionFailed))
                            .show()
                    }
                }
            }

            actionsRow.addView(playAllBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0f, 0f, 8f, 0f))
            actionsRow.addView(shuffleBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0f, 0f, 8f, 0f))
            actionsRow.addView(playNextBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0f, 0f, 8f, 0f))
            actionsRow.addView(saveBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36))
            val actionsScroll = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(actionsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            }
            addView(actionsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 14f, 0f, 4f))
        }

        private fun createActionPill(
            context: Context,
            label: String,
            iconRes: Int,
            primary: Boolean,
            onClick: () -> Unit,
        ): TextView {
            return TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                setPadding(dp(14f), 0, dp(14f), 0)
                compoundDrawablePadding = dp(6f)
                val d = context.getDrawable(iconRes)?.mutate()?.apply {
                    setBounds(0, 0, dp(18f), dp(18f))
                }
                setCompoundDrawablesRelative(d, null, null, null)
                tag = primary
                setOnClickListener { onClick() }
            }
        }

        private fun stylePill(pill: TextView) {
            val primary = pill.tag == true
            val bgColor = if (primary) {
                getThemedColor(Theme.key_featuredStickers_addButton)
            } else {
                ColorUtils.setAlphaComponent(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2), 28)
            }
            val pressedColor = if (primary) {
                getThemedColor(Theme.key_featuredStickers_addButtonPressed)
            } else {
                getThemedColor(Theme.key_listSelector)
            }
            val textColor = if (primary) {
                getThemedColor(Theme.key_featuredStickers_buttonText)
            } else {
                getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
            }
            pill.background = Theme.createSimpleSelectorRoundRectDrawable(dp(18f), bgColor, pressedColor)
            pill.setTextColor(textColor)
            pill.compoundDrawablesRelative[0]?.colorFilter = PorterDuffColorFilter(textColor, PorterDuff.Mode.SRC_IN)
        }

        fun bind() {
            val isArtist = mode == Mode.ARTIST
            coverView.setRoundRadius(if (isArtist) dp(68f) else dp(12f))

            val title: String
            val sub: String?
            val meta: String?
            val thumb: String?
            if (isArtist) {
                val d = artistDetail
                title = d?.name ?: initialTitle
                sub = d?.subscriberCount
                meta = d?.description
                thumb = d?.largeThumbnailUrl ?: d?.thumbnailUrl ?: initialThumbnailUrl
            } else {
                val d = albumDetail
                title = d?.title ?: initialTitle
                sub = d?.subtitle ?: initialSubtitle
                meta = d?.secondSubtitle
                thumb = d?.largeThumbnailUrl ?: d?.thumbnailUrl ?: initialThumbnailUrl
            }

            titleView.text = title
            subtitleView.text = sub.orEmpty()
            subtitleView.visibility = if (!sub.isNullOrBlank()) VISIBLE else GONE
            metaView.text = meta.orEmpty()
            metaView.visibility = if (!meta.isNullOrBlank()) VISIBLE else GONE

            val placeholder = ColorDrawable(getThemedColor(Theme.key_windowBackgroundGray))
            if (!thumb.isNullOrBlank()) {
                coverView.setImage(ImageLocation.getForPath(thumb), "320_320", placeholder, title)
            } else {
                coverView.setImageDrawable(placeholder)
            }

            actionsRow.visibility = if (tracks.isNotEmpty()) VISIBLE else GONE
            playNextBtn.visibility = if (!isArtist && tracks.isNotEmpty()) VISIBLE else GONE
            val canSave = !isArtist && albumDetail?.isOwned == false && !albumDetail?.playlistId.isNullOrBlank() && YtMusicCredentialStore.hasCredentials(currentAccount)
            saveBtn.visibility = if (canSave) VISIBLE else GONE
            if (canSave) {
                savedState = albumDetail?.isSaved == true
                updateSaveBtnLabel()
            }

            titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText))
            subtitleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            metaView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            stylePill(playAllBtn)
            stylePill(shuffleBtn)
            stylePill(playNextBtn)
            stylePill(saveBtn)
        }

        private fun updateSaveBtnLabel() {
            saveBtn.text = LocaleController.getString(
                if (savedState) R.string.YtMusicRemoveFromLibrary else R.string.YtMusicSaveToLibrary,
            )
        }
    }
}
