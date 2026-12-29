/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.text.LyricText
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.LrcParser
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricLine
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import io.github.andrealtb.coloroslyrics.provider.parser.yrc.YrcParser
import kotlin.math.abs

/**
 * Turns one NetEase snapshot into the document that is published. Exactly one timeline is
 * chosen: YRC when it has visible rows, as in NetEase's own player, otherwise LRC. The
 * translation written for that timeline is preferred over the one written for the other.
 */
object NeteaseLyricDecoder {
    private const val MAX_ALIGN_MS = 1_500L
    private val YRC_HEADER = Regex("""\[\s*-?\d+\s*,\s*\d+\s*]""")

    /** Returns null when the snapshot has no visible lyric. */
    fun decode(snapshot: NeteaseLyricInfoReader.Snapshot): LyricDocument? {
        val wordTimed = parseYrc(snapshot.yrc)
        val lines = if (wordTimed.isNotEmpty()) {
            mergeTranslation(
                wordTimed,
                parseTranslation(snapshot.yrcTranslate, snapshot.lrcTranslate)
            )
        } else {
            mergeTranslation(
                parseLrc(snapshot.lrc),
                parseTranslation(snapshot.lrcTranslate, snapshot.yrcTranslate)
            )
        }
        return LyricDocument.of(lines)
    }

    /** Rows of [preferred], or of [fallback] when [preferred] has no visible row. */
    fun parseTranslation(preferred: String?, fallback: String?): List<RichLyricLine> =
        parseTranslationLane(preferred).ifEmpty { parseTranslationLane(fallback) }

    fun mergeTranslation(
        primary: List<RichLyricLine>,
        translation: List<RichLyricLine>
    ): List<RichLyricLine> {
        if (primary.isEmpty() || translation.isEmpty()) return primary
        var transIndex = 0
        return primary.mapIndexed { index, line ->
            val window = alignmentWindowMs(primary, index)
            val earliestPrimary = alignTimes(line).min()
            while (transIndex < translation.size &&
                alignTimes(translation[transIndex]).all { it < earliestPrimary - window }
            ) {
                transIndex += 1
            }
            val candidate = translation.getOrNull(transIndex) ?: return@mapIndexed line
            if (!isTimeMatch(line, candidate, window)) {
                return@mapIndexed line
            }
            transIndex += 1
            line.copy(secondary = candidate.text)
        }
    }

    fun looksLikeYrc(raw: String): Boolean = YRC_HEADER.containsMatchIn(raw)

    private fun parseTranslationLane(raw: String?): List<RichLyricLine> = when {
        raw.isNullOrBlank() -> emptyList()
        looksLikeYrc(raw) -> parseYrc(raw).map { it.copy(words = null) }
        else -> parseLrc(raw)
    }

    private fun parseYrc(raw: String?): List<RichLyricLine> =
        YrcParser.parse(raw).filter(::isVisible)

    private fun parseLrc(raw: String?): List<RichLyricLine> =
        LrcParser.parse(raw).lines.map(::toRich).filter(::isVisible)

    private fun isVisible(line: RichLyricLine): Boolean =
        LyricText.clean(line.text).isNotEmpty()

    private fun toRich(line: LyricLine): RichLyricLine = RichLyricLine(
        begin = line.begin,
        end = line.end,
        duration = line.duration,
        text = line.text
    )

    private fun alignTimes(line: RichLyricLine): LongArray {
        val firstWord = line.words?.firstOrNull()?.begin
        return if (firstWord != null && firstWord != line.begin) {
            longArrayOf(line.begin, firstWord)
        } else {
            longArrayOf(line.begin)
        }
    }

    private fun singingTime(line: RichLyricLine): Long =
        line.words?.firstOrNull()?.begin ?: line.begin

    private fun isTimeMatch(
        primary: RichLyricLine,
        translation: RichLyricLine,
        window: Long
    ): Boolean {
        val primaryTimes = alignTimes(primary)
        val translationTimes = alignTimes(translation)
        return primaryTimes.any { primaryTime ->
            translationTimes.any { translationTime ->
                abs(primaryTime - translationTime) <= window
            }
        }
    }

    private fun alignmentWindowMs(primary: List<RichLyricLine>, index: Int): Long {
        val singing = singingTime(primary[index])
        val neighborDistances = listOfNotNull(
            primary.getOrNull(index - 1)?.let { singingTime(it) },
            primary.getOrNull(index + 1)?.let { singingTime(it) }
        ).map { abs(it - singing) }
        return neighborDistances.minOrNull()
            ?.div(2)
            ?.coerceAtMost(MAX_ALIGN_MS)
            ?: MAX_ALIGN_MS
    }
}
