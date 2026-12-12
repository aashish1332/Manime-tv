package me.desidubanime.tv.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.desidubanime.tv.data.ServiceLocator
import me.desidubanime.tv.data.history.WatchEntry
import me.desidubanime.tv.data.model.Anime
import me.desidubanime.tv.data.model.HomeFeed
import me.desidubanime.tv.data.model.HomeSource
import me.desidubanime.tv.ui.common.UiState

class HomeViewModel : ViewModel() {
    private val repo = ServiceLocator.repository

    /**
     * WHICH HOME IS OPEN. ADH is the default and stays the default.
     *
     * The two sites have their own home pages now (each with Continue Watching,
     * New Episodes, New Releases and All), because they upload on completely
     * different schedules. Only ADH refreshes by itself — T4A is fetched when
     * the viewer opens it and then left alone until the Refresh button is
     * pressed there.
     */
    private val _homeSource = MutableStateFlow(HomeSource.ADH)
    val homeSource: StateFlow<HomeSource> = _homeSource.asStateFlow()

    /** One feed per home page, both kept while the app is alive. */
    private val adhState = MutableStateFlow<UiState<HomeFeed>>(UiState.Loading)
    private val twState = MutableStateFlow<UiState<HomeFeed>>(UiState.Loading)

    private fun stateOf(source: HomeSource): MutableStateFlow<UiState<HomeFeed>> =
        if (source == HomeSource.TW) twState else adhState

    /** The feed of the home page the viewer is on. */
    val state: StateFlow<UiState<HomeFeed>> = combine(_homeSource, adhState, twState) { source, adh, tw ->
        if (source == HomeSource.TW) tw else adh
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState.Loading)

    /**
     * True while ANY feed load is in flight — cold start, ON_RESUME refresh, or
     * the refresh button. The sidebar's refresh icon spins off this, so every
     * load the user triggers (especially app open) is visibly a load.
     */
    private val _feedLoading = MutableStateFlow(false)
    val feedLoading: StateFlow<Boolean> = _feedLoading.asStateFlow()

    /** Concurrent loads (init + ON_RESUME fire together) share one spinner. */
    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Run a feed load with the spinner up. The repo answers from its 60s cache
     * in ~0ms on a back-navigation, which would flash the spinner for a single
     * frame; [MIN_SPIN_MS] holds it long enough to actually read as a refresh.
     */
    private suspend fun <T> tracked(block: suspend () -> T): T {
        val startedAt = System.currentTimeMillis()
        if (inFlight.incrementAndGet() == 1) _feedLoading.value = true
        try {
            return block()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val left = MIN_SPIN_MS - (System.currentTimeMillis() - startedAt)
                if (left > 0) kotlinx.coroutines.delay(left)
                if (inFlight.decrementAndGet() == 0) _feedLoading.value = false
            }
        }
    }

    /** Continue Watching entries, newest first (live from DataStore). */
    val continueWatching: StateFlow<List<WatchEntry>> = ServiceLocator.watchHistory.entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Sidebar browsing: 0 = the open home page; N>0 = page N of the library of
     * the home that is currently selected (ADH or T4A).
     */
    private val _selectedPage = MutableStateFlow(0)
    val selectedPage: StateFlow<Int> = _selectedPage.asStateFlow()

    /** Page counts per library, fetched lazily on the first press. */
    private val _adhPages = MutableStateFlow(PAGE_COUNT_GUESS)
    private val _twPages = MutableStateFlow(PAGE_COUNT_GUESS)
    private var adhCountKnown = false
    private var twCountKnown = false

    /** Page count of the library of the selected home. */
    val pageCount: StateFlow<Int> = combine(_homeSource, _adhPages, _twPages) { source, adh, tw ->
        if (source == HomeSource.TW) tw else adh
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PAGE_COUNT_GUESS)

    private val _pageAnime = MutableStateFlow<UiState<List<Anime>>>(UiState.Loading)
    val pageAnime: StateFlow<UiState<List<Anime>>> = _pageAnime.asStateFlow()

    private var pageJob: Job? = null
    private var adhJob: Job? = null
    private var twJob: Job? = null

    /**
     * Open one of the two home pages. ADH is always ready (it loads at start
     * and refreshes itself); T4A loads the FIRST time it is opened and is not
     * refetched on later visits.
     */
    fun selectHome(source: HomeSource) {
        cancelRefresh()
        _homeSource.value = source
        // ALWAYS back to the home page, not only when the source changes.
        // Before this, pressing ADH (or T4A) while one of its numbered pages was
        // open did nothing at all: the source was already that one, so the page
        // stayed on screen and the button read as dead.
        if (_selectedPage.value != 0) {
            _selectedPage.value = 0
            pageJob?.cancel()
            pageJob = null
        }
        when (source) {
            HomeSource.ADH -> if (adhState.value !is UiState.Success) ensureAdh()
            HomeSource.TW -> if (twState.value !is UiState.Success) ensureTw()
        }
        ensurePageCount(source)
    }

    /**
     * Fill the rail's page count for [source] ONCE per session, from the site.
     *
     * The rail shows a guess (20) until the real count is known, so without this
     * the T4A rail read "Page 1…20" until the viewer happened to press a page.
     * One tiny request (per_page=1, header only, bulk lane) makes the list right
     * as soon as the home is open. A failed call keeps the guess and is retried
     * on the next press or visit.
     */
    private fun ensurePageCount(source: HomeSource) {
        val known = if (source == HomeSource.TW) twCountKnown else adhCountKnown
        if (known || !counting.add(source)) return
        viewModelScope.launch {
            try {
                applyPageCount(source, runCatching { repo.libraryPages(source) }.getOrDefault(0))
            } finally {
                counting.remove(source)
            }
        }
    }

    /** Apply a fetched page count; 0 (unknown) leaves the current value alone. */
    private fun applyPageCount(source: HomeSource, pages: Int) {
        if (pages <= 0) return
        if (source == HomeSource.TW) {
            _twPages.value = pages
            twCountKnown = true
        } else {
            _adhPages.value = pages
            adhCountKnown = true
        }
    }

    /** Sources whose page count is being fetched right now. */
    private val counting: MutableSet<HomeSource> =
        java.util.Collections.synchronizedSet(HashSet<HomeSource>())

    /**
     * Open page [page] (1+) of the library of the selected home; 0 goes back to
     * that home.
     */
    fun selectPage(page: Int) {
        if (page <= 0) {
            _selectedPage.value = 0
            return
        }
        val source = _homeSource.value
        _selectedPage.value = page
        _pageAnime.value = UiState.Loading
        pageJob?.cancel()
        pageJob = viewModelScope.launch {
            // Normally [ensurePageCount] already asked. Ask here too when it
            // could not (offline at the time), so the rail still fills in.
            val known = if (source == HomeSource.TW) twCountKnown else adhCountKnown
            if (!known) {
                // 0 = the site did not answer: keep the estimate and try again
                // on the next press, instead of freezing a wrong count.
                applyPageCount(source, runCatching { repo.libraryPages(source) }.getOrDefault(0))
            }
            val list = runCatching { repo.libraryPage(source, page) }.getOrDefault(emptyList())
            // The viewer may have moved on (another page, another home) while
            // this was loading — never publish a stale page.
            if (_selectedPage.value != page) return@launch
            _pageAnime.value = if (list.isEmpty()) {
                UiState.Error("No anime found on that page.")
            } else {
                UiState.Success(list)
            }
        }
    }

    /** Hold-to-delete on a Continue Watching card. */
    fun removeFromHistory(animeId: Int) {
        viewModelScope.launch {
            runCatching { ServiceLocator.watchHistory.remove(animeId) }
        }
    }

    init {
        load(HomeSource.ADH)
        // ONE tiny request for the ADH page count so the rail is right when it
        // is first seen. This is not the old catalogue fetch that stalled cold
        // start: it asks for a single post and reads only the total header.
        ensurePageCount(HomeSource.ADH)
    }

    /**
     * Publish a feed ONLY when it differs from what is already on screen.
     *
     * The first seconds after launch produce several complete feeds: the
     * persisted one, the network one, and a re-merge each time a source catalog
     * lands. Every swap recomposes the whole grid and re-binds ~30 posters in
     * Coil, which on a low-RAM TV box is exactly the stutter the user sees
     * "while refreshing" — and most of those re-merges are identical. HomeFeed
     * and Anime are data classes, so the comparison is structural and cheap
     * next to a repaint.
     */
    private val lastPublished = HashMap<HomeSource, HomeFeed>()

    /** When the current repo call started — the "home" timing lines read this. */
    private var loadStartedAt = 0L

    private fun publish(source: HomeSource, feed: HomeFeed) {
        val took = if (loadStartedAt > 0) System.currentTimeMillis() - loadStartedAt else -1L
        if (lastPublished[source] == feed) {
            // Visible on the TV in Settings → Server log: proves a return to
            // Home cost a feed build but no repaint.
            me.desidubanime.tv.data.DebugLog.log("home", "${source.name} feed unchanged after ${took}ms — no repaint")
            return
        }
        lastPublished[source] = feed
        stateOf(source).value = UiState.Success(feed)
        me.desidubanime.tv.data.DebugLog.log(
            "home",
            "${source.name} feed painted in ${took}ms (${feed.all.size} cards) — grid rebuilt",
        )
    }

    /**
     * Silent refresh — called every time the Home screen comes back to the
     * foreground (RESUMED). TV apps stay alive for days, so without this the
     * feed freezes at whatever launch time saw; repo's 60s TTL keeps rapid
     * back-and-forth navigation free.
     *
     * ADH ONLY. T4A must never refresh on its own: while that page is open this
     * is a no-op, and the Refresh button is what updates it.
     */
    private var refreshJob: Job? = null
    private var delayedRefreshJob: Job? = null
    /** The Refresh-button load, distinct from the automatic foreground refresh. */
    private var manualRefresh: Job? = null

    fun cancelRefresh() {
        refreshJob?.cancel()
        refreshJob = null
        manualRefresh = null
        delayedRefreshJob?.cancel()
        delayedRefreshJob = null
    }

    fun cancelAndScheduleRefresh() {
        // Cancel current fetch and schedule a new one after 5s (for background refresh)
        refreshJob?.cancel()
        refreshJob = null
        delayedRefreshJob?.cancel()
        delayedRefreshJob = viewModelScope.launch {
            kotlinx.coroutines.delay(5_000)
            // Only start if no other fetch is running and we're still active
            if (refreshJob == null) {
                refresh()
            }
        }
    }

    fun refresh() {
        if (_homeSource.value != HomeSource.ADH) return
        refreshJob?.cancel()
        loadStartedAt = System.currentTimeMillis()
        refreshJob = viewModelScope.launch {
            runCatching { tracked { repo.homeFeed(HomeSource.ADH) } }
                .onSuccess { publish(HomeSource.ADH, it) }
            // Failure: keep showing what we have.
        }
    }

    /**
     * Manual refresh (refresh button): bypasses the cache TTL so the feed
     * REALLY updates. For ADH that is the same forced rebuild it always was;
     * for T4A this is the ONLY way that page is ever refreshed. The spinner
     * runs off [feedLoading] like every other load.
     */
    fun refreshNow() {
        // ONLY a manual refresh in flight blocks another press. This used to
        // test "any feed load running" — and the automatic refresh that fires
        // every time Home comes back to the foreground holds that flag for
        // seconds, so a press in that window did NOTHING AT ALL. The button
        // looked dead, which reads as "refresh takes forever". The repo joins
        // concurrent fetches onto one pass, so the forced refresh can run
        // beside the automatic one without downloading anything twice.
        if (manualRefresh?.isActive == true) return
        refreshJob?.cancel()
        val source = _homeSource.value
        loadStartedAt = System.currentTimeMillis()
        val job = viewModelScope.launch {
            runCatching { tracked { repo.refreshHomeFeed(source) } }
                .onSuccess { publish(source, it) }
            // Failure: keep whatever we have.
        }
        refreshJob = job
        manualRefresh = job
    }

    /** Retry the page that is on screen (the Error screen's Retry button). */
    fun load() {
        load(_homeSource.value)
    }

    private fun ensureAdh() {
        if (adhJob?.isActive == true || adhState.value is UiState.Success) return
        load(HomeSource.ADH)
    }

    private fun ensureTw() {
        if (twJob?.isActive == true || twState.value is UiState.Success) return
        load(HomeSource.TW)
    }

    /**
     * Stale-while-revalidate: paint the last persisted feed instantly (cold
     * start feels immediate — posters come from Coil's disk cache), then swap
     * in the fresh feed when the network answers. Errors only surface when
     * there was nothing cached to show.
     */
    private fun load(source: HomeSource) {
        val flow = stateOf(source)
        (if (source == HomeSource.TW) twJob else adhJob)?.cancel()
        val hadData = flow.value is UiState.Success
        if (!hadData) flow.value = UiState.Loading
        loadStartedAt = System.currentTimeMillis()
        val job = viewModelScope.launch {
            if (!hadData) {
                repo.cachedFeed(source)?.let { cached ->
                    if (flow.value is UiState.Loading) publish(source, cached)
                }
            }
            runCatching { tracked { repo.homeFeed(source) } }
                .onSuccess { publish(source, it) }
                .onFailure {
                    if (flow.value !is UiState.Success) {
                        flow.value = UiState.Error(it.message ?: "Failed to load")
                    }
                }
        }
        if (source == HomeSource.TW) twJob = job else adhJob = job
    }

    private companion object {
        /** Floor on how long the refresh spinner stays visible (cache hits are instant). */
        const val MIN_SPIN_MS = 200L

        /** Shown until a library's real page count has been fetched once. */
        const val PAGE_COUNT_GUESS = 20
    }
}
