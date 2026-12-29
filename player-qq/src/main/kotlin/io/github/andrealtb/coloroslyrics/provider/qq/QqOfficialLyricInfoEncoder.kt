/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.qq

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Patches QQ's own lyricInfo JSON. Official `id` / `songId` / `songName` / `artist` /
 * `lyricType` / `noLyric` stay; `lyric`, `rawLyric`, `translationLyric` and `transLyric` all
 * come from one [LyricDocument]. Romaji must never enter the translation lane. This is not
 * a Bridge envelope.
 *
 * QQ's JSON writer escapes U+2000..U+20FF (curly quotes, `…`, `―`) as `\uXXXX`, so the host
 * fields need a real JSON parser.
 */
object QqOfficialLyricInfoEncoder {
    const val SOURCE = QqPlayerConstants.SOURCE_INTERNAL

    data class Encoded(
        val value: String,
        val displayLyric: String,
        val rawLyric: String,
        val translationLyric: String
    )

    fun encode(
        track: TrackIdentity,
        document: LyricDocument,
        trackGeneration: Long,
        hostPackage: String,
        existingLyricInfo: String? = null
    ): Encoded {
        val existing = parseFields(existingLyricInfo)
        val displayLyric = document.displayLrc
        val rawLyric = document.rawLrc
        val translationLyric = document.translationLrc
        val payload = buildJsonObject {
            put("id", existing?.get("id") ?: JsonPrimitive(0))
            put(
                "songId",
                firstNonBlank((existing?.get("songId") as? JsonPrimitive)?.contentOrNull, track.id)
            )
            put("songName", firstNonBlank(existing.string("songName"), track.title))
            put("artist", firstNonBlank(existing.string("artist"), track.artist))
            put("lyricType", existing?.get("lyricType") ?: JsonPrimitive(0))
            put("lyric", displayLyric)
            put("noLyric", existing?.get("noLyric") ?: JsonPrimitive(false))
            put("provider", hostPackage)
            put("source", SOURCE)
            put("sessionGeneration", trackGeneration)
            put("rawLyric", rawLyric)
            if (translationLyric.isNotEmpty()) {
                put("translationLyric", translationLyric)
                put("transLyric", translationLyric)
            }
        }
        return Encoded(
            value = payload.toString(),
            displayLyric = displayLyric,
            rawLyric = rawLyric,
            translationLyric = translationLyric
        )
    }

    internal fun extractJsonString(json: String, key: String): String? =
        parseFields(json).string(key)

    private fun parseFields(json: String?): JsonObject? {
        if (json.isNullOrBlank()) return null
        return runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()
    }

    private fun JsonObject?.string(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }.orEmpty()
}
