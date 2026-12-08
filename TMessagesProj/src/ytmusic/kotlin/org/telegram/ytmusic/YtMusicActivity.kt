package org.telegram.ytmusic

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.ColorDrawable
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
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeDescription
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.FragmentContextView
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.RecyclerListView

internal class YtMusicActivity : BaseFragment(), NotificationCenter.NotificationCenterDelegate {

    private var scope: CoroutineScope? = null
    private var homeJob: Job? = null
    private var homeMoreJob: Job? = null
    private var searchJob: Job? = null
    private var suggestionsJob: Job? = null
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

    private lateinit var suggestionsListView: RecyclerListView
    private lateinit var suggestionsAdapter: SuggestionsAdapter

    private lateinit var stateLayout: LinearLayout
    private lateinit var stateTextView: TextView
    private lateinit var retryButton: TextView
    private lateinit var progressView: RadialProgressView
    private var fragmentContextView: FragmentContextView? = null
    private var searchItem: ActionBarMenuItem? = null
    private var settingsItem: ActionBarMenuItem? = null

    private var isSearchMode = false
    private var isLibraryTab = false
    private var activeLibraryTab = YtLibraryTab.LIKED_SONGS
    private lateinit var homeTabContainer: LinearLayout
    private lateinit var libraryNavBar: android.widget.HorizontalScrollView
    private val libraryChipViews = ArrayList<Pair<TextView, YtLibraryTab?>>()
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
    private var searchMoreError = false
    private var consecutiveEmptySearchPages = 0
    private var searchStatusMessage: String? = null
    private val tracks = ArrayList<YtTrack>()

    private val searchSourceId: String
        get() = "search:${currentFilter.name}:$currentQuery"

    private val suggestions = ArrayList<YtSearchSuggestion>()
    private var showingHistory = false
    private var pendingSuggestionsQuery = ""
    private var suppressSuggestionsOnTextChange = false
    private var searchFieldFocusWired = false

    private val credsListener = Runnable {
        AndroidUtilities.runOnUIThread {
            if (!isSearchMode && ::homeListView.isInitialized) {
                loadHomeFeed(forceRefresh = true, fromPullRefresh = false)
            }
        }
    }

    override fun onFragmentCreate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        YtMusicCredentialStore.addChangeListener(credsListener)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.messagePlayingDidReset)
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        YtMusicCredentialStore.removeChangeListener(credsListener)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidStart)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.messagePlayingDidReset)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged)
        scope?.cancel()
        scope = null
        super.onFragmentDestroy()
    }

    override fun createView(context: Context): View {
        searchFieldFocusWired = false
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setTitle(LocaleController.getString(R.string.YtMusic))
        actionBar.setAllowOverlayTitle(true)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) {
                    finishFragment()
                } else if (id == 2) {
                    presentFragment(YtMusicSettingsActivity())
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
                    wireSearchFieldFocus()
                    enterSearchMode()
                    val q = searchItem?.searchField?.text?.toString()?.trim().orEmpty()
                    if (q.isEmpty()) {
                        showSearchHistory()
                    } else {
                        requestSuggestions(q)
                    }
                }

                override fun onSearchCollapse() {
                    settingsItem?.visibility = View.VISIBLE
                    hideSuggestions()
                    exitSearchMode()
                }

                override fun onTextChanged(editText: EditText?) {
                    if (suppressSuggestionsOnTextChange) return
                    val q = editText?.text?.toString()?.trim().orEmpty()
                    suggestionsJob?.cancel()
                    suggestionsJob = null
                    pendingSuggestionsQuery = q
                    if (q.isEmpty()) {
                        if (isSearchMode) {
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
                            if (editText?.hasFocus() == true) {
                                showSearchHistory()
                            } else {
                                hideSuggestions()
                            }
                        }
                    } else if (isSearchMode && editText?.hasFocus() == true) {
                        requestSuggestions(q)
                    }
                }

                override fun onSearchPressed(editText: EditText?) {
                    val q = editText?.text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) {
                        suggestionsJob?.cancel()
                        suggestionsJob = null
                        hideSuggestions()
                        AndroidUtilities.hideKeyboard(editText)
                        YtMusicSearchHistory.addQuery(currentAccount, q)
                        performSearch(q, reset = true)
                    }
                }
            })
        searchItem?.setSearchFieldHint(LocaleController.getString(R.string.YtMusicSearchHint))
        settingsItem = menu.addItem(2, R.drawable.msg_settings)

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

        homeTabContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        buildLibraryNavBar(context)
        homeTabContainer.addView(
            libraryNavBar,
            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40),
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
            setPadding(0, 0, 0, dp(16f))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || isLoadingMoreHome || homeMoreError || homeContinuationToken.isNullOrBlank()) return
                    val total = this@YtMusicActivity.homeLayoutManager.itemCount
                    val lastVisible = this@YtMusicActivity.homeLayoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 3) {
                        if (recyclerView.isComputingLayout) {
                            recyclerView.post {
                                if (::homeListView.isInitialized && homeListView.isAttachedToWindow && fragmentView != null) {
                                    loadMoreHomeFeed()
                                }
                            }
                        } else {
                            loadMoreHomeFeed()
                        }
                    }
                }
            })
        }
        homePullRefreshLayout.setContentView(homeListView)
        homeTabContainer.addView(
            homePullRefreshLayout,
            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f),
        )
        contentContainer.addView(
            homeTabContainer,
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
                    YtMusicPlayback.playQueue(tracks, position, currentAccount, sourceId = searchSourceId) {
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
                    if (dy <= 0 || isLoadingMoreSearch || searchMoreError || searchContinuationToken.isNullOrBlank()) return
                    val total = this@YtMusicActivity.searchLayoutManager.itemCount
                    val lastVisible = this@YtMusicActivity.searchLayoutManager.findLastVisibleItemPosition()
                    if (total > 0 && lastVisible >= total - 3) {
                        if (recyclerView.isComputingLayout) {
                            recyclerView.post {
                                if (::searchListView.isInitialized && searchListView.isAttachedToWindow && fragmentView != null) {
                                    performSearch(currentQuery, reset = false)
                                }
                            }
                        } else {
                            performSearch(currentQuery, reset = false)
                        }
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

        suggestionsListView = RecyclerListView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            adapter = SuggestionsAdapter(context).also {
                this@YtMusicActivity.suggestionsAdapter = it
            }
            isClickable = true
            visibility = View.GONE
            setOnItemClickListener { _, position ->
                handleSuggestionClick(position)
            }
            setOnItemLongClickListener { _, position ->
                handleSuggestionLongClick(position)
            }
        }
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val swipeFlags = if (showingHistory && viewHolder.itemViewType == suggestionsAdapter.TYPE_QUERY) {
                    ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                } else {
                    0
                }
                return makeMovementFlags(0, swipeFlags)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                deleteHistoryAtAdapterPos(viewHolder.adapterPosition)
            }
        }).attachToRecyclerView(suggestionsListView)
        contentContainer.addView(
            suggestionsListView,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()),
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

    private fun buildLibraryNavBar(context: Context) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
        }
        libraryChipViews.clear()
        val entries: List<Pair<String, YtLibraryTab?>> = listOf(
            LocaleController.getString(R.string.YtMusicHome) to null,
            LocaleController.getString(R.string.YtMusicLikedSongs) to YtLibraryTab.LIKED_SONGS,
            LocaleController.getString(R.string.YtMusicPlaylists) to YtLibraryTab.PLAYLISTS,
            LocaleController.getString(R.string.YtMusicAlbums) to YtLibraryTab.ALBUMS,
            LocaleController.getString(R.string.YtMusicArtists) to YtLibraryTab.ARTISTS,
            LocaleController.getString(R.string.YtMusicHistory) to YtLibraryTab.HISTORY,
        )
        for ((label, tab) in entries) {
            val chip = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                setOnClickListener {
                    if (tab == null) {
                        if (isLibraryTab) {
                            isLibraryTab = false
                            homeShelves.clear()
                            if (::homeAdapter.isInitialized) homeAdapter.notifyDataSetChanged()
                            updateLibraryChipsStyle()
                            loadHomeFeed(forceRefresh = false, fromPullRefresh = false)
                        }
                    } else {
                        if (!isLibraryTab || activeLibraryTab != tab) {
                            isLibraryTab = true
                            activeLibraryTab = tab
                            homeShelves.clear()
                            if (::homeAdapter.isInitialized) homeAdapter.notifyDataSetChanged()
                            updateLibraryChipsStyle()
                            loadHomeFeed(forceRefresh = false, fromPullRefresh = false)
                        }
                    }
                }
            }
            libraryChipViews.add(chip to tab)
            row.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32, 0f, 0f, 8f, 0f))
        }
        libraryNavBar = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT.toFloat()))
        }
        updateLibraryChipsStyle()
    }

    private fun updateLibraryChipsStyle() {
        for ((chip, tab) in libraryChipViews) {
            val selected = if (tab == null) !isLibraryTab else (isLibraryTab && activeLibraryTab == tab)
            val bgColor = if (selected) {
                getThemedColor(Theme.key_featuredStickers_addButton)
            } else {
                getThemedColor(Theme.key_windowBackgroundGray)
            }
            val textColor = if (selected) {
                getThemedColor(Theme.key_featuredStickers_buttonText)
            } else {
                getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
            }
            chip.background = Theme.createSimpleSelectorRoundRectDrawable(
                dp(16f),
                bgColor,
                getThemedColor(Theme.key_listSelector),
            )
            chip.setTextColor(textColor)
        }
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

    private fun wireSearchFieldFocus() {
        val field = searchItem?.searchField ?: return
        if (searchFieldFocusWired) return
        searchFieldFocusWired = true
        field.setOnFocusChangeListener { _, hasFocus ->
            if (!isSearchMode) {
                hideSuggestions()
                return@setOnFocusChangeListener
            }
            if (hasFocus) {
                val q = field.text?.toString()?.trim().orEmpty()
                if (q.isEmpty()) {
                    showSearchHistory()
                } else {
                    requestSuggestions(q)
                }
            } else {
                hideSuggestions()
            }
        }
    }

    private fun showSearchHistory() {
        if (!isSearchMode || !::suggestionsListView.isInitialized) return
        pendingSuggestionsQuery = ""
        if (YtMusicCredentialStore.hasCredentials(currentAccount)) {
            scope?.launch {
                val serverHistory = try {
                    withContext(Dispatchers.IO) {
                        InnerTubeClient.getSearchSuggestions("")
                    }
                } catch (_: Exception) {
                    emptyList()
                }
                val liveQuery = searchItem?.searchField?.text?.toString()?.trim().orEmpty()
                if (!isSearchMode || liveQuery.isNotEmpty() || pendingSuggestionsQuery.isNotEmpty()) return@launch
                suggestions.clear()
                if (serverHistory.isNotEmpty()) {
                    suggestions.addAll(serverHistory)
                } else {
                    for (q in YtMusicSearchHistory.getHistory(currentAccount)) {
                        suggestions.add(YtSearchSuggestion.Query(text = q, query = q, isHistory = true))
                    }
                }
                showingHistory = true
                suggestionsAdapter.notifyDataSetChanged()
                suggestionsListView.visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
            }
            return
        }
        val history = YtMusicSearchHistory.getHistory(currentAccount)
        suggestions.clear()
        for (q in history) {
            suggestions.add(YtSearchSuggestion.Query(text = q, query = q, isHistory = true))
        }
        showingHistory = true
        suggestionsAdapter.notifyDataSetChanged()
        suggestionsListView.visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun requestSuggestions(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || !isSearchMode) {
            hideSuggestions()
            return
        }
        pendingSuggestionsQuery = trimmed
        val cached = InnerTubeClient.getCachedSearchSuggestions(trimmed)
        if (cached != null) {
            suggestions.clear()
            suggestions.addAll(cached)
            showingHistory = false
            suggestionsAdapter.notifyDataSetChanged()
            suggestionsListView.visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
            return
        }
        suggestionsJob?.cancel()
        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                delay(250L)
                if (!isActive || suggestionsJob !== jobRef || pendingSuggestionsQuery != trimmed) return@launch
                val res = withContext(Dispatchers.IO) {
                    InnerTubeClient.getSearchSuggestions(trimmed)
                }
                if (suggestionsJob !== jobRef || pendingSuggestionsQuery != trimmed || !isSearchMode || searchItem?.searchField?.hasFocus() != true) {
                    return@launch
                }
                suggestions.clear()
                suggestions.addAll(res)
                showingHistory = false
                suggestionsAdapter.notifyDataSetChanged()
                suggestionsListView.visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity getSearchSuggestions failed", e)
            }
        }
        suggestionsJob = jobRef
        jobRef?.start()
    }

    private fun hideSuggestions() {
        suggestionsJob?.cancel()
        suggestionsJob = null
        if (::suggestionsListView.isInitialized) {
            suggestionsListView.visibility = View.GONE
        }
    }

    private fun fillSearchQuery(query: String, submit: Boolean) {
        val field = searchItem?.searchField ?: return
        if (submit) {
            suppressSuggestionsOnTextChange = true
            field.setText(query)
            field.setSelection(query.length)
            suppressSuggestionsOnTextChange = false
            hideSuggestions()
            AndroidUtilities.hideKeyboard(field)
            YtMusicSearchHistory.addQuery(currentAccount, query)
            performSearch(query, reset = true)
        } else {
            field.setText(query)
            field.setSelection(query.length)
        }
    }

    private fun handleSuggestionClick(position: Int) {
        val offset = if (showingHistory && suggestions.isNotEmpty()) 1 else 0
        val idx = position - offset
        val item = suggestions.getOrNull(idx) ?: return
        when (item) {
            is YtSearchSuggestion.Query -> fillSearchQuery(item.query, submit = true)
            is YtSearchSuggestion.DirectItem -> {
                hideSuggestions()
                AndroidUtilities.hideKeyboard(searchItem?.searchField)
                YtMusicPlayback.openItem(
                    fragment = this,
                    shelf = YtShelf("", null, listOf(item.item)),
                    item = item.item,
                    currentAccount = currentAccount,
                ) {
                    onPlaybackUpdated()
                }
            }
        }
    }

    private fun handleSuggestionLongClick(position: Int): Boolean {
        return deleteHistoryAtAdapterPos(position)
    }

    private fun deleteHistoryAtAdapterPos(position: Int): Boolean {
        if (!showingHistory || suggestions.isEmpty()) return false
        val idx = position - 1
        val item = suggestions.getOrNull(idx) as? YtSearchSuggestion.Query ?: return false
        YtMusicSearchHistory.removeQuery(currentAccount, item.query)
        showSearchHistory()
        return true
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
        if (isLibraryTab && !YtMusicCredentialStore.hasCredentials(currentAccount)) {
            isLibraryTab = false
            updateLibraryChipsStyle()
        }
        if (!forceRefresh && !isLibraryTab) {
            val cached = InnerTubeClient.getCachedHomeFeed()
            if (cached != null) {
                homeShelves.clear()
                homeShelves.addAll(cached.shelves)
                homeContinuationToken = cached.continuation
                homeMoreError = false
                consecutiveEmptyHomePages = 0
                homeErrorMessage = null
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

        val loadLibrary = isLibraryTab
        val libBrowseId = activeLibraryTab.browseId
        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val feed = withContext(Dispatchers.IO) {
                    if (loadLibrary) {
                        InnerTubeClient.browseLibrary(libBrowseId, continuation = null, forceRefresh = forceRefresh)
                    } else {
                        InnerTubeClient.browseHome(continuation = null, forceRefresh = forceRefresh)
                    }
                }
                if (homeJob !== jobRef || isLibraryTab != loadLibrary || (loadLibrary && activeLibraryTab.browseId != libBrowseId)) {
                    return@launch
                }
                homeShelves.clear()
                homeShelves.addAll(feed.shelves)
                homeContinuationToken = feed.continuation
                isLoadingHome = false
                homeErrorMessage = null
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
        if (::homeListView.isInitialized && homeListView.isComputingLayout) {
            homeListView.post {
                if (::homeListView.isInitialized && homeListView.isAttachedToWindow && fragmentView != null) {
                    loadMoreHomeFeed()
                }
            }
            return
        }
        homeMoreError = false
        isLoadingMoreHome = true
        if (::homeAdapter.isInitialized) {
            homeAdapter.notifyDataSetChanged()
        }

        var jobRef: Job? = null
        jobRef = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                val feed = withContext(Dispatchers.IO) {
                    if (isLibraryTab && YtMusicCredentialStore.hasCredentials(currentAccount)) {
                        InnerTubeClient.browseLibrary(activeLibraryTab.browseId, continuation = token, forceRefresh = false)
                    } else {
                        InnerTubeClient.browseHome(continuation = token, forceRefresh = false)
                    }
                }
                if (homeMoreJob !== jobRef) return@launch
                val prevSize = homeShelves.size
                homeShelves.addAll(feed.shelves)
                val insertedCount = homeShelves.size - prevSize
                if (insertedCount == 0) {
                    consecutiveEmptyHomePages++
                } else {
                    consecutiveEmptyHomePages = 0
                }
                val next = feed.continuation
                homeContinuationToken = if (next == token) null else next
                if (!isLibraryTab) {
                    InnerTubeClient.updateHomeFeedCache(ArrayList(homeShelves), homeContinuationToken)
                }
                isLoadingMoreHome = false
                homeMoreError = false
                if (::homeAdapter.isInitialized) {
                    if (insertedCount > 0 && ::homeListView.isInitialized && !homeListView.isComputingLayout) {
                        homeAdapter.notifyItemRemoved(prevSize)
                        homeAdapter.notifyItemRangeInserted(prevSize, insertedCount)
                    } else {
                        homeAdapter.notifyDataSetChanged()
                    }
                }
                scheduleViewportFillCheck()
            } catch (e: CancellationException) {
                if (homeMoreJob === jobRef) {
                    isLoadingMoreHome = false
                    if (::homeAdapter.isInitialized) {
                        homeAdapter.notifyDataSetChanged()
                    }
                }
                throw e
            } catch (e: Exception) {
                FileLog.e("YtMusicActivity loadMoreHomeFeed failed", e)
                if (homeMoreJob === jobRef) {
                    isLoadingMoreHome = false
                    homeMoreError = true
                    if (::homeAdapter.isInitialized) {
                        homeAdapter.notifyDataSetChanged()
                    }
                }
            }
        }
        homeMoreJob = jobRef
        jobRef?.start()
    }

    private fun scheduleSearchViewportFillCheck() {
        if (!::searchListView.isInitialized) return
        searchListView.post {
            maybeLoadMoreSearchToFillViewport()
        }
    }

    private fun maybeLoadMoreSearchToFillViewport() {
        if (!::searchListView.isInitialized || !isSearchMode || isLoadingSearch || isLoadingMoreSearch || searchMoreError) {
            return
        }
        if (searchContinuationToken.isNullOrBlank() || consecutiveEmptySearchPages >= 2) {
            return
        }
        val canScrollDown = searchListView.canScrollVertically(1)
        val total = searchLayoutManager.itemCount
        val lastVisible = searchLayoutManager.findLastVisibleItemPosition()
        val nearEnd = total > 0 && lastVisible >= total - 3
        if (!canScrollDown || nearEnd) {
            performSearch(currentQuery, reset = false)
        }
    }

    private fun performSearch(query: String, reset: Boolean) {
        if (query.isBlank()) return
        if (reset) {
            searchJob?.cancel()
            isLoadingMoreSearch = false
            searchMoreError = false
            consecutiveEmptySearchPages = 0
            isLoadingSearch = true
            searchStatusMessage = null
            currentQuery = query
            searchContinuationToken = null
            tracks.clear()
            searchAdapter.notifyDataSetChanged()
            renderActiveMode()
        } else {
            if (isLoadingMoreSearch || searchContinuationToken.isNullOrBlank()) return
            if (::searchListView.isInitialized && searchListView.isComputingLayout) {
                searchListView.post {
                    if (::searchListView.isInitialized && searchListView.isAttachedToWindow && fragmentView != null) {
                        performSearch(query, reset = false)
                    }
                }
                return
            }
            searchMoreError = false
            isLoadingMoreSearch = true
            if (::searchAdapter.isInitialized) {
                searchAdapter.notifyDataSetChanged()
            }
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
                val prevSize = tracks.size
                val existingIds = tracks.mapTo(HashSet()) { it.videoId }
                val newTracks = res.tracks.filter { existingIds.add(it.videoId) }
                tracks.addAll(newTracks)
                val insertedCount = tracks.size - prevSize
                if (!reset) {
                    if (insertedCount == 0) {
                        consecutiveEmptySearchPages++
                    } else {
                        consecutiveEmptySearchPages = 0
                    }
                }
                val next = res.continuation
                searchContinuationToken = if (next == tokenToLoad) null else next
                isLoadingSearch = false
                isLoadingMoreSearch = false
                searchMoreError = false
                searchStatusMessage = if (tracks.isEmpty()) LocaleController.getString(R.string.YtMusicNoResults) else null
                if (reset) {
                    searchAdapter.notifyDataSetChanged()
                    renderActiveMode()
                } else {
                    if (::searchAdapter.isInitialized) {
                        if (insertedCount > 0 && ::searchListView.isInitialized && !searchListView.isComputingLayout) {
                            searchAdapter.notifyItemRemoved(prevSize)
                            searchAdapter.notifyItemRangeInserted(prevSize, insertedCount)
                        } else {
                            searchAdapter.notifyDataSetChanged()
                        }
                    }
                    if (newTracks.isNotEmpty()) {
                        YtMusicPlayback.appendNewTracksToActiveQueue(searchSourceId, newTracks, currentAccount)
                    }
                }
                scheduleSearchViewportFillCheck()
            } catch (e: CancellationException) {
                if (searchJob === jobRef) {
                    isLoadingSearch = false
                    isLoadingMoreSearch = false
                    if (!reset && ::searchAdapter.isInitialized) {
                        searchAdapter.notifyDataSetChanged()
                    }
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
                        searchMoreError = true
                        if (::searchAdapter.isInitialized) {
                            searchAdapter.notifyDataSetChanged()
                        }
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
            if (::homeTabContainer.isInitialized) homeTabContainer.visibility = View.GONE
            if (::libraryNavBar.isInitialized) libraryNavBar.visibility = View.GONE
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
            if (::homeTabContainer.isInitialized) homeTabContainer.visibility = View.VISIBLE
            if (::libraryNavBar.isInitialized) {
                val loggedIn = YtMusicCredentialStore.hasCredentials(currentAccount)
                libraryNavBar.visibility = if (loggedIn) View.VISIBLE else View.GONE
                if (!loggedIn && isLibraryTab) {
                    isLibraryTab = false
                }
                updateLibraryChipsStyle()
            }
            filterBar.visibility = View.GONE
            searchListView.visibility = View.GONE
            homePullRefreshLayout.visibility = if (homeShelves.isEmpty()) View.INVISIBLE else View.VISIBLE

            progressView.visibility = if (isLoadingHome && homeShelves.isEmpty()) View.VISIBLE else View.GONE
            val showError = !isLoadingHome && homeShelves.isEmpty() && !homeErrorMessage.isNullOrBlank()
            val showEmpty = !isLoadingHome && homeShelves.isEmpty() && homeErrorMessage.isNullOrBlank()
            stateLayout.visibility = if (showError || showEmpty) View.VISIBLE else View.GONE
            stateTextView.text = if (showError) {
                homeErrorMessage.orEmpty()
            } else if (showEmpty) {
                LocaleController.getString(R.string.YtMusicEmptyLibrary)
            } else {
                ""
            }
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
        if (::suggestionsListView.isInitialized) {
            suggestionsListView.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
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
            } else if (::suggestionsListView.isInitialized && suggestionsListView.visibility == View.VISIBLE && !showingHistory && pendingSuggestionsQuery.isNotBlank()) {
                requestSuggestions(pendingSuggestionsQuery)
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
            if (::suggestionsAdapter.isInitialized) {
                suggestionsAdapter.notifyDataSetChanged()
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

    private fun createLoadingFooterView(context: Context): View = FrameLayout(context).apply {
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

    private fun createRetryFooterView(context: Context, onRetry: () -> Unit): View = LinearLayout(context).apply {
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
                setOnClickListener { onRetry() }
            },
            LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT),
        )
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
                return RecyclerListView.Holder(createLoadingFooterView(context))
            }
            if (viewType == TYPE_RETRY_FOOTER) {
                return RecyclerListView.Holder(createRetryFooterView(context) { loadMoreHomeFeed() })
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

        private val TYPE_TRACK = 0
        private val TYPE_LOADING_FOOTER = 1
        private val TYPE_RETRY_FOOTER = 2

        private val hasFooter: Boolean
            get() = isLoadingMoreSearch || (searchMoreError && !searchContinuationToken.isNullOrBlank())

        override fun getItemCount(): Int = tracks.size + if (hasFooter) 1 else 0

        override fun getItemViewType(position: Int): Int = when {
            position < tracks.size -> TYPE_TRACK
            isLoadingMoreSearch -> TYPE_LOADING_FOOTER
            else -> TYPE_RETRY_FOOTER
        }

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = holder.itemViewType == TYPE_TRACK

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == TYPE_LOADING_FOOTER) {
                return RecyclerListView.Holder(createLoadingFooterView(context))
            }
            if (viewType == TYPE_RETRY_FOOTER) {
                return RecyclerListView.Holder(createRetryFooterView(context) {
                    performSearch(currentQuery, reset = false)
                })
            }
            val cell = YtMusicTrackCell(context, resourceProvider)
            cell.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return RecyclerListView.Holder(cell)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (getItemViewType(position) != TYPE_TRACK) return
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

    private inner class SuggestionsAdapter(private val context: Context) : RecyclerListView.SelectionAdapter() {

        val TYPE_HEADER = 0
        val TYPE_QUERY = 1
        val TYPE_DIRECT = 2

        private val hasHeader: Boolean
            get() = showingHistory && suggestions.isNotEmpty()

        override fun getItemCount(): Int = suggestions.size + if (hasHeader) 1 else 0

        override fun getItemViewType(position: Int): Int {
            if (hasHeader && position == 0) return TYPE_HEADER
            val item = suggestions[position - if (hasHeader) 1 else 0]
            return if (item is YtSearchSuggestion.Query) TYPE_QUERY else TYPE_DIRECT
        }

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = holder.itemViewType != TYPE_HEADER

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = when (viewType) {
                TYPE_HEADER -> HistoryHeaderRow(context)
                TYPE_QUERY -> QuerySuggestionRow(context)
                else -> DirectItemSuggestionRow(context)
            }
            view.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (hasHeader && position == 0) {
                (holder.itemView as HistoryHeaderRow).bind()
                return
            }
            val item = suggestions[position - if (hasHeader) 1 else 0]
            when (item) {
                is YtSearchSuggestion.Query -> (holder.itemView as QuerySuggestionRow).bind(item)
                is YtSearchSuggestion.DirectItem -> (holder.itemView as DirectItemSuggestionRow).bind(item.item)
            }
        }
    }

    private inner class HistoryHeaderRow(context: Context) : FrameLayout(context) {
        private val titleView = TextView(context).apply {
            text = "Recent searches"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = AndroidUtilities.bold()
        }
        private val clearBtn = TextView(context).apply {
            text = LocaleController.getString(R.string.Clear)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setOnClickListener {
                YtMusicSearchHistory.clearHistory(currentAccount)
                suggestions.clear()
                suggestionsAdapter.notifyDataSetChanged()
                hideSuggestions()
            }
        }

        init {
            setPadding(dp(16f), dp(8f), dp(8f), dp(4f))
            addView(titleView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
            addView(clearBtn, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        }

        fun bind() {
            titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            clearBtn.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText))
            clearBtn.background = Theme.createRadSelectorDrawable(getThemedColor(Theme.key_listSelector), dp(8f), dp(8f))
        }
    }

    private inner class QuerySuggestionRow(context: Context) : FrameLayout(context) {
        private val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
        }
        private val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val fillArrowBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.menu_browser_arrowup)
        }

        init {
            addView(iconView, LayoutHelper.createFrame(24, 24f, Gravity.START or Gravity.CENTER_VERTICAL, 16f, 0f, 0f, 0f))
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER_VERTICAL, 56f, 0f, 52f, 0f))
            addView(fillArrowBtn, LayoutHelper.createFrame(40, 40f, Gravity.END or Gravity.CENTER_VERTICAL, 0f, 0f, 6f, 0f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(48f), MeasureSpec.EXACTLY),
            )
        }

        fun bind(item: YtSearchSuggestion.Query) {
            background = Theme.getSelectorDrawable(false)
            iconView.setImageResource(if (item.isHistory) R.drawable.msg_recent else R.drawable.ic_ab_search)
            val iconColor = getThemedColor(Theme.key_windowBackgroundWhiteGrayIcon)
            iconView.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
            fillArrowBtn.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
            fillArrowBtn.background = Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP)
            fillArrowBtn.setOnClickListener {
                fillSearchQuery(item.query, submit = false)
            }
            textView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText))
            textView.text = item.text
        }
    }

    private inner class DirectItemSuggestionRow(context: Context) : FrameLayout(context) {
        private val coverView = BackupImageView(context)
        private val titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            typeface = AndroidUtilities.bold()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val subtitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            addView(coverView, LayoutHelper.createFrame(42, 42f, Gravity.START or Gravity.CENTER_VERTICAL, 14f, 0f, 0f, 0f))
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
                addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 2f, 0f, 0f))
            }
            addView(textCol, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER_VERTICAL, 68f, 0f, 16f, 0f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(58f), MeasureSpec.EXACTLY),
            )
        }

        fun bind(item: YtItem) {
            background = Theme.getSelectorDrawable(false)
            coverView.setRoundRadius(if (item is YtItem.Artist) dp(21f) else dp(6f))
            val placeholder = ColorDrawable(getThemedColor(Theme.key_windowBackgroundGray))
            val thumb = item.thumbnailUrl ?: item.largeThumbnailUrl
            if (!thumb.isNullOrBlank()) {
                coverView.setImage(ImageLocation.getForPath(thumb), "120_120", placeholder, item)
            } else {
                coverView.setImageDrawable(placeholder)
            }
            titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText))
            subtitleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2))
            titleView.text = item.title
            val sub = when (item) {
                is YtItem.Song -> "Song • ${item.artist}"
                is YtItem.Artist -> if (!item.subtitle.isNullOrBlank()) "Artist • ${item.subtitle}" else "Artist"
                is YtItem.Album -> if (!item.subtitle.isNullOrBlank()) "Album • ${item.subtitle}" else "Album"
                is YtItem.Playlist -> if (!item.subtitle.isNullOrBlank()) "Playlist • ${item.subtitle}" else "Playlist"
            }
            subtitleView.text = sub
        }
    }
}
