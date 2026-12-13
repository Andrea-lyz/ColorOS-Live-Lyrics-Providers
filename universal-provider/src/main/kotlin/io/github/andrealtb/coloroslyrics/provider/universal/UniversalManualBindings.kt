package io.github.andrealtb.coloroslyrics.provider.universal

import org.json.JSONObject
import java.io.File

/**
 * system_server copy of the lyrics the user chose by hand, keyed by `title|artist` (lowercase).
 * A chosen lyric and a confirmed "no lyric" both live here and win over the automatic cache.
 */
internal object UniversalManualBindings {
    const val SYSTEM_PATH = "/data/system/universal_manual_bindings.json"

    @Synchronized
    fun get(key: String, file: File = File(SYSTEM_PATH)): String? {
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()).optString(key).takeIf { it.isNotBlank() } }.getOrNull()
    }

    @Synchronized
    fun put(key: String, lyricInfoJson: String, file: File = File(SYSTEM_PATH)) {
        runCatching {
            val root = if (file.isFile) {
                runCatching { JSONObject(file.readText()) }.getOrNull() ?: JSONObject()
            } else {
                JSONObject()
            }
            root.put(key, lyricInfoJson)
            file.writeText(root.toString())
        }
    }

    /** Returns true when a binding was removed (#30). */
    @Synchronized
    fun remove(key: String, file: File = File(SYSTEM_PATH)): Boolean {
        if (!file.isFile) return false
        return runCatching {
            val root = JSONObject(file.readText())
            if (!root.has(key)) return@runCatching false
            root.remove(key)
            file.writeText(root.toString())
            true
        }.getOrDefault(false)
    }

    /** Removes every manual lyric binding and confirmed "no lyric" entry; returns the cleared count. */
    @Synchronized
    fun clear(file: File = File(SYSTEM_PATH)): Int {
        if (!file.isFile) return 0
        val count = runCatching { JSONObject(file.readText()).length() }.getOrDefault(0)
        // Truncate to an empty object first so a directory that denies unlink still clears every entry.
        runCatching { file.writeText("{}") }
        runCatching { file.delete() }
        return count
    }
}
