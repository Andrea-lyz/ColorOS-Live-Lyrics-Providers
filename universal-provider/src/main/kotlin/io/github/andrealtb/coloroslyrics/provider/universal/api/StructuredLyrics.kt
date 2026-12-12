package io.github.andrealtb.coloroslyrics.provider.universal.api

internal data class TimedWord(val startMs: Long, val endMs: Long, val text: String)
internal data class TimedLine(val startMs: Long, val endMs: Long, val words: List<TimedWord>) {
    val text: String get() = words.joinToString("") { it.text }
}

internal object StructuredLyrics {
    private val QRC_XML = Regex("""LyricContent\s*=\s*"([\s\S]*?)"(?=\s*/?>)""")
    private val META = Regex("""^\[(\w+):([^]]*)]$""")
    private val QRC_LINE = Regex("""^\[\s*(\d+)\s*,\s*(\d+)\s*](.*)$""")
    private val QRC_WORD = Regex("""((?:(?!\(\s*\d+\s*,\s*\d+\s*\)).)*)\(\s*(\d+)\s*,\s*(\d+)\s*\)""")
    private val YRC_LINE = Regex("""^\[\s*(\d+)\s*,\s*(\d+)\s*](.*)$""")
    private val YRC_WORD = Regex("""\(\s*(\d+)\s*,\s*(\d+)\s*,\s*\d+\s*\)([^()]*)""")
    private val LRC_TIME = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    fun parseQrc(text: String?): List<TimedLine> {
        if (text.isNullOrBlank()) return emptyList()
        var content: String = text
        QRC_XML.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            content = raw.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")
        }
        val result = mutableListOf<TimedLine>()
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || META.matches(line)) return@forEach
            val match = QRC_LINE.matchEntire(line) ?: return@forEach
            val start = match.groupValues[1].toLongOrNull() ?: return@forEach
            val duration = match.groupValues[2].toLongOrNull() ?: 0L
            val end = start + duration
            val body = match.groupValues[3]
            val words = mutableListOf<TimedWord>()
            val matches = QRC_WORD.findAll(body).toList()
            matches.forEachIndexed { index, word ->
                val wordStart = word.groupValues[2].toLongOrNull() ?: start
                val wordDur = word.groupValues[3].toLongOrNull() ?: 0L
                // A zero duration means "until the next word" (Lyrico QQ plugin), not an instant.
                val wordEnd = if (wordDur > 0L) {
                    wordStart + wordDur
                } else {
                    matches.getOrNull(index + 1)?.groupValues?.get(2)?.toLongOrNull() ?: end
                }
                words += TimedWord(wordStart, wordEnd.coerceAtLeast(wordStart), word.groupValues[1])
            }
            if (words.isEmpty() && body.isNotBlank()) {
                words += TimedWord(start, end, body)
            }
            if (words.isNotEmpty()) result += TimedLine(start, end, words)
        }
        return result.sortedBy { it.startMs }
    }

    fun parseYrc(text: String?): List<TimedLine> {
        if (text.isNullOrBlank()) return emptyList()
        val result = mutableListOf<TimedLine>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            val match = YRC_LINE.matchEntire(line) ?: return@forEach
            val start = match.groupValues[1].toLongOrNull() ?: return@forEach
            val duration = match.groupValues[2].toLongOrNull() ?: 0L
            val end = start + duration
            val body = match.groupValues[3]
            val words = mutableListOf<TimedWord>()
            YRC_WORD.findAll(body).forEach { word ->
                val wordStart = word.groupValues[1].toLongOrNull() ?: start
                val wordDur = word.groupValues[2].toLongOrNull() ?: 0L
                words += TimedWord(wordStart, wordStart + wordDur, word.groupValues[3])
            }
            if (words.isEmpty() && body.isNotBlank()) {
                words += TimedWord(start, end, body)
            }
            if (words.isNotEmpty()) result += TimedLine(start, end, words)
        }
        return result.sortedBy { it.startMs }
    }

    fun parseLrc(text: String?): List<TimedLine> {
        if (text.isNullOrBlank()) return emptyList()
        val timed = mutableListOf<Pair<Long, String>>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || META.matches(line)) return@forEach
            val matches = LRC_TIME.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            val last = matches.last()
            val content = line.substring(last.range.last + 1).trim()
            if (content.isEmpty() || content == "//") return@forEach
            matches.forEach { match ->
                timed += lrcTimeMs(match) to content
            }
        }
        timed.sortBy { it.first }
        return timed.mapIndexed { index, item ->
            val end = timed.getOrNull(index + 1)?.first?.minus(10)?.coerceAtLeast(item.first) ?: (item.first + 3000)
            TimedLine(item.first, end, listOf(TimedWord(item.first, end, item.second)))
        }
    }

    fun merge(original: List<TimedLine>, translation: List<TimedLine>): List<Pair<TimedLine, String>> {
        if (original.isEmpty()) return emptyList()
        val sorted = translation.filter { !isCreditOrMeta(it.text) }.sortedBy { it.startMs }
        val sungIdx = original.indices.filter { !isCreditOrMeta(original[it].text) }
        if (sungIdx.isEmpty() || sorted.isEmpty()) {
            return original.map { it to "" }
        }

        val windows = LongArray(sungIdx.size) { pos -> alignmentWindow(original, sungIdx, pos) }
        val dp = alignByTimestamp(original, sungIdx, sorted, windows)

        if (sungIdx.size == sorted.size) {
            val directMatches = sungIdx.indices.count { i ->
                timestampDistance(original[sungIdx[i]], sorted[i]) <= windows[i]
            }
            val shiftedBeforeSung = sungIdx.first() > 0 &&
                sorted.indices.all { i -> sorted[i].startMs < original[sungIdx[i]].startMs }
            if (directMatches == 0 && (dp.matchedCount == 0 || shiftedBeforeSung)) {
                val byIndex = HashMap<Int, String>(sungIdx.size)
                sungIdx.forEachIndexed { i, origIdx ->
                    byIndex[origIdx] = sorted[i].text.trim()
                }
                return original.mapIndexed { index, line -> line to (byIndex[index] ?: "") }
            }
        }

        return original.mapIndexed { index, line -> line to dp.assigned[index] }
    }

    private data class AlignmentResult(
        val assigned: List<String>,
        val matchedCount: Int
    )

    private fun alignByTimestamp(
        original: List<TimedLine>,
        sungIdx: List<Int>,
        sorted: List<TimedLine>,
        windows: LongArray
    ): AlignmentResult {
        val sourceCount = sungIdx.size
        val transCount = sorted.size
        if (sourceCount.toLong() * transCount.toLong() > MAX_DP_CELLS) {
            return alignByTimestampLinear(original, sungIdx, sorted, windows)
        }

        val matchedCounts = Array(sourceCount + 1) { IntArray(transCount + 1) }
        val timestampCosts = Array(sourceCount + 1) { LongArray(transCount + 1) }
        val steps = Array(sourceCount + 1) { ByteArray(transCount + 1) }

        for (s in 1..sourceCount) {
            steps[s][0] = DP_SKIP_SOURCE
        }
        for (t in 1..transCount) {
            steps[0][t] = DP_SKIP_TRANSLATION
        }

        for (s in 1..sourceCount) {
            val sourceLine = original[sungIdx[s - 1]]
            val window = windows[s - 1]
            for (t in 1..transCount) {
                var bestCount = matchedCounts[s - 1][t]
                var bestCost = timestampCosts[s - 1][t]
                var bestStep = DP_SKIP_SOURCE

                val skipTransCount = matchedCounts[s][t - 1]
                val skipTransCost = timestampCosts[s][t - 1]
                if (isBetterAlignment(skipTransCount, skipTransCost, bestCount, bestCost)) {
                    bestCount = skipTransCount
                    bestCost = skipTransCost
                    bestStep = DP_SKIP_TRANSLATION
                }

                val delta = timestampDistance(sourceLine, sorted[t - 1])
                if (delta <= window) {
                    val matchCount = matchedCounts[s - 1][t - 1] + 1
                    val matchCost = timestampCosts[s - 1][t - 1] + delta
                    if (isBetterAlignment(matchCount, matchCost, bestCount, bestCost)) {
                        bestCount = matchCount
                        bestCost = matchCost
                        bestStep = DP_MATCH
                    }
                }

                matchedCounts[s][t] = bestCount
                timestampCosts[s][t] = bestCost
                steps[s][t] = bestStep
            }
        }

        val assigned = MutableList(original.size) { "" }
        var s = sourceCount
        var t = transCount
        while (s > 0 && t > 0) {
            when (steps[s][t]) {
                DP_MATCH -> {
                    assigned[sungIdx[s - 1]] = sorted[t - 1].text.trim()
                    s -= 1
                    t -= 1
                }
                DP_SKIP_SOURCE -> s -= 1
                else -> t -= 1
            }
        }
        return AlignmentResult(assigned = assigned, matchedCount = matchedCounts[sourceCount][transCount])
    }

    private fun alignByTimestampLinear(
        original: List<TimedLine>,
        sungIdx: List<Int>,
        sorted: List<TimedLine>,
        windows: LongArray
    ): AlignmentResult {
        val assigned = MutableList(original.size) { "" }
        var matched = 0
        var transIndex = 0
        for (pos in sungIdx.indices) {
            val origIdx = sungIdx[pos]
            val sourceLine = original[origIdx]
            val window = windows[pos]
            val earliest = minOf(sourceLine.startMs, sourceLine.words.firstOrNull()?.startMs ?: sourceLine.startMs)
            while (transIndex < sorted.size && sorted[transIndex].startMs < earliest - window) {
                transIndex += 1
            }
            var bestIdx = -1
            var bestDelta = Long.MAX_VALUE
            var probe = transIndex
            while (probe < sorted.size) {
                val delta = timestampDistance(sourceLine, sorted[probe])
                if (delta <= window && delta < bestDelta) {
                    bestDelta = delta
                    bestIdx = probe
                } else if (sorted[probe].startMs > sourceLine.startMs + window && delta > window) {
                    break
                }
                probe += 1
            }
            if (bestIdx >= 0) {
                assigned[origIdx] = sorted[bestIdx].text.trim()
                matched += 1
                transIndex = bestIdx + 1
            }
        }
        return AlignmentResult(assigned = assigned, matchedCount = matched)
    }

    private fun isBetterAlignment(
        candidateCount: Int,
        candidateCost: Long,
        currentCount: Int,
        currentCost: Long
    ): Boolean = candidateCount > currentCount ||
        (candidateCount == currentCount && candidateCost < currentCost)

    private fun timestampDistance(orig: TimedLine, trans: TimedLine): Long {
        val lineDelta = kotlin.math.abs(orig.startMs - trans.startMs)
        val firstWordStart = orig.words.firstOrNull()?.startMs ?: return lineDelta
        return minOf(lineDelta, kotlin.math.abs(firstWordStart - trans.startMs))
    }

    fun isCreditOrMeta(text: String): Boolean {
        val trimmed = text.trim()
        val normalized = trimmed.lowercase().replace("\uFF1A", ":")
        if (normalized.isEmpty() || normalized == "//") return true
        if (TRACK_HEADER.matches(trimmed)) return true
        if (COPYRIGHT_OR_NOTICE.containsMatchIn(normalized)) return true
        if (SHORT_CREDIT_LABEL.containsMatchIn(normalized)) return true
        return CREDIT_PREFIXES.any { prefix ->
            normalized.startsWith(prefix) ||
                normalized.startsWith("$prefix:") ||
                normalized.startsWith("$prefix :")
        }
    }

    private fun alignmentWindow(original: List<TimedLine>, sungIdx: List<Int>, pos: Int): Long {
        val current = original[sungIdx[pos]].startMs
        val neighbors = listOfNotNull(
            sungIdx.getOrNull(pos - 1)?.let { original[it].startMs },
            sungIdx.getOrNull(pos + 1)?.let { original[it].startMs }
        ).map { kotlin.math.abs(it - current) }.filter { it > 0L }
        return neighbors.minOrNull()?.div(2)?.coerceAtMost(MAX_ALIGNMENT_WINDOW_MS)
            ?: MAX_ALIGNMENT_WINDOW_MS
    }

    private const val MAX_ALIGNMENT_WINDOW_MS = 1_500L
    private const val MAX_DP_CELLS = 1_000_000L
    private const val DP_SKIP_SOURCE: Byte = 1
    private const val DP_SKIP_TRANSLATION: Byte = 2
    private const val DP_MATCH: Byte = 3

    private val TRACK_HEADER = Regex("^.{1,80}\\s[-–—]\\s.{1,80}$")

    private val COPYRIGHT_OR_NOTICE = Regex(
        """(?:享有)?本翻译作品(?:的)?著作权|(?:tme|腾讯音乐)\s*享有本.*著作权|翻译作品(?:的)?著作权|(?:著作权|版权)归.{0,24}所有|未经著作权人|未经许可[,，\s]*不得翻唱|此歌曲为没有填词的纯音乐|^纯音乐[,，\s]*请(?:您)?欣赏$|(?:本翻译|本歌词|此翻译)由.{0,24}(?:翻译|生成|提供)|听歌就在.*酷狗|qq音乐.*听歌|网易云音乐.*特别呈现""",
        RegexOption.IGNORE_CASE
    )

    private val CREDIT_PREFIXES = listOf(
        "作词", "作曲", "编曲", "制作人", "混音", "母带", "录音", "合声", "和声",
        "出品", "监制", "统筹", "编程", "词曲",
        "written by", "produced by", "co-produced by", "composed by", "arranged by",
        "lyrics by", "music by", "mixed by", "mastered by", "recorded by",
        "engineered by", "vocals by", "background vocals by", "backing vocals by",
        "performed by", "translated by", "translation by"
    )

    /**
     * QQ Music writes credits as "词：…" / "曲：…" and translation credits as "翻译：…" / "译者：…".
     * Requiring a colon after the label keeps ordinary lyric lines from being mistaken for credits.
     */
    private val SHORT_CREDIT_LABEL = Regex(
        """^(词曲|词|曲|编曲|制作人?|合声|和声|监制|出品人?|出品方|发行方?|统筹|策划|企划|宣传|编程|吉他|贝斯|鼓|钢琴|键盘|弦乐|合成器|录音室?|混音室?|母带室?|人声|主唱|演唱|原唱|翻唱|翻译|中文翻译|歌词翻译|翻译校对|译文|译者|译词|校对|润色|时间轴|版权|op|sp|lyricist|composer|arranger|producer|co-producer|executive producer|vocal producer|mixing|mastering|recording|engineer|vocals|background vocals|backing vocals|translation|translator)\s*:"""
    )

    fun toPlainLrc(lines: List<TimedLine>): String =
        lines.filter { it.text.isNotBlank() }
            .joinToString("\n") { "[" + WordTimedLyricConverter.formatMs(it.startMs) + "]" + it.text }

    fun toEnhancedLrc(lines: List<TimedLine>): String {
        return lines.joinToString("\n") { line ->
            buildString {
                append("[").append(WordTimedLyricConverter.formatMs(line.startMs)).append("]")
                if (line.words.size > 1) {
                    line.words.forEach { word ->
                        append("<").append(WordTimedLyricConverter.formatMs(word.startMs)).append(">")
                        append(word.text)
                    }
                    append("<").append(WordTimedLyricConverter.formatMs(line.endMs)).append(">")
                } else {
                    append(line.text)
                }
            }
        }
    }

    fun toTranslationLrc(merged: List<Pair<TimedLine, String>>): String =
        merged.filter { it.second.isNotBlank() && it.second != "//" && it.second != it.first.text.trim() }
            .joinToString("\n") { "[" + WordTimedLyricConverter.formatMs(it.first.startMs) + "]" + it.second }

    fun hasWordTiming(lines: List<TimedLine>): Boolean = lines.any { it.words.size > 1 }

    private fun lrcTimeMs(match: MatchResult): Long {
        val min = match.groupValues[1].toLongOrNull() ?: 0L
        val sec = match.groupValues[2].toLongOrNull() ?: 0L
        val fraction = match.groupValues[3]
        val ms = when {
            fraction.isBlank() -> 0L
            fraction.length == 2 -> fraction.toLong() * 10
            else -> fraction.padEnd(3, "0".first()).take(3).toLong()
        }
        return min * 60_000 + sec * 1_000 + ms
    }
}

