package io.github.andrealtb.coloroslyrics.provider.universal

import io.github.andrealtb.coloroslyrics.provider.universal.api.TtmlLyrics
import org.json.JSONObject
import java.util.Locale

/**
 * Per-player lyric time offset (#31): positive values delay the lyric.
 *
 * Some players report a position ahead of the sound they play (Amazon Music reports audio already
 * handed to its own buffer), so every lyric runs early there. The offset moves the whole lyric
 * and leaves PlaybackState alone.
 *
 * It is applied only when a payload goes into the player's metadata. Caches and in-memory
 * payloads stay unshifted, so a changed offset republishes the current track without a search.
 * Line and word stamps in the LRC lanes and `begin`/`end` in the TTML lane move together, because
 * Bridge matches TTML lines to the LRC lines by time; times shifted below zero clamp to zero.
 */
internal object UniversalLyricOffset {
    const val MIN_MS = -3_000
    const val MAX_MS = 3_000
    const val STEP_MS = 50

    /** Every LRC lane Bridge reads (`LyricInfoContract`); Universal itself writes the first four. */
    private val LRC_KEYS = listOf(
        "lyric", "rawLyric", "translationLyric", "transLyric",
        "translatedLyric", "translateLyric", "lyricTranslation", "translationLrc", "transLrc", "translation"
    )
    private const val TTML_KEY = UniversalLyricPayloadPolicy.TTML_KEY

    private val LRC_STAMP = Regex("([\\[<])(\\d{1,3}):(\\d{2})(?:([.:])(\\d{1,3}))?([\\]>])")
    private val TTML_TIME = Regex("(\\s(?:begin|end)\\s*=\\s*)([\"'])([^\"']*)\\2")

    /** Keeps a stored value inside the supported range and on the step grid. */
    fun normalize(ms: Int): Int {
        val clamped = ms.coerceIn(MIN_MS, MAX_MS)
        return Math.round(clamped / STEP_MS.toFloat()) * STEP_MS
    }

    /** The payload as published with [offsetMs]; unchanged when the offset is zero or nothing is timed. */
    fun apply(payload: String, offsetMs: Int): String {
        if (offsetMs == 0) return payload
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return payload
        if (json.optBoolean("noLyric", false)) return payload
        var changed = false
        for (key in LRC_KEYS) {
            val value = json.optString(key).takeIf { it.isNotEmpty() } ?: continue
            val shifted = shiftLrc(value, offsetMs.toLong())
            if (shifted != value) {
                json.put(key, shifted)
                changed = true
            }
        }
        json.optString(TTML_KEY).takeIf { it.isNotEmpty() }?.let { ttml ->
            val shifted = shiftTtml(ttml, offsetMs.toLong())
            if (shifted != ttml) {
                json.put(TTML_KEY, shifted)
                changed = true
            }
        }
        return if (changed) json.toString() else payload
    }

    /** Moves every `[mm:ss.xx]` and `<mm:ss.xx>` stamp, keeping each stamp's precision. */
    fun shiftLrc(text: String, offsetMs: Long): String = LRC_STAMP.replace(text) { match ->
        val (open, minutes, seconds, separator, fraction, close) = match.destructured
        val fractionMs = when (fraction.length) {
            0 -> 0L
            1 -> fraction.toLong() * 100
            2 -> fraction.toLong() * 10
            else -> fraction.toLong()
        }
        val total = (minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fractionMs + offsetMs).coerceAtLeast(0L)
        val millis = total % 1_000
        val head = String.format(Locale.ROOT, "%s%02d:%02d", open, total / 60_000, (total / 1_000) % 60)
        val tail = when (fraction.length) {
            // A stamp without a fraction gains one only when the offset needs it.
            0 -> if (millis == 0L) "" else String.format(Locale.ROOT, ".%02d", millis / 10)
            1 -> separator + (millis / 100)
            2 -> separator + String.format(Locale.ROOT, "%02d", millis / 10)
            else -> separator + String.format(Locale.ROOT, "%03d", millis)
        }
        head + tail + close
    }

    /** Moves every `begin` and `end` time, writing it back in the form it was read in. */
    fun shiftTtml(document: String, offsetMs: Long): String = TTML_TIME.replace(document) { match ->
        val (prefix, quote, value) = match.destructured
        val parsed = TtmlLyrics.parseTime(value) ?: return@replace match.value
        prefix + quote + formatTtmlTime(value.trim(), (parsed + offsetMs).coerceAtLeast(0L)) + quote
    }

    private fun formatTtmlTime(original: String, ms: Long): String {
        val seconds = ms / 1_000
        val millis = ms % 1_000
        return when {
            original.endsWith("ms") -> "${ms}ms"
            original.endsWith("s") && !original.contains(':') ->
                String.format(Locale.ROOT, "%d.%03ds", seconds, millis)
            else -> when (original.count { it == ':' }) {
                0 -> String.format(Locale.ROOT, "%d.%03d", seconds, millis)
                1 -> {
                    val padded = original.substringBefore(':').length >= 2
                    String.format(Locale.ROOT, if (padded) "%02d:%02d.%03d" else "%d:%02d.%03d", seconds / 60, seconds % 60, millis)
                }
                else -> String.format(Locale.ROOT, "%d:%02d:%02d.%03d", seconds / 3_600, (seconds / 60) % 60, seconds % 60, millis)
            }
        }
    }

    /** Stored form of the per-player offsets: a JSON object of package to milliseconds, zeros left out. */
    fun encode(offsets: Map<String, Int>): String = JSONObject().apply {
        offsets.toSortedMap().forEach { (pkg, ms) ->
            val value = normalize(ms)
            if (pkg.isNotBlank() && value != 0) put(pkg, value)
        }
    }.toString()

    fun decode(value: String?): Map<String, Int> {
        if (value.isNullOrBlank()) return emptyMap()
        val root = runCatching { JSONObject(value) }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, Int>()
        root.keys().forEach { pkg ->
            val ms = normalize(root.optInt(pkg, 0))
            if (pkg.isNotBlank() && ms != 0) result[pkg] = ms
        }
        return result
    }
}
