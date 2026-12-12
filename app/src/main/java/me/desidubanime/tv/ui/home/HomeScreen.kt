package me.desidubanime.tv.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import me.desidubanime.tv.data.history.WatchEntry
import me.desidubanime.tv.data.model.Anime
import me.desidubanime.tv.data.model.HomeFeed
import me.desidubanime.tv.data.model.HomeSource
import me.desidubanime.tv.ui.common.AnimeCard
import me.desidubanime.tv.ui.common.ErrorScreen
import me.desidubanime.tv.ui.common.LoadingScreen
import me.desidubanime.tv.ui.common.Spinner
import me.desidubanime.tv.ui.common.UiState
import me.desidubanime.tv.ui.common.WatchCard
import me.desidubanime.tv.ui.theme.AccentGradient
import me.desidubanime.tv.ui.theme.HairLine
import me.desidubanime.tv.ui.theme.Muted
import me.desidubanime.tv.ui.theme.OnBg
import me.desidubanime.tv.ui.theme.SurfaceHi

@Composable
fun HomeScreen(
    onOpenAnime: (Anime) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onResumeWatch: (WatchEntry) -> Unit,
    vm: HomeViewModel = viewModel(),
) {
    // TIMING, readable on the TV itself (Settings → Server log): how long Home
    // took from entering composition to its first drawn frame. This is the
    // per-navigation cost that cannot be seen from a desktop.
    val composedAtMs = androidx.compose.runtime.remember { System.nanoTime() / 1_000_000
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { frame ->
            me.desidubanime.tv.data.DebugLog.log(
                "home",
                "first frame in ${frame / 1_000_000 - composedAtMs}ms",
            )
        }
    }
    // Cancel any ongoing feed refresh when user starts navigating away
    val onNavigate = { vm.cancelRefresh() }
    val state by vm.state.collectAsStateWithLifecycle()
    val continueWatching by vm.continueWatching.collectAsStateWithLifecycle()
    val homeSource by vm.homeSource.collectAsStateWithLifecycle()
    val pageCount by vm.pageCount.collectAsStateWithLifecycle()
    val selectedPage by vm.selectedPage.collectAsStateWithLifecycle()
    val pageAnime by vm.pageAnime.collectAsStateWithLifecycle()
    // feedLoading is deliberately NOT collected here: it flips on every load,
    // and collecting it at screen level recomposed the entire grid and sidebar
    // for a spinner. Sidebar collects it itself (see Sidebar.loadingFlow).
    // Hold OK on a Continue Watching card -> confirm-delete dialog for it.
    var deleteCandidate by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<WatchEntry?>(null)
    }

    // Refresh when Home returns to foreground immediately; any ongoing refresh
    // will be cancelled if user interacts (Continue Watching, navigate away).
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Row(Modifier.fillMaxSize()) {
        // Left sidebar owns ALL navigation now: the two home pages (ADH and
        // T4A), Refresh, Search, Settings, then the numbered pages of the home
        // that is open. The old top action row is gone, which also gives the
        // grid its full height back.
        Sidebar(
            homeSource = homeSource,
            selectedPage = selectedPage,
            pageCount = pageCount,
            loadingFlow = vm.feedLoading,
            onSelectHome = { source -> vm.selectHome(source); vm.cancelRefresh() },
            onSelectPage = { page -> vm.selectPage(page); vm.cancelRefresh() },
            onRefresh = vm::refreshNow,
            onOpenSearch = { vm.cancelRefresh(); onOpenSearch() },
            onOpenSettings = { vm.cancelRefresh(); onOpenSettings() },
        )
        Column(Modifier.fillMaxSize().padding(start = 16.dp, top = 24.dp, end = 32.dp)) {
            if (selectedPage == 0) {
                when (val s = state) {
                    is UiState.Loading -> LoadingScreen()
                    is UiState.Error -> ErrorScreen(s.message, onRetry = vm::load)
                    is UiState.Success -> HomeSections(
                        feed = s.data,
                        continueWatching = continueWatching,
                        onOpenAnime = { vm.cancelRefresh(); onOpenAnime(it) },
                        onResumeWatch = { vm.cancelAndScheduleRefresh(); onResumeWatch(it) },
                        onHoldWatch = { deleteCandidate = it },
                    )
                }
            } else {
                when (val s = pageAnime) {
                    is UiState.Loading -> LoadingScreen()
                    is UiState.Error -> ErrorScreen(
                        s.message,
                        onRetry = { vm.selectPage(selectedPage) },
                    )
                    is UiState.Success -> PageGrid(
                        title = sourceTitle(homeSource),
                        anime = s.data,
                        onOpenAnime = { vm.cancelRefresh(); onOpenAnime(it) },
                    )
                }
            }
        }
    }

    deleteCandidate?.let { entry ->
        DeleteHistoryDialog(
            entry = entry,
            onConfirm = {
                vm.removeFromHistory(entry.animeId)
                deleteCandidate = null
            },
            onDismiss = { deleteCandidate = null },
        )
    }
}

@Composable
private fun HomeSections(
    feed: HomeFeed,
    continueWatching: List<WatchEntry>,
    onOpenAnime: (Anime) -> Unit,
    onResumeWatch: (WatchEntry) -> Unit,
    onHoldWatch: (WatchEntry) -> Unit,
) {
    // NEW badge on a card = the anime was published AFTER the app's first run,
    // so a fresh install never floods the grid with badges.
    val seenStore = me.desidubanime.tv.data.ServiceLocator.seenStore
    val firstRunAt = androidx.compose.runtime.remember { seenStore.firstRunAt() }
    // SeenStore keeps its state in memory, so this is an O(1) lookup; the old
    // snapshotFlow version emitted once and never again. SeenStore isn't observable â€” read it inside a snapshotFlow so ONLY the
    // affected card recomposes when its stamp changes, not the whole grid.
    fun seenStampOf(a: Anime): String = seenStore.seenStamp(a.id).orEmpty()
    fun isNewRelease(a: Anime): Boolean =
        a.publishedAt.isNotBlank() && a.publishedAt > firstRunAt
    // NEW EPISODE badge = a fresh upload since the user last opened this anime
    // (first-run stamp as the baseline so a fresh install stays clean).
    // Cleared by opening the card â€” openAnime records the stamp below.
    fun hasNewEpisode(a: Anime): Boolean {
        if (a.latestEpisodeAt.isBlank()) return false
        val seenAt = seenStampOf(a).ifBlank { firstRunAt }
        return a.latestEpisodeAt > seenAt
    }
    fun badge(a: Anime): String? = when {
        isNewRelease(a) -> "NEW"
        hasNewEpisode(a) -> "NEW EPISODE"
        else -> null
    }
    fun openAnime(a: Anime) {
        // setSeenStamp writes a JSON file. Doing that inline meant an OK press
        // sat on a disk write before the detail page could start opening.
        me.desidubanime.tv.data.ServiceLocator.appScope.launch {
            runCatching { seenStore.setSeenStamp(a.id, a.latestEpisodeAt) }
        }
        onOpenAnime(a)
    }
    if (feed.all.isEmpty()) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier
                        .width(44.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(AccentGradient),
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    "Nothing to show yet",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = OnBg,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Press Refresh to check the sites again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Muted,
                )
            }
        }
        return
    }
    // Auto-rotating hero of the newest content (new episodes first).
    // REMEMBERED outside the grid: this list was rebuilt on every
    // recomposition of the grid's content lambda, and HeroSection keys its
    // rotation on the list instance — a fresh list restarted the 6 s timer and
    // re-keyed the banner on every focus move in the grid.
    val heroItems = androidx.compose.runtime.remember(feed) {
        (feed.newEpisodes.take(4) + feed.newReleases.take(4))
            .distinctBy { it.id }
            .take(6)
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(6),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 40.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (heroItems.isNotEmpty()) {
            item(key = "hero", span = { GridItemSpan(maxLineSpan) }) {
                HeroSection(items = heroItems, onOpen = onOpenAnime, badgeFor = ::badge)
            }
        }
        if (continueWatching.isNotEmpty()) {
            sectionHeader("Continue Watching")
            item(key = "row-continue", span = { GridItemSpan(maxLineSpan) }) {
LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    rowItems(continueWatching, key = { it.animeId }, contentType = { "watch-card" }) { entry ->
                        WatchCard(
                            entry = entry,
                            onClick = { onResumeWatch(entry) },
                            onLongClick = { onHoldWatch(entry) },
                            modifier = Modifier.width(ROW_CARD_WIDTH),
                        )
                    }
                }
            }
        }
        if (feed.newEpisodes.isNotEmpty()) {
            sectionHeader("New Episodes")
            animeRow("new-episodes", feed.newEpisodes, ::openAnime, ::badge)
        }
        if (feed.newReleases.isNotEmpty()) {
            sectionHeader("New Releases")
            animeRow("new-releases", feed.newReleases, ::openAnime, ::badge)
        }
        sectionHeader("All Anime")
        items(feed.all, key = { it.id }, contentType = { "anime-card" }) { anime ->
            val b = badge(anime)
            AnimeCard(
                anime = anime,
                onClick = { openAnime(anime) },
                isNew = b != null,
                badgeText = b ?: "NEW",
            )
        }
    }
}

/**
 * Left navigation rail: the two home pages (ADH / T4A), Refresh, Search and
 * Settings, then the numbered pages of the home that is open. The
 * refresh icon is replaced by a live spinner whenever a feed load is in
 * flight — cold start included.
 */
@Composable
private fun Sidebar(
    homeSource: HomeSource,
    selectedPage: Int,
    pageCount: Int,
    loadingFlow: kotlinx.coroutines.flow.StateFlow<Boolean>,
    onSelectHome: (HomeSource) -> Unit,
    onSelectPage: (Int) -> Unit,
    onRefresh: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    // Collected here, not in HomeScreen: only this rail depends on it, so a
    // refresh now repaints the rail instead of the whole poster grid.
    val feedLoading by loadingFlow.collectAsStateWithLifecycle()
    // LAZY. This was a Column inside verticalScroll, so all ~40 entries (8
    // fixed + one button per catalogue page) were composed on EVERY Home
    // composition — i.e. on every navigation back to Home — of which about
    // eight are ever on screen. A LazyColumn composes the visible window and
    // keeps the same focus behaviour the remote already drives.
    LazyColumn(
        modifier = Modifier
            .width(168.dp)
            .padding(start = 12.dp, top = 24.dp, end = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item(key = "brand") { Column(Modifier.padding(start = 8.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(RoundedCornerShape(50))
                        .background(AccentGradient),
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    "DUBANIME",
                    style = MaterialTheme.typography.titleMedium,
                    color = OnBg,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 2.sp,
                )
            }
        } }
        // TWO HOME PAGES, ONE BUTTON EACH. There is no shared "Home" any more:
        // the sites upload on their own schedules, so each page has its own
        // Continue Watching / New Episodes / New Releases / All rows. ADH is
        // the default and the only page that refreshes by itself.
        item(key = "home-adh") {
            SidebarItem("ADH", selected = homeSource == HomeSource.ADH && selectedPage == 0) {
                onSelectHome(HomeSource.ADH)
            }
        }
        item(key = "home-tw") {
            SidebarItem("T4A", selected = homeSource == HomeSource.TW && selectedPage == 0) {
                onSelectHome(HomeSource.TW)
            }
        }
        item(key = "refresh") {
            SidebarItem(
                label = if (feedLoading) "Refreshing..." else "Refresh",
                selected = false,
                icon = Icons.Default.Refresh,
                spinning = feedLoading,
                enabled = !feedLoading,
                onClick = onRefresh,
            )
        }
        // SEARCH AND SETTINGS SIT WITH THE ACTIONS, not under the page list.
        // They used to be the last two entries of the rail, so on ADH (23 pages)
        // or T4A (78) they were dozens of buttons down, effectively hidden.
        item(key = "search") {
            SidebarItem("Search", false, icon = Icons.Default.Search, onClick = onOpenSearch)
        }
        item(key = "settings") {
            SidebarItem("Settings", false, icon = Icons.Default.Settings, onClick = onOpenSettings)
        }
        // ONE PAGE LIST, FOR THE HOME THAT IS OPEN. The two sites upload on
        // completely different schedules, so the numbered pages always belong
        // to the selected home (ADH by default); a show on both still opens
        // with both sources' servers.
        sourceHeader(
            if (homeSource == HomeSource.TW) "T4A LIBRARY" else "ADH LIBRARY",
            "library-header",
        )
        items(count = pageCount, key = { "page-${it + 1}" }) { i ->
            val p = i + 1
            SidebarItem("Page $p", selected = selectedPage == p) {
                onSelectPage(p)
            }
        }
    }
}

/** Full name of the home that is open, for the page grid's masthead. */
private fun sourceTitle(source: HomeSource): String =
    if (source == HomeSource.TW) "T4A — ToonWorld4All" else "AnimeDubHindi"

/** Section label above the page list of the open home. */
private fun androidx.compose.foundation.lazy.LazyListScope.sourceHeader(title: String, key: String) {
    item(key = key) {
        Text(
            title,
            style = MaterialTheme.typography.labelSmall,
            color = Muted,
            letterSpacing = 1.4.sp,
            modifier = Modifier.padding(top = 14.dp, start = 10.dp),
        )
    }
}

@Composable
private fun SidebarItem(
    label: String,
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    /** Swap the icon for a live progress ring (refresh in flight). */
    spinning: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.colors(
            // Unselected rows are INVISIBLE until focused: the rail reads as a
            // list of names, not a stack of grey buttons, and focus does the
            // work television remotes are made for.
            containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
            contentColor = if (selected) OnBg else Muted,
            focusedContainerColor = SurfaceHi,
            focusedContentColor = OnBg,
        ),
        shape = ButtonDefaults.shape(shape = RoundedCornerShape(10.dp)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (selected) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(OnBg),
            )
            Spacer(Modifier.width(9.dp))
        }
        if (spinning) {
            Spinner(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
        } else if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.Bold
            else androidx.compose.ui.text.font.FontWeight.Normal,
        )
    }
}

/** Realtime catalog page â€” plain poster grid, nothing cached. */
@Composable
private fun PageGrid(
    anime: List<Anime>,
    onOpenAnime: (Anime) -> Unit,
    /** Which library these cards came from — printed above the grid. */
    title: String = "",
) {
    Column(Modifier.fillMaxSize()) {
        if (title.isNotBlank()) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = Muted,
                letterSpacing = 1.6.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(6),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 16.dp),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            items(anime, key = { it.id }, contentType = { "anime-card" }) { a ->
                AnimeCard(anime = a, onClick = { onOpenAnime(a) })
            }
        }
    }
}

/** Confirmation shown after holding OK on a Continue Watching card. */
@Composable
private fun DeleteHistoryDialog(
    entry: WatchEntry,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val deleteFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { deleteFocus.requestFocus() } }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        androidx.tv.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            colors = androidx.tv.material3.SurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(Modifier.padding(28.dp)) {
                Text(
                    "Remove from Continue Watching?",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "${entry.animeTitle} - ${entry.episodeLabel}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
                )
                Row {
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.focusRequester(deleteFocus),
                    ) { Text("Delete") }
                    Spacer(Modifier.width(12.dp))
                    Button(onClick = onDismiss) { Text("Cancel") }
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.grid.LazyGridScope.sectionHeader(title: String) {
    item(key = "header-$title", span = { GridItemSpan(maxLineSpan) }) {
        // Editorial masthead: accent rule, wide-tracked caps, hairline. It
        // gives the rows a rhythm the flat red labels never had.
        Column(Modifier.padding(top = 20.dp, bottom = 2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .width(3.dp)
                        .height(15.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(AccentGradient),
                )
                Text(
                    title.uppercase(),
                    style = MaterialTheme.typography.titleSmall,
                    color = OnBg,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 2.sp,
                )
            }
            Spacer(Modifier.height(9.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(HairLine))
        }
    }
}

private fun androidx.compose.foundation.lazy.grid.LazyGridScope.animeRow(
    key: String,
    anime: List<Anime>,
    onOpenAnime: (Anime) -> Unit,
    badge: (Anime) -> String? = { null },
) {
    item(key = "row-$key", span = { GridItemSpan(maxLineSpan) }) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            rowItems(anime, key = { it.id }, contentType = { "anime-card" }) { a ->
                val b = badge(a)
                AnimeCard(
                    anime = a,
                    onClick = { onOpenAnime(a) },
                    isNew = b != null,
                    badgeText = b ?: "NEW",
                    modifier = Modifier.width(ROW_CARD_WIDTH),
                )
            }
        }
    }
}

/** Cards inside horizontal rows keep a fixed width (grid cells size themselves). */
private val ROW_CARD_WIDTH = 150.dp
