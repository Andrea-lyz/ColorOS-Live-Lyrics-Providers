package io.github.andrealtb.coloroslyrics.provider.universal.api

import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals

class AppleMusicLyricSourceTest {
    private val source = AppleMusicLyricSource(OkHttpClient())

    private fun piece(text: String, part: Boolean?, start: Long, end: Long): String {
        val partField = if (part == null) "" else ""","part":$part"""
        return """{"text":"$text","timestamp":$start,"endtime":$end$partField}"""
    }

    private fun parse(vararg pieces: String): TimedLine {
        val root = JSONObject(
            """{"content":[{"timestamp":1000,"endtime":9000,"text":[${pieces.joinToString(",")}]}]}"""
        )
        return source.parseLyricApi(root).single()
    }

    @Test
    fun `paxsenix words are spaced and syllables stay joined`() {
        val line = parse(
            piece("A", false, 1000, 1300),
            piece("seven", false, 1300, 1800),
            piece("na", true, 1800, 2100),
            piece("tion", false, 2100, 2500),
            piece("army", false, 2500, 3000)
        )
        assertEquals("A seven nation army", line.text)
        assertEquals(listOf("A ", "seven ", "na", "tion ", "army"), line.words.map { it.text })
        assertEquals(listOf(1000L, 1300L, 1800L, 2100L, 2500L), line.words.map { it.startMs })
        assertEquals(listOf(1300L, 1800L, 2100L, 2500L, 3000L), line.words.map { it.endMs })
    }

    @Test
    fun `paxsenix cjk runs get a space only where the lyric has one`() {
        val chinese = parse(
            piece("感", true, 1000, 1300),
            piece("受停", true, 1300, 2000),
            piece("指", true, 2000, 2400),
            piece("尖", false, 2400, 3000)
        )
        assertEquals("感受停指尖", chinese.text)

        val japanese = parse(
            piece("だっ", true, 1000, 1400),
            piece("た", false, 1400, 1800),
            piece("その", true, 1800, 2200),
            piece("一言", false, 2200, 3000)
        )
        assertEquals("だった その一言", japanese.text)
    }

    @Test
    fun `paxsenix pieces without a part flag are joined as before`() {
        val line = parse(piece("ab", null, 1000, 1500), piece("cd", null, 1500, 2000))
        assertEquals("abcd", line.text)
    }

    @Test
    fun `enhanced lrc keeps the spaces before the next word stamp`() {
        val line = parse(
            piece("I'm", false, 1000, 1300),
            piece("gonna", false, 1300, 1800),
            piece("off", false, 1800, 2400)
        )
        val lrc = StructuredLyrics.document(listOf(line), emptyList())?.rawLrc?.trimEnd()
        val stamp = WordTimedLyricConverter::formatMs
        assertEquals(
            "[${stamp(1000)}]<${stamp(1000)}>I'm <${stamp(1300)}>gonna <${stamp(1800)}>off<${stamp(9000)}>",
            lrc
        )
    }
}
