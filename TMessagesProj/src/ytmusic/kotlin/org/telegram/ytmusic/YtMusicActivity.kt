package org.telegram.ytmusic

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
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
    private var homeJob: Job? = null
    private var homeMoreJob: Job? = null
    private var searchJob: Job? = null
    private var radioJob: Job? = null

    private lateinit var rootLayout: FrameLayout
    private lateinit var searchPromptBar: FrameLayout
    private lateinit var searchPromptPill: LinearLayout
    private lateinit var searchPromptIcon: ImageView
    private lateinit var searchPromptText: TextView

    private lateinit var filterBar: LinearLayout
    private val filterViews = ArrayList<TextView>(3)

    private lateinit var contentContainer: FrameLayout
    private lateinit var homePullRefreshLayout: YtPullToRefreshLayout
    private lateinit var homeListView: RecyclerListView
    private lateinit var homeLayoutManager: LinearLayoutManager
    private lateinit var homeAdapter: HomeAdapter

    private lateinit var searchListView: RecyclerListView
    private lateinit var searchLayoutManager: LinearLayoutManager
    private lateinit var searchAdapter: TracksAdapter

    private lateinit var stateLayout: LinearLayout
    private lateinit var stateTextView: TextView
    private lateinit var retryButton: TextView
    private lateinit var progressView: RadialProgressView
    private var fragmentContextView: FragmentContextView? = null
    private var searchItem: ActionBarMenuItem? = null
    private var settingsItem: ActionBarMenuItem? = null

    private var isSearchMode = false
    private var isLoadingHome = false
    private var isLoadingMoreHome = false
    private var homeMoreError = false
    private var consecutiveEmptyHomePages = 0
    private val homeShelves = ArrayList<YtShelf>()
    private var homeContinuationToken: String? = null
    private var homeErrorMessage: String? = null

    private var currentFilter = YtSearchFilter.ALL
    private var currentQuery = ""
    private var searchContinuationToken: String? = null
    private var isLoadingSearch = false
    private var isLoadingMoreSearch = false
    private var searchStatusMessage: String? = null
    private val tracks = ArrayList<YtTrack>()

    override fun onFragmentCreate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidReset)
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidReset)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged)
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
                } else if (id == 2) {
                    settingsItem?.let { showSettingsMenu(it) }
                }
            }
        })

        val menu = actionBar.createMenu()
        searchItem = menu.addItem(1, R.drawable.ic_ab_search)
            .setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    searchItem?.searchField?.hint = LocaleController.getString(R.string.YtMusicSearchHint)
                    settingsItem?.visibility = View.GONE
                    enterSearchMode()
                }

                override fun onSearchCollapse() {
                    settingsItem?.visibility = View.VISIBLE
                    exitSearchMode()
                }

                override fun onTextChanged(editText: EditText?) {
                    val q = editText?.text?.toString()?.trim().orEmpty()
                    if (q.isEmpty() && isSearchMode) {
                        searchJob?.cancel()
                        searchJob = null
                        isLoadingSearch = false
                        isLoadingMoreSearch = false
                        currentQuery = ""
                        searchContinuationToken = null
                        tracks.clear()
                        searchAdapter.notifyDataSetChanged()
                        searchStatusMessage = LocaleController.getString(R.string.YtMusicEmptyHint)
                        renderActiveMode()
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
        settingsItem = menu.addItem(2, R.drawable.ic_ab_other)

        rootLayout = FrameLayout(context)
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        fragmentView = rootLayout

        buildSearchPromptBar(context)
        rootLayout.addView(searchPromptBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52, Gravity.TOP))

        buildFilterBar(context)
        rootLayout.addView(filterBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52, Gravity.TOP))

        contentContainer = FrameLayout(context)
        rootLayout.addView(
            contentContainer,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.TOP, 0f, 52f, 0f, 0f),
        )

        homePullRefreshLayout = YtPullToRefreshLayout(context, resourceProvider).apply {
            onRefreshListener = {
                loadHomeFeed(forceRefresh = true, fromPullRefresh = true)
            }
        }
        homeListView = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).also {
                this@YtMusicActivity.homeLayoutManager = it
            }
            adapter = HomeAdapter(context).also {
                this@YtMusicActivity.homeAdapter = it
            }
            clipToPadding = false
            setPadding(0, dp(4f), 0, dp(16f))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || isLoadingMoreHome || homeMoreError || homeContinuationToken.isNullOrBlank()) return
                    val total = this@YtMusicActivity.homeLayoutManager.itemCount
                    val lastVisible = this@YtMusicActivity.homeLayoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 2) {
                        loadMoreHomeFeed()
                    }
                }
            })
        }
        homePullRefreshLayout.setContentView(homeListView)
        contentContainer.addView(
            homePullRefreshLayout,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()),
        )

        searchListView = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).also {
                this@YtMusicActivity.searchLayoutManager = it
            }
            adapter = TracksAdapter(context).also {
                this@YtMusicActivity.searchAdapter = it
            }
            setOnItemClickListener { _, position ->
                if (position in tracks.indices) {
                    YtMusicPlayback.playQueue(tracks, position, currentAccount) {
                        onPlaybackUpdated()
                    }
                }
            }
            setOnItemLongClickListener { view, position ->
                if (position in tracks.indices) {
                    YtMusicPlayback.showTrackMenu(
                        fragment = this@YtMusicActivity,
                        anchor = view,
                        scope = scope,
                        queue = tracks,
                        position = position,
                        currentAccount = currentAccount,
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
                    if (dy <= 0 || isLoadingMoreSearch || searchContinuationToken.isNullOrBlank()) return
                    val total = this@YtMusicActivity.searchLayoutManager.itemCount
                    val lastVisible = this@YtMusicActivity.searchLayoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 5) {
                        performSearch(currentQuery, reset = false)
                    }
                }
            })
        }
        contentContainer.addView(
            searchListView,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()),
        )

        stateLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        stateTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            gravity = Gravity.CENTER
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
                if (isSearchMode) {
                    if (currentQuery.isNotBlank()) {
                        performSearch(currentQuery, reset = true)
                    }
                } else {
                    loadHomeFeed(forceRefresh = true, fromPullRefresh = false)
                }
            }
        }
        stateLayout.addView(retryButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
        contentContainer.addView(
            stateLayout,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()),
        )

        progressView = RadialProgressView(context).apply {
            setSize(dp(32f))
            visibility = View.GONE
        }
        contentContainer.addView(
            progressView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER),
        )

        fragmentContextView = object : FragmentContextView(context, this, false, resourceProvider) {
            override fun setVisibility(visibility: Int) {
                super.setVisibility(visibility)
                updateContentTopMargin()
            }
        }.also { ctxView ->
            rootLayout.addView(
                ctxView,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 38f, Gravity.TOP, 0f, 52f, 0f, 0f),
            )
        }

        applyThemeColors()
        loadHomeFeed(forceRefresh = false, fromPullRefresh = false)
        renderActiveMode()
        return fragmentView
    }

    private fun buildSearchPromptBar(context: Context) {
        searchPromptBar = FrameLayout(context).apply {
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        }
        searchPromptPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(14f), 0)
            setOnClickListener {
                actionBar.openSearchField("", true)
            }
        }
        searchPromptIcon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_ab_search)
        }
        searchPromptPill.addView(searchPromptIcon, LayoutHelper.createLinear(20, 20, 0f, 0f, 10f, 0f))

        searchPromptText = TextView(context).apply {
            text = LocaleController.getString(R.string.YtMusicSearchHint)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        searchPromptPill.addView(searchPromptText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        searchPromptBar.addView(
            searchPromptPill,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.CENTER_VERTICAL),
        )
    }

    private fun buildFilterBar(context: Context) {
        filterBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            visibility = View.GONE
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
    }

    override fun onResume() {
        super.onResume()
        updateContentTopMargin()
    }

    private fun showSettingsMenu(anchor: View) {
        val options = ItemOptions.makeOptions(this, anchor)
        val autoplayOn = YtMusicSettings.isAutoplayEnabled()
        options.addChecked(autoplayOn, "Autoplay") {
            options.dismiss()
            YtMusicSettings.setAutoplayEnabled(!autoplayOn)
        }
        options.addGap()
        val currentQuality = YtMusicSettings.getAudioQuality()
        for (quality in YtAudioQuality.entries) {
            options.addChecked(quality == currentQuality, "Quality: ${quality.label}") {
                options.dismiss()
                YtMusicSettings.setAudioQuality(quality)
            }
        }
        options.show()
    }

    private fun updateContentTopMargin() {
        if (!::contentContainer.isInitialized) return
        val ctxVisible = fragmentContextView?.visibility == View.VISIBLE
        val desiredTopMargin = dp(52f) + if (ctxVisible) dp(38f) else 0
        val lp = contentContainer.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.topMargin != desiredTopMargin) {
            lp.topMargin = desiredTopMargin
            contentContainer.layoutParams = lp
        }
    }

    private fun onPlaybackUpdated() {
        updateContentTopMargin()
        if (::homeAdapter.isInitialized) {
            homeAdapter.notifyDataSetChanged()
        }
        if (::searchAdapter.isInitialized) {
            searchAdapter.notifyDataSetChanged()
        }
    }

    private fun enterSearchMode() {
        if (isSearchMode) return
        isSearchMode = true
        if (currentQuery.isEmpty() && tracks.isEmpty()) {
            searchStatusMessage = LocaleController.getString(R.string.YtMusicEmptyHint)
        }
        renderActiveMode()
    }

    private fun exitSearchMode() {
        if (!isSearchMode) return
        isSearchMode = false
        searchJob?.cancel()
        searchJob = null
        isLoadingSearch = false
        isLoadingMoreSearch = false
        currentQuery = ""
        searchContinuationToken = null
        tracks.clear()
        searchAdapter.notifyDataSetChanged()
        searchStatusMessage = null
        if (homeShelves.isEmpty() && !isLoadingHome) {
            loadHomeFeed(forceRefresh = false, fromPullRefresh = false)
        }
        renderActiveMode()
    }

    private fun loadHomeFeed(forceRefresh: Boolean, fromPullRefresh: Boolean) {
        if (!forceRefresh) {
            val cached = InnerTubeClient.getCachedHomeFeed()
            if (cached != null) {
                homeShelves.clear()
                homeShelves.addAll(cached.shelves)
                homeContinuationToken = cached.continuation
                homeMoreError = false
                consecutiveEmptyHomePages = 0
                homeErrorMessage = if (homeShelves.isEmpty()) LocaleController.getString(R.string.YtMusicLoadError) else null
                isLoadingHome = false
                if (::homeAdapter.isInitialized) {
                    homeAdapter.notifyDataSetChanged()
                }
                renderActiveMode()
                scheduleViewportFillCheck()
                return
            }
        }

        homeJob?.cancel()
        homeMoreJob?.cancel()
        homeMoreJob = null
        isLoadingMoreHome = false
        homeMoreError = false
        consecutiveEmptyHomePages = 0
        homeErrorMessage = null
        isLoadingHome = !fromPullRefresh || homeShelves.isEmpty()
        renderActiveMode()

        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val feed = withContext(Dispatchers.IO) {
                    InnerTubeClient.browseHome(continuation = null, forceRefresh = forceRefresh)
                }
                if (homeJob !== jobRef) return@launch
                homeShelves.clear()
                homeShelves.addAll(feed.shelves)
                homeContinuationToken = feed.continuation
                isLoadingHome = false
                homeErrorMessage = if (homeShelves.isEmpty()) LocaleController.getString(R.string.YtMusicLoadError) else null
                homePullRefreshLayout.setRefreshing(false)
                homeAdapter.notifyDataSetChanged()
                renderActiveMode()
                scheduleViewportFillCheck()
            } catch (e: CancellationException) {
                if (homeJob === jobRef) {
                    isLoadingHome = false
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity loadHomeFeed failed", e)
                if (homeJob === jobRef) {
                    isLoadingHome = false
                    homePullRefreshLayout.setRefreshing(false)
                    if (homeShelves.isEmpty()) {
                        homeErrorMessage = LocaleController.getString(R.string.YtMusicLoadError)
                    } else if (!isSearchMode) {
                        BulletinFactory.of(this@YtMusicActivity)
                            .createErrorBulletin(LocaleController.getString(R.string.YtMusicLoadError))
                            .show()
                    }
                    renderActiveMode()
                }
            }
        }
        homeJob = jobRef
        jobRef?.start()
    }

    private fun scheduleViewportFillCheck() {
        if (!::homeListView.isInitialized) return
        homeListView.post {
            maybeLoadMoreHomeToFillViewport()
        }
    }

    private fun maybeLoadMoreHomeToFillViewport() {
        if (!::homeListView.isInitialized || isSearchMode || isLoadingHome || isLoadingMoreHome || homeMoreError) {
            return
        }
        if (homeContinuationToken.isNullOrBlank() || consecutiveEmptyHomePages >= 2) {
            return
        }
        val canScrollDown = homeListView.canScrollVertically(1)
        val total = homeLayoutManager.itemCount
        val lastVisible = homeLayoutManager.findLastVisibleItemPosition()
        val nearEnd = total > 0 && lastVisible >= total - 2
        if (!canScrollDown || nearEnd) {
            loadMoreHomeFeed()
        }
    }

    private fun loadMoreHomeFeed() {
        val token = homeContinuationToken ?: return
        if (isLoadingMoreHome || token.isBlank()) return
        homeMoreError = false
        isLoadingMoreHome = true
        homeAdapter.notifyDataSetChanged()

        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val feed = withContext(Dispatchers.IO) {
                    InnerTubeClient.browseHome(continuation = token, forceRefresh = false)
                }
                if (homeMoreJob !== jobRef) return@launch
                val prevSize = homeShelves.size
                homeShelves.addAll(feed.shelves)
                if (homeShelves.size == prevSize) {
                    consecutiveEmptyHomePages++
                } else {
                    consecutiveEmptyHomePages = 0
                }
                val next = feed.continuation
                homeContinuationToken = if (next == token) null else next
                InnerTubeClient.updateHomeFeedCache(ArrayList(homeShelves), homeContinuationToken)
                isLoadingMoreHome = false
                homeMoreError = false
                homeAdapter.notifyDataSetChanged()
                scheduleViewportFillCheck()
            } catch (e: CancellationException) {
                if (homeMoreJob === jobRef) {
                    isLoadingMoreHome = false
                    homeAdapter.notifyDataSetChanged()
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity loadMoreHomeFeed failed", e)
                if (homeMoreJob === jobRef) {
                    isLoadingMoreHome = false
                    homeMoreError = true
                    homeAdapter.notifyDataSetChanged()
                }
            }
        }
        homeMoreJob = jobRef
        jobRef?.start()
    }

    private fun performSearch(query: String, reset: Boolean) {
        if (query.isBlank()) return
        if (reset) {
            searchJob?.cancel()
            isLoadingMoreSearch = false
            isLoadingSearch = true
            searchStatusMessage = null
            currentQuery = query
            searchContinuationToken = null
            tracks.clear()
            searchAdapter.notifyDataSetChanged()
            renderActiveMode()
        } else {
            if (isLoadingMoreSearch || searchContinuationToken.isNullOrBlank()) return
            isLoadingMoreSearch = true
        }

        val tokenToLoad = if (reset) null else searchContinuationToken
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
                searchContinuationToken = res.continuation
                isLoadingSearch = false
                isLoadingMoreSearch = false
                searchStatusMessage = if (tracks.isEmpty()) LocaleController.getString(R.string.YtMusicNoResults) else null
                searchAdapter.notifyDataSetChanged()
                renderActiveMode()
            } catch (e: CancellationException) {
                if (searchJob === jobRef) {
                    isLoadingSearch = false
                    isLoadingMoreSearch = false
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity search failed", e)
                if (searchJob === jobRef) {
                    isLoadingSearch = false
                    isLoadingMoreSearch = false
                    if (reset && tracks.isEmpty()) {
                        searchStatusMessage = LocaleController.getString(R.string.YtMusicLoadError)
                        renderActiveMode()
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

    private fun renderActiveMode() {
        if (!::progressView.isInitialized) return
        if (isSearchMode) {
            searchPromptBar.visibility = View.GONE
            filterBar.visibility = View.VISIBLE
            homePullRefreshLayout.visibility = View.GONE
            searchListView.visibility = if (tracks.isEmpty()) View.INVISIBLE else View.VISIBLE

            progressView.visibility = if (isLoadingSearch) View.VISIBLE else View.GONE
            val showEmptyOrError = !isLoadingSearch && tracks.isEmpty() && !searchStatusMessage.isNullOrBlank()
            stateLayout.visibility = if (showEmptyOrError) View.VISIBLE else View.GONE
            stateTextView.text = searchStatusMessage.orEmpty()
            retryButton.visibility = if (showEmptyOrError && currentQuery.isNotBlank() && searchStatusMessage == LocaleController.getString(R.string.YtMusicLoadError)) View.VISIBLE else View.GONE
        } else {
            searchPromptBar.visibility = View.VISIBLE
            filterBar.visibility = View.GONE
            searchListView.visibility = View.GONE
            homePullRefreshLayout.visibility = if (homeShelves.isEmpty()) View.INVISIBLE else View.VISIBLE

            progressView.visibility = if (isLoadingHome && homeShelves.isEmpty()) View.VISIBLE else View.GONE
            val showError = !isLoadingHome && homeShelves.isEmpty() && !homeErrorMessage.isNullOrBlank()
            stateLayout.visibility = if (showError) View.VISIBLE else View.GONE
            stateTextView.text = homeErrorMessage.orEmpty()
            retryButton.visibility = if (showError) View.VISIBLE else View.GONE
        }
        updateContentTopMargin()
    }

    private fun applyThemeColors() {
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        searchPromptBar.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        searchPromptPill.background = Theme.createSimpleSelectorRoundRectDrawable(
            dp(20f),
            getThemedColor(Theme.key_windowBackgroundGray),
            getThemedColor(Theme.key_listSelector),
        )
        searchPromptIcon.colorFilter = PorterDuffColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.SRC_IN)
        searchPromptText.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))

        filterBar.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        updateFilterChips()

        stateTextView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
        retryButton.background = Theme.createSimpleSelectorRoundRectDrawable(
            dp(18f),
            getThemedColor(Theme.key_featuredStickers_addButton),
            getThemedColor(Theme.key_featuredStickers_addButtonPressed),
        )
        retryButton.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText))
        progressView.setProgressColor(getThemedColor(Theme.key_progressCircle))
        homePullRefreshLayout.updateColors()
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

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.messagePlayingDidStart ||
            id == NotificationCenter.messagePlayingPlayStateChanged ||
            id == NotificationCenter.messagePlayingDidReset
        ) {
            onPlaybackUpdated()
        } else if (id == NotificationCenter.proxySettingsChanged) {
            InnerTubeClient.clearCaches()
            if (!isSearchMode) {
                loadHomeFeed(forceRefresh = true, fromPullRefresh = false)
            }
        }
    }

    override fun getThemeDescriptions(): ArrayList<ThemeDescription> {
        val list = ArrayList<ThemeDescription>()
        val delegate = ThemeDescription.ThemeDescriptionDelegate {
            applyThemeColors()
            if (::homeAdapter.isInitialized) {
                homeAdapter.notifyDataSetChanged()
            }
            if (::searchAdapter.isInitialized) {
                searchAdapter.notifyDataSetChanged()
            }
        }
        list.add(ThemeDescription(rootLayout, ThemeDescription.FLAG_BACKGROUND, null, null, null, delegate, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(filterBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR, null, null, null, null, Theme.key_actionBarDefaultIcon))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR, null, null, null, null, Theme.key_actionBarDefaultTitle))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR, null, null, null, null, Theme.key_actionBarDefaultSelector))
        list.add(ThemeDescription(searchListView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteBlackText))
        list.add(ThemeDescription(searchListView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteGrayText2))
        list.add(ThemeDescription(searchListView, 0, arrayOf(YtMusicTrackCell::class.java), null, null, null, Theme.key_windowBackgroundWhiteBlueText))
        return list
    }

    private inner class HomeAdapter(private val context: Context) : RecyclerListView.SelectionAdapter() {

        private val TYPE_SHELF = 0
        private val TYPE_LOADING_FOOTER = 1
        private val TYPE_RETRY_FOOTER = 2

        private val hasFooter: Boolean
            get() = isLoadingMoreHome || (homeMoreError && !homeContinuationToken.isNullOrBlank())

        override fun getItemCount(): Int = homeShelves.size + if (hasFooter) 1 else 0

        override fun getItemViewType(position: Int): Int = when {
            position < homeShelves.size -> TYPE_SHELF
            isLoadingMoreHome -> TYPE_LOADING_FOOTER
            else -> TYPE_RETRY_FOOTER
        }

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = false

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == TYPE_LOADING_FOOTER) {
                val footer = FrameLayout(context).apply {
                    setPadding(0, dp(14f), 0, dp(14f))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    addView(
                        RadialProgressView(context).apply {
                            setSize(dp(24f))
                            setProgressColor(getThemedColor(Theme.key_progressCircle))
                        },
                        LayoutHelper.createFrame(24, 24, Gravity.CENTER),
                    )
                }
                return RecyclerListView.Holder(footer)
            }
            if (viewType == TYPE_RETRY_FOOTER) {
                val footer = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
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
                            setOnClickListener {
                                loadMoreHomeFeed()
                            }
                        },
                        LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT),
                    )
                }
                return RecyclerListView.Holder(footer)
            }
            val cell = YtMusicShelfCell(context, resourceProvider).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                onItemClick = { shelf, item, _ ->
                    YtMusicPlayback.openItem(this@YtMusicActivity, shelf, item, currentAccount) {
                        onPlaybackUpdated()
                    }
                }
                onItemLongClick = { shelf, item, _, anchor ->
                    if (item is YtItem.Song) {
                        val queue = shelf.items.filterIsInstance<YtItem.Song>().map { it.toYtTrack() }
                        val idx = queue.indexOfFirst { it.videoId == item.videoId }
                        if (idx >= 0) {
                            YtMusicPlayback.showTrackMenu(
                                fragment = this@YtMusicActivity,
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
            return RecyclerListView.Holder(cell)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (getItemViewType(position) != TYPE_SHELF) return
            val shelf = homeShelves.getOrNull(position) ?: return
            val playingTrack = YtMusicMessageFactory.getTrack(MediaController.getInstance().playingMessageObject)
            (holder.itemView as YtMusicShelfCell).bind(shelf, playingTrack?.videoId)
        }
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
                    YtMusicPlayback.showTrackMenu(
                        fragment = this@YtMusicActivity,
                        anchor = v,
                        scope = scope,
                        queue = tracks,
                        position = adapterPos,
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
}
