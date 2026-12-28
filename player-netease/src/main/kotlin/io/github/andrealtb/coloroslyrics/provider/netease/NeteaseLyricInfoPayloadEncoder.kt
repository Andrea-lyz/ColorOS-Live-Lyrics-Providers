/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Encodes both native-append and constructed NetEase lyricInfo payloads.
 * The explicit mode owns the JSON source; capture labels cannot change it. Identity fields
 * NetEase wrote itself are preserved. The lyric lanes always come from one
 * [NeteaseLyricDocument]; NetEase's own `lyric` is its LRC document, which does not share a
 * timeline or spelling with YRC and must not be mixed with it.
 * Romaji never enters the translation lane. This is not a Bridge envelope.
 */
object NeteaseLyricInfoPayloadEncoder {
    private val MODULE_SOURCES = NeteasePayloadMode.entries.map { it.source }

    data class Encoded(
        val value: String,
        val displayLyric: String,
        val rawLyric: String,
        val translationLyric: String
    )

    fun encode(
        track: TrackIdentity,
        document: NeteaseLyricDocument,
        trackGeneration: Long,
        hostPackage: String,
        existingLyricInfo: String? = null,
        mode: NeteasePayloadMode
    ): Encoded {
        val existing = parseFields(existingLyricInfo)
        val header = metadataHeader(track)
        val displayLyric = header + document.displayLrc
        val rawLyric = header + document.rawLrc
        val translationLyric = document.translationLrc
        val payload = buildJsonObject {
            put("lyric", displayLyric)
            put("songName", firstNonBlank(existing.string("songName"), track.title))
            put("artist", firstNonBlank(existing.string("artist"), track.artist))
            put("album", firstNonBlank(existing.string("album"), track.album))
            put("songId", firstNonBlank(existing.string("songId"), track.id))
            put("provider", hostPackage)
            put("source", mode.source)
            put("sessionGeneration", trackGeneration)
            put("rawLyric", rawLyric)
            if (translationLyric.isNotEmpty()) put("translationLyric", translationLyric)
        }
        return Encoded(
            value = payload.toString(),
            displayLyric = displayLyric,
            rawLyric = rawLyric,
            translationLyric = translationLyric
        )
    }

    private fun metadataHeader(track: TrackIdentity): String = buildString {
        val title = NeteaseLyricText.clean(track.title)
        val artist = NeteaseLyricText.clean(track.artist)
        if (title.isNotEmpty()) append("[ti:").append(title).append("]\n")
        if (artist.isNotEmpty()) append("[ar:").append(artist).append("]\n")
    }

    fun isOfficialAppend(existing: String?): Boolean =
        parseFields(existing).string("source") == NeteasePayloadMode.OFFICIAL_APPEND.source

    fun isModulePayload(existing: String?): Boolean =
        parseFields(existing).string("source") in MODULE_SOURCES

    fun isAppendForTrack(existing: String?, track: TrackIdentity): Boolean {
        val fields = parseFields(existing)
        return fields.string("source") == NeteasePayloadMode.OFFICIAL_APPEND.source &&
            isPayloadForTrack(fields, track)
    }

    fun isModulePayloadForTrack(existing: String?, track: TrackIdentity): Boolean {
        val fields = parseFields(existing)
        return fields.string("source") in MODULE_SOURCES && isPayloadForTrack(fields, track)
    }

    private fun isPayloadForTrack(fields: JsonObject?, track: TrackIdentity): Boolean {
        if (track.title.isNullOrBlank()) return false
        val payloadId = fields.string("songId")
        if (!payloadId.isNullOrBlank() &&
            !track.id.isNullOrBlank() &&
            payloadId != track.id
        ) {
            return false
        }
        if (!sameIdentityText(fields.string("songName"), track.title)) return false
        val payloadArtist = fields.string("artist")
        return payloadArtist.isNullOrBlank() ||
            track.artist.isNullOrBlank() ||
            sameIdentityText(payloadArtist, track.artist)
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

    private fun sameIdentityText(first: String?, second: String?): Boolean {
        fun normalize(value: String?): String = NeteaseLyricText.clean(value).lowercase()
        return normalize(first) == normalize(second)
    }
}
