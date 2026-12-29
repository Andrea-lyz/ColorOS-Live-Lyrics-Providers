/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseLyricDecoderTest {

    @Test
    fun prefersYrcWordsAndMergesLrcTranslation() {
        val row = decode(
            lrc = "[00:01.00]Hello world",
            yrc = "[1000,1400](1000,400,0)Hello(1400,600,0) world",
            lrcTranslate = "[00:01.00]你好世界"
        ).single()
        assertEquals("Hello world", row.text)
        assertEquals("你好世界", row.translation)
        assertEquals(listOf("Hello ", "world"), row.words.map { it.text })
        assertEquals(listOf(1_000L, 1_400L), row.words.map { it.beginMs })
    }

    @Test
    fun usesOnlyTheYrcTimelineWhenLrcIsTimedAndSpelledDifferently() {
        val rows = decode(
            lrc = "[00:04.86]\"Y.Y.Y.!!!!\"\n[00:10.20]Another row\n[00:17.29]Extra LRC row",
            yrc = "[0,5930](0,658,0)\"(658,658,0) (1316,658,0)Y.Y.Y.(5264,666,0)!!!!\"\n" +
                "[5930,900](5930,900,0)Another censored *** row"
        )
        assertEquals(listOf(0L, 5_930L), rows.map { it.beginMs })
        assertEquals(listOf("\"Y.Y.Y.!!!!\"", "Another censored *** row"), rows.map { it.text })
    }

    @Test
    fun fallsBackToLrcWhenYrcHasNoVisibleRow() {
        val row = decode(
            lrc = "[00:01.00]Line",
            yrc = "{\"t\":0,\"c\":[{\"tx\":\"credit\"}]}\n[1000,400](1000,400,0) ",
            lrcTranslate = "[00:01.00]译文",
            yrcTranslate = "[00:01.00]另一条时间轴的译文"
        ).single()
        assertEquals("Line", row.text)
        assertTrue(row.words.isEmpty())
        assertEquals("译文", row.translation)
    }

    @Test
    fun returnsNullWithoutVisibleLyric() {
        assertNull(NeteaseLyricDecoder.decode(snapshot()))
        assertNull(NeteaseLyricDecoder.decode(snapshot(lrc = "[00:01.00]\n[by:someone]")))
    }

    @Test
    fun ignoresPlaceholderAndEchoedTranslations() {
        val rows = decode(
            yrc = "[0,1000](0,400,0)one\n[2000,1000](2000,400,0)two\n" +
                "[4000,1000](4000,400,0)\"(4400,100,0) (4500,100,0)three\"",
            yrcTranslate = "[00:00.00]//\n[00:02.00]二\n[00:04.00]\"three\""
        )
        assertEquals(listOf(null, "二", null), rows.map { it.translation })
        assertFalse(NeteaseLyricDecoder.looksLikeYrc("[00:01.00]hello"))
        assertTrue(NeteaseLyricDecoder.looksLikeYrc("[1000,500](1000,200,0)字"))
    }

    @Test
    fun prefersTheTranslationWrittenForTheChosenTimeline() {
        assertEquals(
            "译",
            decode(
                yrc = "[1000,400](1000,400,0)word",
                yrcTranslate = "[1000,400](1000,400,0)译",
                lrcTranslate = "[00:01.00]其他"
            ).single().translation
        )
    }

    @Test
    fun attachesTranslationWhenYrcLineStartsBeforeFirstWord() {
        assertEquals(
            "看见灯光",
            decode(
                yrc = "[30362,5734](32362,400,0)See(32762,800,0) the lights",
                lrcTranslate = "[00:32.362]看见灯光"
            ).single().translation
        )
    }

    private fun decode(
        lrc: String? = null,
        yrc: String? = null,
        lrcTranslate: String? = null,
        yrcTranslate: String? = null
    ): List<LyricDocument.Row> = requireNotNull(
        NeteaseLyricDecoder.decode(snapshot(lrc, yrc, lrcTranslate, yrcTranslate))
    ).rows

    private fun snapshot(
        lrc: String? = null,
        yrc: String? = null,
        lrcTranslate: String? = null,
        yrcTranslate: String? = null
    ) = NeteaseLyricInfoReader.Snapshot(
        track = TrackIdentity(id = "1", title = "Song", artist = "Artist"),
        lyricMusicId = "1",
        lrc = lrc,
        yrc = yrc,
        lrcTranslate = lrcTranslate,
        yrcTranslate = yrcTranslate
    )
}
