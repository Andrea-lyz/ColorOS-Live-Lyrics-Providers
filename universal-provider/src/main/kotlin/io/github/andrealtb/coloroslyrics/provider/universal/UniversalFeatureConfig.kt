package io.github.andrealtb.coloroslyrics.provider.universal

import android.content.Context
import android.content.Intent
import io.github.andrealtb.coloroslyrics.provider.universal.api.AppleMusicAuth
import io.github.andrealtb.coloroslyrics.provider.universal.api.AppleMusicAuthState
import org.json.JSONObject
import java.io.File

/**
 * Lyric features configured from the app and applied in system_server: the TTML-first switch, the
 * official Apple Music credentials and the per-player lyric time offsets ([UniversalLyricOffset]).
 *
 * The app keeps its copy in private preferences ([UniversalFeaturePrefs]); system_server keeps
 * its own in a `/data/system` file that only system_server can read. The update broadcast is sent
 * to the `android` package only, because it can carry the account's media-user-token.
 */
internal object UniversalFeatureConfig {
    const val ACTION_UPDATE = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_UPDATE_FEATURE_CONFIG"
    const val EXTRA_TTML_FIRST = "extra_ttml_first"
    const val EXTRA_AM_AUTH = "extra_am_auth"
    /** JSON object of player package to lyric offset in milliseconds ([UniversalLyricOffset.encode]). */
    const val EXTRA_LYRIC_OFFSETS = "extra_lyric_offsets"
    /** Snapshot key: `missing`, `ok` or `rejected` (never the token itself). */
    const val SNAPSHOT_AM_STATUS = "amAuthStatus"

    private const val FILE = "/data/system/universal_features.json"

    @Volatile
    var ttmlFirst: Boolean = false
        private set

    @Volatile
    private var lyricOffsets: Map<String, Int> = emptyMap()

    @Volatile
    private var loaded = false

    /** What an update broadcast changed. */
    data class Change(val ttmlChanged: Boolean, val offsetPackages: Set<String>)

    /** system_server only: reads the stored config once and routes Apple Music state to it. */
    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val root = runCatching { JSONObject(File(FILE).readText()) }.getOrNull()
            ttmlFirst = root?.optBoolean("ttmlFirst") ?: false
            lyricOffsets = UniversalLyricOffset.decode(root?.optJSONObject("lyricOffsets")?.toString())
            val auth = AppleMusicAuth.fromJson(root?.optJSONObject("appleMusic"))
            AppleMusicAuthState.loader = { auth }
            AppleMusicAuthState.saver = { persist() }
            AppleMusicAuthState.invalidate()
            loaded = true
        }
    }

    /** system_server only: the lyric offset for [ownerPackage], 0 when none is set. */
    fun lyricOffsetMs(ownerPackage: String): Int {
        ensureLoaded()
        return lyricOffsets[ownerPackage] ?: 0
    }

    /** Applies an update broadcast. */
    fun consume(intent: Intent): Change {
        ensureLoaded()
        var ttmlChanged = false
        var offsetPackages = emptySet<String>()
        if (intent.hasExtra(EXTRA_TTML_FIRST)) {
            val value = intent.getBooleanExtra(EXTRA_TTML_FIRST, ttmlFirst)
            ttmlChanged = value != ttmlFirst
            ttmlFirst = value
        }
        intent.getStringExtra(EXTRA_AM_AUTH)?.let { encoded ->
            val incoming = AppleMusicAuth.fromJson(runCatching { JSONObject(encoded) }.getOrNull())
            val previous = AppleMusicAuthState.current
            // The developer token is public and either side may have the fresher one.
            val merged = if (incoming.developerTokenExpiry >= previous.developerTokenExpiry) incoming
            else incoming.copy(developerToken = previous.developerToken, developerTokenExpiry = previous.developerTokenExpiry)
            AppleMusicAuthState.set(merged, persist = false)
        }
        if (intent.hasExtra(EXTRA_LYRIC_OFFSETS)) {
            val incoming = UniversalLyricOffset.decode(intent.getStringExtra(EXTRA_LYRIC_OFFSETS))
            val previous = lyricOffsets
            offsetPackages = (previous.keys + incoming.keys).filterTo(HashSet()) { previous[it] != incoming[it] }
            lyricOffsets = incoming
        }
        persist()
        return Change(ttmlChanged, offsetPackages)
    }

    fun snapshotLines(): String {
        ensureLoaded()
        val auth = AppleMusicAuthState.current
        val status = if (!auth.official) "off" else if (auth.mediaUserToken.isBlank()) AppleMusicAuth.STATUS_MISSING else auth.status
        return "$SNAPSHOT_AM_STATUS=$status\n"
    }

    private fun persist() {
        runCatching {
            val root = JSONObject().apply {
                put("ttmlFirst", ttmlFirst)
                put("appleMusic", AppleMusicAuthState.current.toJson())
                put("lyricOffsets", JSONObject(UniversalLyricOffset.encode(lyricOffsets)))
            }
            val target = File(FILE)
            val temp = File("$FILE.tmp")
            temp.writeText(root.toString())
            temp.setReadable(false, false)
            temp.setReadable(true, true)
            if (!temp.renameTo(target)) target.writeText(root.toString())
        }
    }
}

/** App-process side of [UniversalFeatureConfig]. */
internal object UniversalFeaturePrefs {
    private const val PREFS = "universal_features"
    private const val KEY_TTML_FIRST = "ttml_first"
    private const val KEY_AM_AUTH = "apple_music_auth"
    private const val KEY_LYRIC_OFFSETS = "lyric_offsets"

    @Volatile
    private var appContext: Context? = null

    /** Called from Application.onCreate; Apple Music state is read lazily on first use. */
    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        AppleMusicAuthState.loader = {
            AppleMusicAuth.fromJson(
                runCatching { JSONObject(prefs(app).getString(KEY_AM_AUTH, null) ?: "{}") }.getOrNull()
            )
        }
        AppleMusicAuthState.saver = { auth -> prefs(app).edit().putString(KEY_AM_AUTH, auth.toJson().toString()).apply() }
    }

    fun ttmlFirst(context: Context): Boolean = prefs(context).getBoolean(KEY_TTML_FIRST, false)

    fun setTtmlFirst(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_TTML_FIRST, enabled).apply()
        pushToSystem(context)
    }

    fun lyricOffsets(context: Context): Map<String, Int> =
        UniversalLyricOffset.decode(prefs(context).getString(KEY_LYRIC_OFFSETS, null))

    /** Stores the offset for one player (0 removes it) and pushes all offsets to system_server. */
    fun setLyricOffset(context: Context, ownerPackage: String, offsetMs: Int) {
        val updated = lyricOffsets(context).toMutableMap()
        val value = UniversalLyricOffset.normalize(offsetMs)
        if (value == 0) updated.remove(ownerPackage) else updated[ownerPackage] = value
        prefs(context).edit().putString(KEY_LYRIC_OFFSETS, UniversalLyricOffset.encode(updated)).apply()
        pushToSystem(context)
    }

    fun updateAppleMusic(context: Context, transform: (AppleMusicAuth) -> AppleMusicAuth) {
        AppleMusicAuthState.update(transform)
        pushToSystem(context)
    }

    /** Follows the status system_server reports; a rejection there means the token expired. */
    fun onSnapshotStatus(status: String?) {
        if (status != AppleMusicAuth.STATUS_REJECTED && status != AppleMusicAuth.STATUS_NO_SUBSCRIPTION) return
        val current = AppleMusicAuthState.current
        if (current.official && current.mediaUserToken.isNotBlank() && current.status != status) {
            AppleMusicAuthState.update { it.copy(status = status) }
        }
    }

    fun pushToSystem(context: Context) {
        val app = context.applicationContext
        app.sendBroadcast(Intent(UniversalFeatureConfig.ACTION_UPDATE).apply {
            // Only system_server may receive the account token.
            setPackage("android")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            putExtra(UniversalFeatureConfig.EXTRA_TTML_FIRST, ttmlFirst(app))
            putExtra(UniversalFeatureConfig.EXTRA_AM_AUTH, AppleMusicAuthState.current.toJson().toString())
            putExtra(UniversalFeatureConfig.EXTRA_LYRIC_OFFSETS, UniversalLyricOffset.encode(lyricOffsets(app)))
        })
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
