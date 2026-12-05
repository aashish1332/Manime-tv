package me.desidubanime.tv

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import me.desidubanime.tv.data.model.Episode
import me.desidubanime.tv.player.PlaybackSession
import me.desidubanime.tv.ui.detail.DetailScreen
import me.desidubanime.tv.ui.detail.DetailViewModel
import me.desidubanime.tv.ui.home.HomeScreen
import me.desidubanime.tv.ui.player.PlayerScreen
import me.desidubanime.tv.ui.search.SearchScreen
import me.desidubanime.tv.ui.theme.DesiDubTheme
import me.desidubanime.tv.ui.splash.SplashScreen
import me.desidubanime.tv.ui.update.UpdatePrompt

class MainActivity : ComponentActivity() {
    // Double-back-to-exit: first press shows a toast, second press within
    // 2 seconds exits the app. TV remotes have no task-switcher, so a single
    // accidental BACK press shouldn't kill a long TV session.
    private var backPressedAt = 0L

    /**
     * Root nav controller, set by AppNav. BACK on a pushed route (Detail /
     * Search / Settings / Player) must pop the stack — not trigger the
     * double-tap exit gate. Without this, BACK on the Detail screen showed
     * the exit toast instead of going Home.
     */
    internal var nav: androidx.navigation.NavHostController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DesiDubTheme {
                Surface(Modifier.fillMaxSize(), color = Color.Black) {
                    Box(Modifier.fillMaxSize()) {
                        AppNav()
                        // Self-update notice. The manager decides whether there
                        // is anything to show (never during playback), so this
                        // is mounted once, above every route.
                        UpdatePrompt()
                    }
                }
            }
        }
        // Frame-time watchdog: OPT-IN (Settings → Frame timings) and completely
        // idle while it is off — no listener attached, no thread started. The
        // setting is observed here, so switching it on the TV starts measuring
        // immediately and switching it off stops measuring and frees the thread.
        // POSTED, not called inline: the window has no ViewRootImpl until the
        // first traversal attaches it, and addOnFrameMetricsAvailableListener()
        // throws without one. Diagnostics may never be able to crash the app.
        // The Activity is passed as the owner so a recreated Activity replaces
        // the dead window's registration instead of silently keeping it.
        window.decorView.post {
            lifecycleScope.launch {
                runCatching {
                    me.desidubanime.tv.data.ServiceLocator.settings.frameStats.collect { on ->
                        me.desidubanime.tv.data.perf.FrameStats
                            .setEnabled(this@MainActivity, this@MainActivity.window, on)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // The watchdog holds a listener on THIS window and a thread. An Activity
        // that is going away must not leave either behind; on a recreation the
        // new instance re-attaches in onCreate, so release() only acts when this
        // instance is still the owner.
        me.desidubanime.tv.data.perf.FrameStats.release(this)
        super.onDestroy()
    }

    /**
     * Every remote key press is timestamped so animations that are NOT the
     * viewer's business (Home's rotating banner) can stand down while they are
     * navigating — see [me.desidubanime.tv.util.InputIdle].
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        me.desidubanime.tv.util.InputIdle.noteKey()
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the "install unknown apps" screen finishes an
        // install that was blocked on that permission.
        me.desidubanime.tv.data.update.UpdateManager.resumePendingInstall(this)?.let { line ->
            Toast.makeText(this, line, Toast.LENGTH_LONG).show()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_MODE -> {
                me.desidubanime.tv.player.PlayerKeyBus.onMenu?.let { it(); return true }
            }
            // Many TV remotes carry a dedicated Search key. Wiring it to the
            // search screen is one press instead of Sidebar -> Search.
            KeyEvent.KEYCODE_SEARCH -> {
                val controller = nav ?: return super.onKeyDown(keyCode, event)
                if (controller.currentDestination?.route != Routes.SEARCH) {
                    controller.navigate(Routes.SEARCH)
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                // Player overlays get first crack at BACK (menu close, server
                // list dismiss, etc.). If they handle it, we're done.
                if (me.desidubanime.tv.player.PlayerKeyBus.onBack?.invoke() == true) return true
                // A pushed route (Detail / Search / Settings / Player) pops back
                // instead of triggering the double-tap exit gate. `previousBack
                // StackEntry` is the gate: popBackStack() also pops the START
                // destination (returning true), which would exit the app from
                // Home without the double-press confirmation.
                val controller = nav
                if (controller?.previousBackStackEntry != null && controller.popBackStack()) {
                    backPressedAt = 0
                    return true
                }
                // On the Home screen (root of the stack), require a double
                // press to exit — show a toast on the first press.
                val now = System.currentTimeMillis()
                if (now - backPressedAt < 2_000) {
                    backPressedAt = 0
                    finish()
                    return true
                }
                backPressedAt = now
                Toast.makeText(this, "Press BACK again to exit", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}

/** Unwrap the Compose ContextWrapper chain to the hosting Activity. */
private fun android.content.Context.findActivity(): MainActivity? {
    var ctx: android.content.Context? = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is MainActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** How long resume waits for ADH's list before falling back to the full merge. */
private const val RESUME_FIRST_ANSWER_MS = 3_500L

private object Routes {
    const val SPLASH = "splash"
    const val HOME = "home"
    const val SEARCH = "search"
    const val SETTINGS = "settings"
    const val DETAIL = "detail/{animeId}"
    const val PLAYER = "player/{index}"
    const val TW_ANIME = "twanime"
    fun detail(id: Int) = "detail/$id"
    fun player(index: Int) = "player/$index"
}

@Composable
private fun AppNav() {
    val nav = rememberNavController()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // Hand the controller to the Activity so its BACK handler can pop pushed
    // routes. Without this the reference stayed null, popBackStack() never ran,
    // and EVERY back press — Detail, Settings, even mid-playback — fell through
    // to the double-tap exit gate and killed the app instead of going Home.
    val activity = androidx.compose.ui.platform.LocalContext.current.findActivity()
    androidx.compose.runtime.DisposableEffect(nav, activity) {
        activity?.nav = nav
        onDispose { if (activity?.nav === nav) activity.nav = null }
    }

    NavHost(navController = nav, startDestination = Routes.SPLASH) {
        composable(Routes.SPLASH) {
            SplashScreen(nav)
        }
        composable(Routes.HOME) {
            HomeScreen(
                onOpenAnime = { nav.navigate(Routes.detail(it.id)) },
                onOpenSearch = { nav.navigate(Routes.SEARCH) },
                onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                onOpenTwAnime = { nav.navigate(Routes.TW_ANIME) },
                onResumeWatch = { entry ->
                    // Rebuild the playlist for this anime, then jump straight into
                    // the saved episode at the saved position.
                    //
                    // The episode list is SCRAPED, so this takes a moment on a
                    // cold process and can fail outright. Both used to be
                    // silent — the press resolved nothing and the card looked
                    // dead. A toast now acknowledges the press, a second one
                    // reports a failure, and the reason goes to Settings →
                    // Server log.
                    activity?.let { ctx ->
                        Toast.makeText(ctx, "Opening ${entry.episodeLabel}…", Toast.LENGTH_SHORT).show()
                    }
                    scope.launch {
                        val startedAt = System.currentTimeMillis()
                        // ROOT CAUSE OF THE DEAD CARD: episodes() resolves the
                        // whole fan-out — AnimeDubHindi, then AnimeDrive's page
                        // through an offscreen WebView (up to 25 s) and one
                        // ToonWorld4All page PER EPISODE — and resume was the
                        // one caller that waited for all of it before
                        // navigating anywhere. The detail screen was taught to
                        // paint the first source (onPartial); resume never was.
                        // It now takes the same first answer: as soon as ADH
                        // lists the saved episode, the player opens, while the
                        // remaining lanes finish in the background so their
                        // servers can be folded in afterwards.
                        val firstAnswer = kotlinx.coroutines.CompletableDeferred<List<Episode>>()
                        val full = async {
                            runCatching {
                                me.desidubanime.tv.data.ServiceLocator.repository
                                    .episodes(entry.animeId) { partial ->
                                        val wanted = entry.episodeNumber
                                        if (partial.isNotEmpty() &&
                                            (wanted == 0 || partial.any { it.numberInt == wanted })
                                        ) {
                                            firstAnswer.complete(partial)
                                        }
                                    }
                            }
                        }
                        val quick = kotlinx.coroutines.withTimeoutOrNull(RESUME_FIRST_ANSWER_MS) {
                            firstAnswer.await()
                        }
                        // The full merge is NOT cancelled when the first answer
                        // wins: it keeps running and its servers are folded
                        // into the episode that is playing (see the log at the
                        // end of this block).
                        val attempt = if (quick != null) null else full.await()
                        val episodes = quick ?: attempt?.getOrNull().orEmpty()
                        if (episodes.isEmpty()) {
                            val why = attempt?.exceptionOrNull()?.message ?: "the sites listed no episodes"
                            me.desidubanime.tv.data.DebugLog.log(
                                "resume",
                                "no episodes for ${entry.animeTitle} (#${entry.animeId}): $why",
                            )
                            activity?.let { ctx ->
                                Toast.makeText(
                                    ctx,
                                    "Couldn't open ${entry.animeTitle} — $why",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            return@launch
                        }
                        // Match the saved EPISODE NUMBER, not its position: a
                        // fresh merge can gain an episode (a source that failed
                        // when the entry was written), which shifts every index
                        // after it and resumed the wrong episode. Entries
                        // written by older builds carry no number (0) and fall
                        // back to the index they were saved with.
                        val index = episodes.indexOfFirst { it.numberInt == entry.episodeNumber }
                            .takeIf { it >= 0 }
                            ?: entry.episodeIndex.coerceIn(episodes.indices)
                        PlaybackSession.set(
                            entry.animeId,
                            entry.animeTitle,
                            entry.posterUrl,
                            episodes,
                            index,
                        )
                        PlaybackSession.resumePositionMs = entry.positionMs
                        // Restore the server/quality/language that was
                        // playing when the app closed.
                        entry.serverLabel?.let { PlaybackSession.preferredServerLabel = it }
                        entry.audioLang?.let { PlaybackSession.preferredAudioLang = it }
                        entry.subLang?.let { PlaybackSession.preferredSubLang = it }
                        entry.videoHeight?.let { PlaybackSession.preferredVideoHeight = it }
                        me.desidubanime.tv.data.DebugLog.log(
                            "resume",
                            "${entry.animeTitle} ep ${entry.episodeNumber} -> index $index " +
                                "of ${episodes.size} (${if (quick != null) "ADH first answer" else "full merge"}, " +
                                "${System.currentTimeMillis() - startedAt}ms) @ ${entry.positionMs}ms",
                        )
                        nav.navigate(Routes.player(index))
                        // AnimeDrive and ToonWorld4All answer later than ADH.
                        // Wait for them and fold their extra links into the
                        // episode already playing — the same servers the
                        // detail page offers, without making the viewer wait
                        // on Home for them.
                        if (quick != null) {
                            val merged = full.await().getOrNull().orEmpty()
                            val added = PlaybackSession.foldExtraServers(entry.animeId, merged)
                            me.desidubanime.tv.data.DebugLog.log(
                                "resume",
                                "full merge: ${merged.size} eps, " +
                                    (added?.let { "+$it servers folded" }
                                        ?: "playlist moved on — not folded") +
                                    " (${System.currentTimeMillis() - startedAt}ms)",
                            )
                        }
                    }
                },
            )
        }
        composable(Routes.SEARCH) {
            SearchScreen(onOpenAnime = { nav.navigate(Routes.detail(it.id)) })
        }
        composable(Routes.SETTINGS) {
            me.desidubanime.tv.ui.settings.SettingsScreen(onBack = { nav.popBackStack() })
        }
        composable(Routes.TW_ANIME) {
            me.desidubanime.tv.ui.tw.TwAnimeScreen(
                onOpenAnime = { nav.navigate(Routes.detail(it.id)) },
            )
        }
        composable(
            Routes.DETAIL,
            arguments = listOf(navArgument("animeId") { type = NavType.IntType }),
        ) { entry ->
            val animeId = entry.arguments?.getInt("animeId") ?: return@composable
            val vm: DetailViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
            DetailScreen(
                animeId = animeId,
                vm = vm,
                onOpenSeason = { season -> nav.navigate(Routes.detail(season.id)) },
                onPlayEpisode = { index ->
                    // Stash the playlist for the player + queue navigation.
                    val data = (vm.state.value as? me.desidubanime.tv.ui.common.UiState.Success)?.data
                    if (data != null) {
                        data.episodes.getOrNull(index)
                            ?.let { vm.markPlayed(data.anime.id, it.numberInt) }
                        PlaybackSession.set(
                            data.anime.id,
                            data.anime.title,
                            data.anime.posterUrl,
                            data.episodes,
                            index,
                        )
                        // Picking the episode you were already half-way through
                        // picks up where it stopped. Any other episode (or a
                        // finished one) starts from the top.
                        PlaybackSession.resumePositionMs = vm.resumePositionFor(index)
                        nav.navigate(Routes.player(index))
                    }
                },
            )
        }
        composable(
            Routes.PLAYER,
            arguments = listOf(navArgument("index") { type = NavType.IntType }),
        ) { entry ->
            val index = entry.arguments?.getInt("index") ?: 0
            PlayerScreen(startIndex = index, onBack = { nav.popBackStack() })
        }
    }
}
