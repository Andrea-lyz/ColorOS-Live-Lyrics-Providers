/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.core.publisher

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import io.github.andrealtb.coloroslyrics.provider.core.text.LyricText
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine

/** Encodes a constructed `lyricInfo`; every lyric lane comes from one [LyricDocument]. */
object ColorOSLyricJsonEncoder {

    const val METADATA_KEY_LYRIC_INFO = "lyricInfo"

    data class EncodedPayload(
        val jsonValue: String,
        val plainLyric: String,
        val rawLyric: String,
        val translationLyric: String
    )

    fun encode(
        track: TrackIdentity,
        lines: List<RichLyricLine>,
        trackGeneration: Long,
        playerPackage: String,
        ttml: String? = null
    ): EncodedPayload? {
        val document = LyricDocument.of(lines) ?: return null
        val header = LyricText.metadataHeader(track.title, track.artist)
        val plainLyric = header + document.displayLrc
        val rawLyric = header + document.rawLrc
        val translationLyric = document.translationLrc

        val fields = mutableListOf(
            jsonStringField("songName", track.title.orEmpty()),
            jsonStringField("artist", track.artist.orEmpty()),
            jsonStringField("songId", track.id.orEmpty()),
            "\"lyricType\":0",
            jsonStringField("id", ""),
            jsonStringField("lyric", plainLyric),
            "\"noLyric\":false",
            jsonStringField("provider", playerPackage),
            jsonStringField("source", "$playerPackage-v5"),
            jsonStringField("trackKey", track.buildStableKey()),
            "\"sessionGeneration\":$trackGeneration",
            jsonStringField("rawLyric", rawLyric)
        )
        if (translationLyric.isNotEmpty()) fields += jsonStringField("translationLyric", translationLyric)
        // Optional lane: the Bridge reads duet sides and background vocals from it. Everything
        // above stays complete without it, so older Bridges and SystemUI are unaffected.
        if (!ttml.isNullOrBlank()) fields += jsonStringField("ttml", ttml)

        return EncodedPayload(
            jsonValue = fields.joinToString(prefix = "{", postfix = "}"),
            plainLyric = plainLyric,
            rawLyric = rawLyric,
            translationLyric = translationLyric
        )
    }

    private fun jsonStringField(name: String, value: String): String =
        "\"" + escapeJson(name) + "\":\"" + escapeJson(value) + "\""

    private fun escapeJson(value: String): String = buildString(value.length + 16) {
        value.forEach { character ->
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u")
                    append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
    }
}
