/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.kugou

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import io.github.andrealtb.coloroslyrics.provider.core.text.LyricText
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine

/**
 * Patches KuGou's own lyricInfo JSON. Official `id` / `songId` / `lyricType` stay in
 * place; `lyric`, `rawLyric` and `translationLyric` are rendered from one [LyricDocument] of
 * the sanitized lines. SystemUI lays out its rows from `lyric` while Bridge draws `rawLyric`,
 * so a row that only KuGou's own `lyric` carries (its leading "title - artist" line, promo
 * lines) would stay an empty, space-taking slot. Romaji must never enter `translationLyric`.
 * This is not a Bridge envelope.
 */
object KuGouOfficialLyricInfoEncoder {
    const val SOURCE = KuGouPlayerConstants.SOURCE_INTERNAL
    private val JSON_STRING_FIELD =
        Regex(""""([^"\\]+)":\s*"((?:\\.|[^"\\])*)"""")

    data class Encoded(
        val value: String,
        val plainLyric: String,
        val rawLyric: String,
        val translationLyric: String
    )

    fun encode(
        track: TrackIdentity,
        lines: List<RichLyricLine>,
        trackGeneration: Long,
        hostPackage: String,
        existingLyricInfo: String? = null
    ): Encoded? {
        val document = LyricDocument.of(sanitize(lines, track)) ?: return null
        val header = LyricText.metadataHeader(track.title, track.artist)
        val plainLyric = header + document.displayLrc
        val rawLyric = header + document.rawLrc
        val translationLyric = document.translationLrc
        val existing = existingLyricInfo?.trim().orEmpty()
        val songId = firstNonBlank(
            extractJsonString(existing, "songId"),
            track.id
        ).orEmpty()
        val officialId = extractJsonRaw(existing, "id") ?: "0"
        val lyricType = extractJsonRaw(existing, "lyricType") ?: "0"

        val fields = linkedMapOf(
            "id" to officialId,
            "songId" to jsonQuote(songId),
            "songName" to jsonQuote(track.title.orEmpty()),
            "artist" to jsonQuote(track.artist.orEmpty()),
            "lyricType" to lyricType,
            "lyric" to jsonQuote(plainLyric),
            "noLyric" to "false",
            "provider" to jsonQuote(hostPackage),
            "source" to jsonQuote(SOURCE),
            "trackKey" to jsonQuote(KuGouTrackIdentity.trackKey(track.title, track.artist)),
            "sessionGeneration" to trackGeneration.toString(),
            "rawLyric" to jsonQuote(rawLyric)
        )
        if (translationLyric.isNotEmpty()) {
            fields["translationLyric"] = jsonQuote(translationLyric)
        }
        return Encoded(
            value = fields.entries.joinToString(
                prefix = "{",
                postfix = "}"
            ) { "\"${it.key}\":${it.value}" },
            plainLyric = plainLyric,
            rawLyric = rawLyric,
            translationLyric = translationLyric
        )
    }

    fun sanitize(
        lines: List<RichLyricLine>,
        track: TrackIdentity
    ): List<RichLyricLine> {
        val withoutPromo = lines.filter { line ->
            !KuGouConceptLyricSanitizePolicy.shouldExcludeTimedPromoLine(line.text) &&
                !line.text.isNullOrBlank()
        }
        if (withoutPromo.size <= 1) return withoutPromo
        val first = withoutPromo.first()
        return if (first.begin <= 1_000L &&
            KuGouTrackIdentity.looksLikeMetadataLead(first.text, track.title, track.artist)
        ) {
            withoutPromo.drop(1)
        } else {
            withoutPromo
        }
    }

    private fun jsonQuote(value: String): String = "\"" + escapeJson(value) + "\""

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

    internal fun extractJsonString(json: String, key: String): String? {
        if (json.isBlank()) return null
        JSON_STRING_FIELD.findAll(json).forEach { match ->
            if (match.groupValues[1] == key) {
                return unescapeJson(match.groupValues[2])
            }
        }
        return null
    }

    internal fun extractJsonRaw(json: String, key: String): String? {
        if (json.isBlank()) return null
        val pattern = Regex(""""$key"\s*:\s*([^,}\]]+)""")
        return pattern.find(json)?.groupValues?.get(1)?.trim()
    }

    private fun unescapeJson(value: String): String = buildString(value.length) {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character != '\\' || index == value.lastIndex) {
                append(character)
                index += 1
                continue
            }
            when (value[index + 1]) {
                'n' -> append('\n')
                'r' -> append('\r')
                't' -> append('\t')
                '"' -> append('"')
                '\\' -> append('\\')
                '/' -> append('/')
                else -> append(value[index + 1])
            }
            index += 2
        }
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }
}
