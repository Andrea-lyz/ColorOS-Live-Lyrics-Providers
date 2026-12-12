package io.github.andrealtb.coloroslyrics.provider.universal

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Per-song lyric time fine-tune (#31), on top of the player offset ([UniversalLyricOffset]).
 *
 * A third-party lyric can be timed against another release of the song than the one the player
 * plays, so a fine-tune belongs to one player, one track and one lyric: it is stored with the
 * player package, the manual-binding track key (`title|artist`, lowercase) and the version of the
 * lyric it was set on. Once the track gets another lyric (another source, a new search, a manual
 * pick) the fine-tune no longer applies; restoring automatic lyrics for the track removes it.
 *
 * system_server only; the file is readable by system_server alone.
 */
internal class UniversalSongOffsets(private val file: File) {
    private data class Entry(val version: String, val offsetMs: Int)

    @Volatile
    private var entries: Map<String, Entry>? = null

    /** Changes on every update, so a cached shifted payload knows when to shift again. */
    @Volatile
    var revision: Long = 0L
        private set

    /** True when [ownerPackage] has any fine-tune, so the common case skips reading the payload. */
    fun hasAny(ownerPackage: String): Boolean = load().keys.any { it.startsWith("$ownerPackage|") }

    /** The fine-tune for this player, track and lyric version; 0 when none applies. */
    fun active(ownerPackage: String, trackKey: String, version: String?): Int {
        if (version.isNullOrEmpty()) return 0
        val entry = load()[key(ownerPackage, trackKey)] ?: return 0
        return if (entry.version == version) entry.offsetMs else 0
    }

    /** Stores a fine-tune for the lyric [version] of a track; 0 removes it. */
    @Synchronized
    fun set(ownerPackage: String, trackKey: String, version: String, offsetMs: Int) {
        val value = normalize(offsetMs)
        val updated = load().toMutableMap()
        if (value == 0) updated.remove(key(ownerPackage, trackKey))
        else updated[key(ownerPackage, trackKey)] = Entry(version, value)
        commit(updated)
    }

    /** Removes the track's fine-tunes for every player; returns how many were removed. */
    @Synchronized
    fun removeTrack(trackKey: String): Int {
        val current = load()
        val updated = current.filterKeys { it.substringAfter('|') != trackKey }
        val removed = current.size - updated.size
        if (removed > 0) commit(updated)
        return removed
    }

    private fun commit(updated: Map<String, Entry>) {
        entries = updated
        revision++
        runCatching {
            val root = JSONObject()
            updated.toSortedMap().forEach { (key, entry) ->
                root.put(key, JSONObject().put("version", entry.version).put("offsetMs", entry.offsetMs))
            }
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) file.writeText(root.toString())
        }
    }

    private fun load(): Map<String, Entry> {
        entries?.let { return it }
        synchronized(this) {
            entries?.let { return it }
            val loaded = LinkedHashMap<String, Entry>()
            runCatching {
                if (!file.isFile) return@runCatching
                val root = JSONObject(file.readText())
                root.keys().forEach { key ->
                    val item = root.optJSONObject(key) ?: return@forEach
                    val version = item.optString("version")
                    val offsetMs = normalize(item.optInt("offsetMs"))
                    if (version.isNotEmpty() && offsetMs != 0 && key.contains('|')) loaded[key] = Entry(version, offsetMs)
                }
            }
            entries = loaded
            return loaded
        }
    }

    companion object {
        const val MIN_MS = -5_000
        const val MAX_MS = 5_000

        fun normalize(ms: Int): Int {
            val clamped = ms.coerceIn(MIN_MS, MAX_MS)
            return Math.round(clamped / UniversalLyricOffset.STEP_MS.toFloat()) * UniversalLyricOffset.STEP_MS
        }

        /** Same key as a manual binding: trimmed, lowercased `title|artist`. */
        fun trackKey(title: String, artist: String?): String = "${title.trim()}|${artist.orEmpty().trim()}".lowercase()

        /**
         * Fingerprint of a payload's lyric timing: its line-timed `lyric` lane without word stamps,
         * so the processing switches (word timing, translation, rawLyric) do not change it.
         * Null when the payload carries no lyric.
         */
        fun lyricVersion(payload: JSONObject?): String? {
            if (payload == null || payload.optBoolean("noLyric", false)) return null
            val lyric = UniversalLyricPayloadPolicy.stripWordTiming(payload.optString("lyric")).trim()
            if (lyric.isEmpty()) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(lyric.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        private fun key(ownerPackage: String, trackKey: String) = "$ownerPackage|$trackKey"
    }
}
