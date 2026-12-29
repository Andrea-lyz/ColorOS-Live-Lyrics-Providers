/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.parser.yrc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YrcParserTest {

    @Test
    fun wordBeginsAreClampedToTheParsedLineBegin() {
        val line = YrcParser.parse("[1000,500](0,100,0)foo(1050,50,0)bar").single()
        val words = line.words.orEmpty()

        assertEquals(1_000L, line.begin)
        assertEquals(listOf(1_000L, 1_050L), words.map { it.begin })
        assertTrue(words.all { it.begin >= line.begin })
        assertTrue(words.all { it.end >= it.begin })
    }

    @Test
    fun keepsZeroDurationCommaAndFullwidthAsideAsSeparateSyllables() {
        val line = YrcParser.parse(
            "[11430,2610](11430,450,0)Bad(11880,0,0), (11880,360,0)bad " +
                "(12240,300,0)boy(12540,0,0), (12540,360,0)shiny"
        ).single()
        val words = line.words.orEmpty()
        assertEquals(listOf("Bad", ", ", "bad ", "boy", ", ", "shiny"), words.map { it.text })
        assertEquals(listOf(11_430L, 11_880L, 11_880L, 12_240L, 12_540L, 12_540L), words.map { it.begin })
    }

    @Test
    fun negativePreRollLineAndWordsStillClampToZero() {
        val line = YrcParser.parse("[-100,200](-50,30,0)foo").single()
        val word = line.words.orEmpty().single()

        assertEquals(0L, line.begin)
        assertEquals(0L, word.begin)
        assertEquals(30L, word.end)
    }

    @Test
    fun blankSyllablesThatOnlyTimeARestAreNotText() {
        assertEquals("\"Y.Y.Y.!!!!\"", text("[0,900](0,100,0)\"(100,100,0) (200,100,0)Y.Y.Y.(300,100,0)!!!!\""))
        assertEquals("Go！（Go！）", text("[0,900](0,100,0)Go(100,30,0) (130,30,0)！（(200,100,0)Go(300,30,0) (330,30,0)！）"))
        assertEquals("ここへ", text("[0,900](0,100,0)こ(100,100,0)こ(200,40,0) (240,100,0)へ(340,100,0) "))
    }

    @Test
    fun blankSyllablesBetweenSpaceDelimitedWordsAreSpaces() {
        assertEquals("make you", text("[0,900](0,100,0)make(100,50,0) (150,100,0)you"))
        assertEquals("알아 하루", text("[0,900](0,100,0)알아(100,50,0) (150,100,0)하루"))
        assertEquals("가득 thirsty", text("[0,900](0,100,0)가득(100,50,0) (150,100,0)thirsty "))
        assertEquals("あぁ あぁ", text("[0,900](0,100,0)あぁ(100,100,0)\u3000(200,100,0)あぁ"))
    }

    /** Blank syllables leave no word of their own behind; a separator ends the word before it. */
    private fun text(yrc: String): String {
        val line = YrcParser.parse(yrc).single()
        val words = line.words.orEmpty().map { it.text.orEmpty() }
        assertTrue(words.none { it.isBlank() })
        assertEquals(words.joinToString(""), line.text)
        return line.text.orEmpty().trim()
    }
}
