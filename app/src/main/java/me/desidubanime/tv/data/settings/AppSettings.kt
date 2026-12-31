package me.desidubanime.tv.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "app_settings")

/**
 * User-tweakable settings. AnimeDubHindi rotates its domain every few months
 * (.me -> .link -> ...) while the site structure stays identical, so the base
 * URL is editable at runtime instead of being baked into the APK.
 * Same for ToonWorld4All.
 */
class AppSettings(private val context: Context) {

    private val adhKey = stringPreferencesKey("adh_base_url")

    /** Written by builds that still scraped AnimeDrive; read only to delete it. */
    private val retiredAdBaseKey = stringPreferencesKey("ad_base_url")
    private val twKey = stringPreferencesKey("tw_base_url")
    private val showPlayerLogsKey = booleanPreferencesKey("show_player_logs")
    private val frameStatsKey = booleanPreferencesKey("frame_stats")
    private val maxFpsKey = stringPreferencesKey("player_max_fps")
    private val subScaleKey = stringPreferencesKey("player_sub_scale")
    private val resizeModeKey = stringPreferencesKey("player_resize_mode")

    val adhBaseUrl: Flow<String> = context.settingsDataStore.data.map { prefs ->
        prefs[adhKey]
            ?.takeIf { it.isNotBlank() }
            ?.takeIf { it != OLD_ADH_BASE }
            ?: DEFAULT_ADH_BASE
    }

    suspend fun adhBase(): String = adhBaseUrl.first()

    suspend fun setAdhBaseUrl(raw: String) {
        context.settingsDataStore.edit { prefs ->
            val normalized = normalize(raw)
            if (normalized.isBlank()) prefs.remove(adhKey) else prefs[adhKey] = normalized
        }
    }

    /** ToonWorld4All — domain editable too. */
    val twBaseUrl: Flow<String> = context.settingsDataStore.data.map { prefs ->
        prefs[twKey]?.takeIf { it.isNotBlank() } ?: DEFAULT_TW_BASE
    }

    suspend fun twBase(): String = twBaseUrl.first()

    suspend fun setTwBaseUrl(raw: String) {
        context.settingsDataStore.edit { prefs ->
            val normalized = normalize(raw)
            if (normalized.isBlank()) prefs.remove(twKey) else prefs[twKey] = normalized
        }
    }

    /**
     * Forget the AnimeDrive base URL.
     *
     * That source is gone — its pages sit behind Cloudflare's JavaScript
     * challenge — so nothing reads this preference any more. Leaving it would
     * keep telling the app a source exists that it cannot use. Safe on every
     * launch: DataStore writes nothing when the key is already absent.
     */
    suspend fun dropRetiredSourceSettings() {
        context.settingsDataStore.edit { prefs -> prefs.remove(retiredAdBaseKey) }
    }

    /** Accepts "animedubhindi.xyz", "www.animedubhindi.xyz/", full https URLs … */
    private fun normalize(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (u.isBlank()) return ""
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        return u
    }

    val showPlayerLogs: Flow<Boolean> = context.settingsDataStore.data.map { prefs ->
        prefs[showPlayerLogsKey] ?: false
    }

    suspend fun setShowPlayerLogs(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[showPlayerLogsKey] = enabled
        }
    }

    suspend fun getShowPlayerLogs(): Boolean = showPlayerLogs.first()

    /**
     * Frame-timing watchdog (Settings → Frame timings). OFF unless asked for.
     *
     * It is a diagnostic, not a feature: while it is on, the app listens to the
     * platform's per-frame metrics on a background thread. Once the numbers
     * have been read there is no reason to keep paying for them, so the switch
     * exists and the default is off.
     */
    val frameStats: Flow<Boolean> = context.settingsDataStore.data.map { prefs ->
        prefs[frameStatsKey] ?: false
    }

    suspend fun setFrameStats(enabled: Boolean) {
        context.settingsDataStore.edit { prefs -> prefs[frameStatsKey] = enabled }
    }

    /**
     * Player picture-size mode, stored as the int value of an
     * `AspectRatioFrameLayout.RESIZE_MODE_*` constant.
     * Persisted because a box with a mis-set aspect is a permanent condition,
     * not a per-episode choice.
     */
    val resizeMode: Flow<Int> = context.settingsDataStore.data.map { prefs ->
        prefs[resizeModeKey]?.toIntOrNull() ?: 0
    }

    suspend fun resizeMode(): Int = resizeMode.first()

    suspend fun setResizeMode(mode: Int) {
        context.settingsDataStore.edit { prefs -> prefs[resizeModeKey] = mode.toString() }
    }

    /** Subtitle text size multiplier (1.0 = Media3 default). */
    val subtitleScale: Flow<Float> = context.settingsDataStore.data.map { prefs ->
        prefs[subScaleKey]?.toFloatOrNull() ?: 1f
    }

    suspend fun subtitleScale(): Float = subtitleScale.first()

    suspend fun setSubtitleScale(scale: Float) {
        context.settingsDataStore.edit { prefs -> prefs[subScaleKey] = scale.toString() }
    }

    /** Display refresh-rate hint: "auto" or a fixed fps (24/25/30/50/60). */
    val maxFps: Flow<String> = context.settingsDataStore.data.map { prefs ->
        prefs[maxFpsKey]?.takeIf { it.isNotBlank() } ?: "auto"
    }

    suspend fun maxFps(): String = maxFps.first()

    suspend fun setMaxFps(value: String) {
        context.settingsDataStore.edit { prefs -> prefs[maxFpsKey] = value }
    }

    companion object {
        const val DEFAULT_ADH_BASE = "https://www.animedubhindi.one"
        /** Previous default, still stored on installed builds; treat it as default. */
        private const val OLD_ADH_BASE = "https://www.animedubhindi.link"
        const val DEFAULT_TW_BASE = "https://toonworld4all.me"
    }
}
