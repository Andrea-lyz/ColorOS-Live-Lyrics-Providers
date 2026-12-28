/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.parser.lrc.LrcParser
import io.github.andrealtb.coloroslyrics.provider.parser.lrc.model.RichLyricLine
import io.github.andrealtb.coloroslyrics.provider.parser.yrc.YrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseLyricDocumentTest {

    @Test
    fun blankSyllablesThatOnlyTimeARestAreNotText() {
        assertEquals("\"Y.Y.Y.!!!!\"", yrcText("[0,900](0,100,0)\"(100,100,0) (200,100,0)Y.Y.Y.(300,100,0)!!!!\""))
        assertEquals("Go！（Go！）", yrcText("[0,900](0,100,0)Go(100,30,0) (130,30,0)！（(200,100,0)Go(300,30,0) (330,30,0)！）"))
        assertEquals("ここへ", yrcText("[0,900](0,100,0)こ(100,100,0)こ(200,40,0) (240,100,0)へ(340,100,0) "))
    }

    @Test
    fun blankSyllablesBetweenSpaceDelimitedWordsAreSpaces() {
        assertEquals("make you", yrcText("[0,900](0,100,0)make(100,50,0) (150,100,0)you"))
        assertEquals("알아 하루", yrcText("[0,900](0,100,0)알아(100,50,0) (150,100,0)하루"))
        assertEquals("가득 thirsty", yrcText("[0,900](0,100,0)가득(100,50,0) (150,100,0)thirsty "))
    }

    @Test
    fun everySeparatorHasOneSpelling() {
        val expected = "あぁ あぁ"
        assertEquals(expected, yrcText("[0,900](0,100,0)あぁ(100,100,0)\u3000(200,100,0)あぁ"))
        assertEquals(expected, yrcText("[0,900](0,100,0)あぁ\u3000(200,100,0)あぁ"))
        assertEquals(expected, yrcText("[0,900](0,100,0)あぁ(200,100,0)\u3000 あぁ"))
        assertEquals("wish you could", yrcText("[0,900](0,100,0)wish (100,10,0) (200,100,0)you(300,100,0) could"))
    }

    @Test
    fun adjacentAsciiSyllablesFormOneWord() {
        val row = document(YrcParser.parse("[0,900](0,100,0)Gal(100,100,0)way (200,100,0)girl")).rows.single()
        assertEquals(listOf("Galway ", "girl"), row.words.map { it.text })
        assertEquals(listOf(0L, 200L), row.words.map { it.beginMs })
    }

    @Test
    fun wordStartsIncreaseAndTheRowOutlivesItsLastWord() {
        val rows = document(
            YrcParser.parse("[1000,0](1000,0,0)啊\n[2000,300](2000,100,0)好(2100,0,0)，(2100,200,0)的")
        ).rows
        assertTrue(rows[0].endMs > rows[0].words.single().beginMs)
        assertEquals(listOf(2_000L, 2_100L, 2_101L), rows[1].words.map { it.beginMs })
    }

    @Test
    fun wordTimedRowsNeverShareANativeTimestamp() {
        val rows = document(
            YrcParser.parse("[1000,100](1000,100,0)一\n[1000,100](1000,100,0)二\n[1004,100](1004,100,0)三")
        ).rows
        assertEquals(listOf(984L, 994L, 1_004L), rows.map { it.beginMs })
        assertEquals(listOf("一", "二", "三"), rows.map { it.text })
    }

    @Test
    fun crowdedLineTimedRowsStaySeparateRows() {
        assertEquals(
            listOf(647L to "SINGER：", 807L to "First line", 9_000L to "Second line"),
            starts("[00:00.806]SINGER：\n[00:00.807]First line\n[00:09.000]Second line")
        )
        assertEquals(
            listOf(0L to "One", 160L to "Two", 320L to "Three"),
            starts("[00:00.000]One\n[00:00.010]Two\n[00:00.020]Three")
        )
    }

    @Test
    fun equalLineTimedStartsStayOneBilingualGroup() {
        assertEquals(
            listOf(1_000L to "Hello", 1_000L to "你好", 5_000L to "World", 5_000L to "世界"),
            starts("[00:01.00]Hello\n[00:01.00]你好\n[00:05.00]World\n[00:05.00]世界")
        )
    }

    @Test
    fun rowsWithoutVisibleTextAreDropped() {
        assertEquals(
            listOf(1_000L to "Line"),
            starts("[00:01.00]Line\n[00:05.00]\n[00:07.00]\u200B\n[00:09.00] \u3000 ")
        )
        assertNull(NeteaseLyricDocument.of(emptyList()))
        assertNull(NeteaseLyricDocument.of(listOf(RichLyricLine(begin = 0L, text = " \u200B"))))
    }

    @Test
    fun bracketedLyricTextIsNotReadAsATag() {
        val document = document(lrc("[00:01.00][Intro]\n[00:05.00]Line"))
        assertEquals("[Intro]", document.rows.first().text)
        assertTrue(document.displayLrc.startsWith("[00:01.000]\u200B[Intro]\n"))
        assertTrue(document.rawLrc.startsWith("[00:01.000]\u200B[Intro]\n"))
    }

    @Test
    fun lineTimedRowsAreNotDressedUpAsWordTimed() {
        assertEquals("[00:01.000]Line one\n", document(lrc("[00:01.00]Line one")).rawLrc)
    }

    private fun yrcText(yrc: String): String = document(YrcParser.parse(yrc)).rows.single().text

    private fun starts(raw: String): List<Pair<Long, String>> =
        document(lrc(raw)).rows.map { it.beginMs to it.text }

    private fun lrc(raw: String): List<RichLyricLine> =
        LrcParser.parse(raw).lines.map { RichLyricLine(begin = it.begin, end = it.end, text = it.text) }

    private fun document(lines: List<RichLyricLine>): NeteaseLyricDocument =
        requireNotNull(NeteaseLyricDocument.of(lines))
}
