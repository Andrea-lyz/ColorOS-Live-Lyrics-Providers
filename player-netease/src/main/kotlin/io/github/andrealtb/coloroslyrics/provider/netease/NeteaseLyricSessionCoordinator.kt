/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import io.github.andrealtb.coloroslyrics.provider.core.policy.TrackGenerationPolicy

/** Owns track generation, decoded publications, deduplication, and replay. */
class NeteaseLyricSessionCoordinator(
    private val hostPackage: String,
    private val processName: String
) {
    private val stateLock = Any()
    private val generationPolicy = TrackGenerationPolicy()

    @Volatile
    private var currentTrack: TrackIdentity? = null

    @Volatile
    private var currentGeneration = 0L

    private var lastEmitted: NeteasePublication? = null

    fun captureOfficial(
        snapshot: NeteaseLyricInfoReader.Snapshot,
        musicInfoPresent: Boolean,
        captureOrigin: String
    ): NeteasePublication? {
        val track = if (snapshot.track.id.isNullOrBlank()) {
            snapshot.track.copy(id = snapshot.lyricMusicId)
        } else {
            snapshot.track
        }
        NeteaseDiagnostics.info(
            area = "lyric",
            event = "LYRIC_WRITE_SEEN",
            process = processName,
            reason = when {
                snapshot.idsMatch -> "ids-match"
                !musicInfoPresent -> "lyric-only"
                else -> "id-mismatch"
            },
            session = track.id,
            message = "source=$captureOrigin ${describeSnapshot(snapshot)}"
        )
        if (musicInfoPresent && !snapshot.idsMatch) {
            NeteaseDiagnostics.info(
                area = "lyric",
                event = "LYRIC_CANDIDATE_REJECTED",
                process = processName,
                reason = "id-mismatch",
                session = track.id,
                message = describeSnapshot(snapshot)
            )
            return null
        }
        bindTrack(track, captureOrigin)
        val document = NeteaseLyricDecoder.decode(snapshot)
        if (document == null) {
            NeteaseDiagnostics.info(
                area = "lyric",
                event = "LYRIC_DECODE_EMPTY",
                process = processName,
                reason = "no-lines",
                session = track.id,
                message = describeSnapshot(snapshot)
            )
            return null
        }
        return emitLyrics(
            document = document,
            track = track,
            captureOrigin = captureOrigin,
            payloadMode = NeteasePayloadMode.OFFICIAL_APPEND
        )
    }

    fun emitConstructed(
        document: LyricDocument,
        track: TrackIdentity,
        captureOrigin: String
    ): NeteasePublication? = emitLyrics(
        document = document,
        track = track,
        captureOrigin = captureOrigin,
        payloadMode = NeteasePayloadMode.CONSTRUCTED
    )

    fun bindTrack(track: TrackIdentity, reason: String): NeteaseTrackSnapshot {
        if (track.isBlank) return currentSnapshot()
        val generation = generationPolicy.onTrackObserved(track)
        val changed: Boolean
        synchronized(stateLock) {
            changed = generation != currentGeneration || currentTrack?.id != track.id
            currentTrack = mergeTrack(currentTrack, track)
            currentGeneration = generation
            if (changed) {
                lastEmitted = null
            }
        }
        if (changed) {
            NeteaseLyricInfoPublisher.onTrackChanged(generation, track)
            NeteaseDiagnostics.info(
                area = "identity",
                event = "TRACK_BOUND",
                process = processName,
                generation = generation,
                session = track.id,
                reason = reason,
                message = "durationMs=${track.durationMs}"
            )
        }
        return currentSnapshot()
    }

    fun currentSnapshot(): NeteaseTrackSnapshot = synchronized(stateLock) {
        NeteaseTrackSnapshot(currentTrack, currentGeneration)
    }

    fun describeSnapshot(snapshot: NeteaseLyricInfoReader.Snapshot): String =
        "idsMatch=${snapshot.idsMatch} " +
            "yrc=${snapshot.yrc?.length ?: 0} lrc=${snapshot.lrc?.length ?: 0} " +
            "yrcTr=${snapshot.yrcTranslate?.length ?: 0} " +
            "lrcTr=${snapshot.lrcTranslate?.length ?: 0} " +
            threadNote()

    private fun emitLyrics(
        document: LyricDocument,
        track: TrackIdentity,
        captureOrigin: String,
        payloadMode: NeteasePayloadMode
    ): NeteasePublication? {
        if (track.isBlank) {
            NeteaseDiagnostics.info(
                area = "lyric",
                event = "LYRIC_EMIT_SKIPPED",
                process = processName,
                reason = "blank-track",
                session = track.id,
                message = "rows=${document.rows.size} ${threadNote()}"
            )
            return null
        }
        val snapshot = currentSnapshot()
        if (snapshot.generation <= 0L) {
            NeteaseDiagnostics.info(
                area = "lyric",
                event = "LYRIC_EMIT_SKIPPED",
                process = processName,
                reason = "no-generation",
                session = track.id,
                message = threadNote()
            )
            return null
        }
        val boundId = snapshot.track?.id
        if (!track.id.isNullOrBlank() && !boundId.isNullOrBlank() && track.id != boundId) {
            NeteaseDiagnostics.info(
                area = "lyric",
                event = "LYRIC_CANDIDATE_REJECTED",
                process = processName,
                generation = snapshot.generation,
                reason = "foreign",
                session = track.id,
                message = "boundPresent=${!boundId.isNullOrBlank()} ${threadNote()}"
            )
            return null
        }
        val publication = NeteasePublication(
            track,
            document,
            snapshot.generation,
            captureOrigin,
            payloadMode
        )
        synchronized(stateLock) {
            val last = lastEmitted
            if (last != null &&
                last.generation == publication.generation &&
                last.track.id == track.id &&
                last.document == document
            ) {
                NeteaseDiagnostics.info(
                    area = "lyric",
                    event = "LYRIC_EMIT_REUSED",
                    process = processName,
                    generation = snapshot.generation,
                    session = track.id,
                    reason = captureOrigin,
                    message = "rows=${document.rows.size} ${threadNote()}"
                )
                return publication
            }
            lastEmitted = publication
        }
        NeteaseLyricInfoPublisher.onLyricReady(publication)
        val replayed = runCatching {
            NeteaseLyricInfoPublisher.replayIfNeeded(hostPackage)
        }.onFailure { error ->
            NeteaseDiagnostics.error(
                area = "publisher",
                event = "REPLAY_FAILED",
                process = processName,
                message = "generation=${snapshot.generation} ${error.message}",
                throwable = error
            )
        }.getOrDefault(false)
        NeteaseDiagnostics.info(
            area = "publisher",
            event = if (replayed) "NATIVE_LYRICINFO_PATCHED" else "LYRIC_READY_WAITING_HOST",
            process = processName,
            generation = snapshot.generation,
            session = track.id,
            message = "source=${payloadMode.source} capture=$captureOrigin rows=${document.rows.size} " +
                "translated=${document.translatedRowCount} replay=$replayed " +
                threadNote()
        )
        return publication
    }

    private fun mergeTrack(current: TrackIdentity?, incoming: TrackIdentity): TrackIdentity {
        if (current == null) return incoming
        return TrackIdentity(
            id = firstNonBlank(incoming.id, current.id),
            title = firstNonBlank(incoming.title, current.title),
            artist = firstNonBlank(incoming.artist, current.artist),
            album = firstNonBlank(incoming.album, current.album),
            durationMs = if (incoming.durationMs > 0L) incoming.durationMs else current.durationMs
        )
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }

    private fun threadNote(): String = "tid=" + android.os.Process.myTid()
}

data class NeteaseTrackSnapshot(
    val track: TrackIdentity?,
    val generation: Long
)
