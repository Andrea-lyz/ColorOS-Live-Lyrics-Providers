/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.kuwo

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.text.LyricText
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.lyric.model.RichLyricLine as KuWoLyricLine

/**
 * Builds the lyricInfo object that KuWo's own MediaSession publishes to ColorOS SystemUI.
 * The Provider owns this payload; it is deliberately independent from the Bridge's external
 * lyric protocol so a 3.7.3 Bridge can consume it through the normal native media path. Every
 * lyric lane is rendered from one [LyricDocument].
 */
object KuWoOfficialLyricInfoEncoder {
    const val METADATA_KEY_LYRIC_INFO = "lyricInfo"

    // This payload is written by KuWo's own MediaSession path. Do not mark it as the Bridge
    // module envelope: Bridge uses that marker to enter the external-provider handoff path,
    // which can make SystemUI rebuild the lyric surface while the same-track list is transiently
    // empty and switch the media card back to its solid-color album-art state.
    private const val PROVIDER = "cn.kuwo.player"
    // Keep the source value used by the former Bridge-side native encoder. It is metadata
    // provenance, not an external-provider broadcast identity.
    private const val SOURCE = "kuwo-internal"
    private val WHITESPACE_REGEX = Regex("\\s+")

    data class Encoded(
        val value: String,
        val plainLyric: String,
        val rawLyric: String,
        val translationLyric: String
    )

    fun encode(song: Song?, trackGeneration: Long): Encoded? {
        if (song == null) return null
        val document = LyricDocument.of(song.lyrics.orEmpty().map(::toRichLine)) ?: return null
        val header = LyricText.metadataHeader(song.name, song.artist)
        val plainLyric = header + document.displayLrc
        val rawLyric = header + document.rawLrc
        val translationLyric = document.translationLrc
        val fields = mutableListOf(
            jsonStringField("songName", song.name.orEmpty()),
            jsonStringField("artist", song.artist.orEmpty()),
            jsonStringField("songId", song.id.orEmpty()),
            "\"lyricType\":0",
            // KuWo's native encoder leaves the lyric-record id empty; songId carries the
            // MediaSession track identity. Keep that distinction instead of reusing rid twice.
            jsonStringField("id", ""),
            jsonStringField("lyric", plainLyric),
            "\"noLyric\":false",
            jsonStringField("provider", PROVIDER),
            jsonStringField("source", SOURCE),
            jsonStringField("trackKey", TrackKey.key(song.name, song.artist)),
            "\"sessionGeneration\":" + trackGeneration,
            jsonStringField("rawLyric", rawLyric)
        )
        if (translationLyric.isNotEmpty()) {
            fields += jsonStringField("translationLyric", translationLyric)
        }
        return Encoded(
            value = fields.joinToString(prefix = "{", postfix = "}"),
            plainLyric = plainLyric,
            rawLyric = rawLyric,
            translationLyric = translationLyric
        )
    }

    private fun toRichLine(line: KuWoLyricLine): RichLyricLine = RichLyricLine(
        begin = line.begin,
        end = line.end,
        duration = line.duration,
        text = line.text,
        words = line.words?.map { LyricWord(it.begin, it.end, it.duration, it.text) },
        secondary = line.translation
    )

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

    private object TrackKey {
        fun key(title: String?, artist: String?): String {
            return listOf(title.orEmpty(), artist.orEmpty())
                .joinToString("|") { it.trim().lowercase().replace(WHITESPACE_REGEX, " ") }
        }
    }
}
