/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.qq

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.LyricWord
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import io.github.andrealtb.coloroslyrics.provider.qq.QqLyricModelDecoderTest.FakeDocument
import io.github.andrealtb.coloroslyrics.provider.qq.QqLyricModelDecoderTest.FakeLine
import io.github.andrealtb.coloroslyrics.provider.qq.QqLyricModelDecoderTest.FakeWord
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QqOfficialLyricInfoEncoderTest {

    @Test
    fun patchesOfficialJsonWithWordTimingAndTranslation() {
        val track = TrackIdentity(id = "314159", title = "Song", artist = "Artist")
        val lines = listOf(
            RichLyricLine(
                begin = 12_340L,
                end = 16_000L,
                duration = 3_660L,
                text = "第一行歌词",
                words = listOf(
                    LyricWord(12_340L, 13_000L, 660L, "第"),
                    LyricWord(13_000L, 14_500L, 1_500L, "一行歌词")
                ),
                secondary = "First line translation"
            )
        )
        val existing =
            """{"id":0,"songId":"314159","lyricType":0,"lyric":"[00:12.34]第一行歌词\r\n","noLyric":false,"transLyric":""}"""
        val encoded = encode(lines, track, 3L, existing)
        assertTrue(encoded.value.contains("\"id\":0"))
        assertTrue(encoded.value.contains("\"songId\":\"314159\""))
        assertTrue(encoded.value.contains("\"source\":\"qqmusic-internal\""))
        assertTrue(encoded.value.contains("\"provider\":\"com.tencent.qqmusic\""))
        assertFalse(encoded.value.contains("lockscreen-lyrics-module"))
        assertFalse(encoded.value.contains("lyricprovider/qq-music"))
        assertTrue(encoded.value.contains("\"sessionGeneration\":3"))
        assertTrue(encoded.rawLyric.contains("<00:12.340>"))
        assertTrue(encoded.translationLyric.contains("First line translation"))
        assertTrue(encoded.value.contains("\"transLyric\""))
        assertTrue(encoded.value.contains("\"translationLyric\""))
        assertTrue(encoded.displayLyric.contains("第一行歌词"))
    }

    @Test
    fun omitsTranslationWhenSecondaryIsMissingOrUnusable() {
        val encoded = encode(
            listOf(RichLyricLine(begin = 1_000L, end = 2_000L, duration = 1_000L, text = "夜"))
        )
        assertFalse(encoded.value.contains("\"translationLyric\""))
        assertFalse(encoded.value.contains("\"transLyric\""))
    }

    /**
     * SystemUI joins `lyric` rows to `rawLyric` by time and text; a mismatch is drawn blank.
     * The host lyric here is what QQ 20.7.5.8 writes for this model: `45 ms` becomes `.45`.
     */
    @Test
    fun everyLaneHasTheSameRowsWhateverTheHostLyricSays() {
        val model = document(
            fakeLine(0L, "잼잼", " ", "-", " ", "IU"),
            fakeLine(8_045L, "너와 ", "나"),
            fakeLine(9_007L, "너와 ", "나"),
            fakeLine(61_850L, "“星の", "ない", "空に”"),
            fakeLine(70_099L, "I'm ", "fallin' ", "into ", "new"),
            fakeLine(80_010L, "over", "dramatic……")
        )
        val translation = document(
            FakeLine("你和我", 8_045L, 900L, arrayListOf()),
            FakeLine("你和我", 9_007L, 900L, arrayListOf()),
            FakeLine("“没有星星的天空”", 61_850L, 900L, arrayListOf())
        )
        val host = hostLyricInfo(model)
        assertTrue(host.contains("[00:08.45]너와 나"))
        assertTrue(host.contains("\\u201c星"))

        val lines = QqLyricModelDecoder.mergeTranslation(
            QqLyricModelDecoder.decodePrimary(model),
            QqLyricModelDecoder.decodeTranslation(translation)
        )
        val payload = Json.parseToJsonElement(encode(lines, existing = host).value) as JsonObject
        val display = rows(payload.getValue("lyric").jsonPrimitive.content)
        assertEquals(
            listOf(
                0L to "잼잼 - IU",
                8_045L to "너와 나",
                9_007L to "너와 나",
                61_850L to "“星のない空に”",
                70_099L to "I'm fallin' into new",
                80_010L to "overdramatic……"
            ),
            display
        )
        assertEquals(display, rows(payload.getValue("rawLyric").jsonPrimitive.content))
        val translated = rows(payload.getValue("translationLyric").jsonPrimitive.content)
        assertEquals(listOf(8_045L, 9_007L, 61_850L), translated.map { it.first })
        assertEquals(payload["translationLyric"], payload["transLyric"])
    }

    @Test
    fun payloadDoesNotDependOnWhetherTheHostLyricIsPresent() {
        val lines = QqLyricModelDecoder.decodePrimary(document(fakeLine(8_045L, "너와 ", "나")))
        val withHost = encode(lines, existing = hostLyricInfo(document(fakeLine(8_045L, "너와 ", "나"))))
        val withoutHost = encode(lines)
        assertEquals(withoutHost.displayLyric, withHost.displayLyric)
        assertEquals(withoutHost.rawLyric, withHost.rawLyric)
    }

    @Test
    fun hostIdentityFieldsAreDecodedAndKept() {
        val existing =
            """{"id":7,"songName":"Style (Taylor\u2019s Version)","artist":"A\/B","songId":314159,"lyricType":2,"noLyric":false}"""
        val payload = Json.parseToJsonElement(
            encode(
                listOf(RichLyricLine(begin = 0L, end = 1L, text = "x")),
                TrackIdentity(id = "1", title = "Other", artist = "Other"),
                existing = existing
            ).value
        ) as JsonObject
        assertEquals("Style (Taylor’s Version)", payload.getValue("songName").jsonPrimitive.content)
        assertEquals("A/B", payload.getValue("artist").jsonPrimitive.content)
        assertEquals("314159", payload.getValue("songId").jsonPrimitive.content)
        assertEquals("7", payload.getValue("id").toString())
        assertEquals("2", payload.getValue("lyricType").toString())
    }

    @Test
    fun longHostLyricsAndBrokenJsonAreSafe() {
        val lyric = "[00:01.00]line\\r\\n".repeat(5_000)
        assertEquals("9", QqOfficialLyricInfoEncoder.extractJsonString("""{"lyric":"$lyric","songId":"9"}""", "songId"))
        assertEquals(null, QqOfficialLyricInfoEncoder.extractJsonString("{broken", "songId"))
    }

    private fun encode(
        lines: List<RichLyricLine>,
        track: TrackIdentity = TrackIdentity(id = "1", title = "Title", artist = "Artist"),
        generation: Long = 1L,
        existing: String? = null
    ): QqOfficialLyricInfoEncoder.Encoded = QqOfficialLyricInfoEncoder.encode(
        track = track,
        document = requireNotNull(LyricDocument.of(lines)),
        trackGeneration = generation,
        hostPackage = QqPlayerConstants.HOST_PACKAGE,
        existingLyricInfo = existing
    )

    private fun document(vararg lines: FakeLine): FakeDocument =
        FakeDocument(CopyOnWriteArrayList(lines.toList()))

    private fun fakeLine(begin: Long, vararg words: String): FakeLine = FakeLine(
        a = words.joinToString(""),
        b = begin,
        c = 900L,
        g = words.mapIndexedTo(ArrayList()) { index, word ->
            FakeWord(begin + index * 100L, 100L, 0, word.length, word)
        }
    )

    /** `com.lyricengine.base.k#z` and the escaping of QQ's bundled JSON writer. */
    private fun hostLyricInfo(model: FakeDocument): String {
        val format = SimpleDateFormat("mm:ss.SS", Locale.CHINA)
        val lyric = model.e.joinToString("\\r\\n") { "[${format.format(it.b)}]${it.a}" }
            .map { if (it in '\u2000'..'\u20FF') "\\u%04x".format(it.code) else it.toString() }
            .joinToString("")
        return """{"id":0,"songName":"Title","artist":"Artist","songId":1,"lyricType":0,"lyric":"$lyric","noLyric":false,"transLyric":"","txtLyric":""}"""
    }

    private fun rows(lrc: String): List<Pair<Long, String>> = lrc.lines()
        .filter { it.isNotEmpty() }
        .map { line ->
            val match = requireNotNull(ROW.matchEntire(line))
            val (minutes, seconds, millis, body) = match.destructured
            val time = minutes.toLong() * 60_000L + seconds.toLong() * 1_000L + millis.toLong()
            time to body.replace(WORD_TAG, "")
        }

    private companion object {
        val ROW = Regex("""\[(\d+):(\d+)\.(\d{3})](.*)""")
        val WORD_TAG = Regex("""<\d+:\d+\.\d{3}>""")
    }
}
