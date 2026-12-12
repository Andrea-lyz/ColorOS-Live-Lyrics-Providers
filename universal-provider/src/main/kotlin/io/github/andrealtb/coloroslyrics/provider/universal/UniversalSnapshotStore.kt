package io.github.andrealtb.coloroslyrics.provider.universal

import android.util.AtomicFile
import java.io.File

internal object UniversalSnapshotStore {
    const val ACTION_SNAPSHOT_UPDATE = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_SNAPSHOT_UPDATE"
    const val ACTION_REQUEST_SNAPSHOT = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_REQUEST_SNAPSHOT"
    const val ACTION_REQUEST_PLAYER_BINDINGS_SYNC = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_REQUEST_PLAYER_BINDINGS_SYNC"
    const val ACTION_UPDATE_PLAYER_BINDINGS = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_UPDATE_PLAYER_BINDINGS"
    const val ACTION_INJECT_REAL_LYRIC = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_INJECT_REAL_LYRIC"
    const val ACTION_CLEAR_CACHE = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_CLEAR_CACHE"
    /** Clears one track's manual choice and cached lyric, then fetches it automatically again (#30). */
    const val ACTION_RESTORE_AUTO_LYRIC = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_RESTORE_AUTO_LYRIC"
    const val ACTION_UPDATE_SOURCE_CONFIG = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_UPDATE_SOURCE_CONFIG"
    /** Sets the per-song lyric fine-tune for one track and lyric version ([UniversalSongOffsets]). */
    const val ACTION_SET_SONG_OFFSET = "io.github.andrealtb.coloroslyrics.provider.universal.ACTION_SET_SONG_OFFSET"
    const val EXTRA_LYRIC_VERSION = "extra_lyric_version"
    const val EXTRA_OFFSET_MS = "extra_offset_ms"
    /** Snapshot keys for the selected track's lyric offsets and lyric version. */
    const val SNAPSHOT_PLAYER_OFFSET = "lyricOffsetPlayerMs"
    const val SNAPSHOT_SONG_OFFSET = "lyricOffsetSongMs"
    const val SNAPSHOT_LYRIC_VERSION = "lyricVersion"
    const val EXTRA_CACHED_SONGS = "extra_cached_songs"
    const val EXTRA_CACHE_CLEARED = "extra_cache_cleared"
    const val EXTRA_SOURCE_PRIORITY = "extra_source_priority"
    const val EXTRA_CONFIG_REVISION = "runtime_diagnostic_config_revision"
    const val EXTRA_WORD_TIMING_ENABLED = "extra_word_timing_enabled"
    const val EXTRA_TRANSLATION_ENABLED = "extra_translation_enabled"
    const val EXTRA_RAW_LYRIC_ENABLED = "extra_raw_lyric_enabled"
    const val EXTRA_DEBUG_ENABLED = "extra_debug_enabled"
    const val EXTRA_CLOCK_LINE_FALLBACK_ENABLED = "extra_clock_line_fallback_enabled"
    const val EXTRA_BOUND_PACKAGES = "extra_bound_packages"
    const val EXTRA_OWNER_PACKAGE = "extra_owner_package"
    const val EXTRA_GENERATION = "extra_generation"
    const val EXTRA_LYRIC_INFO = "extra_lyric_info"
    /** `title|artist`, trimmed and lowercased: the manual binding key. */
    const val EXTRA_TRACK_KEY = "extra_track_key"
    const val EXTRA_SNAPSHOT = "extra_snapshot"
    const val EXTRA_ARTWORK = "extra_artwork"
    const val EXTRA_ARTWORK_REVISION = "extra_artwork_revision"
    private const val PATH = "/data/user/0/io.github.andrealtb.coloroslyrics.provider.universal/files/p1-snapshot.txt"

    fun file(): File = File(PATH)

    private var lastWrittenText: String? = null

    fun write(text: String) {
        val target = file()
        if (text == lastWrittenText && target.isFile) return
        target.parentFile?.mkdirs()
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
            lastWrittenText = text
        } catch (error: Throwable) {
            atomic.failWrite(stream)
            throw error
        }
    }

    fun read(): String? = runCatching {
        AtomicFile(file()).readFully().toString(Charsets.UTF_8)
    }.getOrNull()
}
