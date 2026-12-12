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
            val root = if (file.isFile) JSONObject(file.readText()) else JSONObject()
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
}
