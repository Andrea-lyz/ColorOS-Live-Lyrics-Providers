package io.github.andrealtb.coloroslyrics.provider.universal.api

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StructuredLyricsTest {
    @Test
    fun parsesQrcXmlAndMergesTranslationByWindow() {
        val qrc = "<Lyric_1 LyricType=\"1\" LyricContent=\"[1000,800]Hel(1000,300)lo(1300,500)\"/>"
        val original = StructuredLyrics.parseQrc(qrc)
        assertEquals(1, original.size)
        assertTrue(StructuredLyrics.hasWordTiming(original))
        val second = TimedLine(2000, 2700, listOf(TimedWord(2000, 2700, "World")))
        val lines = original + second
        val trans = listOf(
            TimedLine(1050, 1800, listOf(TimedWord(1050, 1800, "你好"))),
            TimedLine(2080, 2700, listOf(TimedWord(2080, 2700, "世界")))
        )
        val lrc = translationLrc(lines, trans)
        assertTrue(lrc.contains("[00:01.000]你好"))
        assertTrue(lrc.contains("[00:02.000]世界"))
    }

    @Test
    fun doesNotBindFirstTranslationToCreditLines() {
        val original = listOf(
            TimedLine(0, 3000, listOf(TimedWord(0, 3000, "Composed by: Andrew"))),
            TimedLine(3000, 9000, listOf(TimedWord(3000, 9000, "Produced by: Andrew Watt/Louis Bell"))),
            TimedLine(9000, 12000, listOf(TimedWord(9000, 12000, "I had a bad week"))),
            TimedLine(12000, 16000, listOf(TimedWord(12000, 16000, "Spent the evening pretending it wasn't")))
        )
        val trans = listOf(
            TimedLine(9050, 12000, listOf(TimedWord(9050, 12000, "我这一周过得糟糕透顶"))),
            TimedLine(12080, 16000, listOf(TimedWord(12080, 16000, "整夜自我安慰 佯装也没那么苦")))
        )
        val lrc = translationLrc(original, trans)
        assertTrue(lrc.contains("[00:09.000]我这一周过得糟糕透顶"))
        assertTrue(lrc.contains("[00:12.000]整夜自我安慰 佯装也没那么苦"))
        assertTrue(!lrc.contains("[00:00.000]"))
        assertTrue(!lrc.contains("[00:03.000]"))
    }

    @Test
    fun lineOnlyLyricsStillGetEnhancedTimestamps() {
        val lines = listOf(
            TimedLine(9000, 12000, listOf(TimedWord(9000, 12000, "I had a bad week")))
        )
        val raw = rawLrc(lines)
        assertEquals("[00:09.000]I had a bad week", raw)
        assertTrue(!WordTimedLyricConverter.hasWordTiming(raw))
        assertTrue(!WordTimedLyricConverter.hasRealWordTiming(raw))
    }

    @Test
    fun wordTimedLinesKeepInlineStamps() {
        val lines = listOf(
            TimedLine(
                1000,
                1800,
                listOf(
                    TimedWord(1000, 1300, "Hel"),
                    TimedWord(1300, 1400, "lo "),
                    TimedWord(1400, 1800, "you")
                )
            )
        )
        val raw = rawLrc(lines)
        // Syllables of one Latin word are one segment: Bridge puts a space between two of them.
        assertEquals("[00:01.000]<00:01.000>Hello <00:01.400>you<00:01.800>", raw)
        assertTrue(WordTimedLyricConverter.hasRealWordTiming(raw))
    }

    @Test
    fun doesNotBindTranslationToTitleHeader() {
        val original = listOf(
            TimedLine(0, 4340, listOf(TimedWord(0, 4340, "One And Only - Adele"))),
            TimedLine(4340, 8686, listOf(TimedWord(4340, 8686, "Written by: Adele Adkins/Dan Wilson/Greg Wells"))),
            TimedLine(8686, 12876, listOf(TimedWord(8686, 12876, "You've been on my mind"))),
            TimedLine(12876, 17734, listOf(TimedWord(12876, 17734, "I grow fonder every day"))),
            TimedLine(17734, 22634, listOf(TimedWord(17734, 22634, "Lose myself in time")))
        )
        val trans = listOf(
            TimedLine(0, 8686, listOf(TimedWord(0, 8686, "你一直在我心中"))),
            TimedLine(8686, 12876, listOf(TimedWord(8686, 12876, "每天我都会更加渴望你"))),
            TimedLine(12876, 17734, listOf(TimedWord(12876, 17734, "在时间中迷失了自己")))
        )
        val lrc = translationLrc(original, trans)
        assertTrue(lrc.contains("[00:08.686]你一直在我心中"))
        assertTrue(lrc.contains("[00:12.876]每天我都会更加渴望你"))
        assertTrue(lrc.contains("[00:17.734]在时间中迷失了自己"))
        assertTrue(!lrc.contains("[00:00.000]"))
        assertTrue(!lrc.contains("[00:04.340]"))
    }

    @Test
    fun toleratesSpacesInsideQrcTimestamps() {
        val qrc = "<Lyric_1 LyricContent=\"[ 1000 , 800 ]Hel( 1000 , 300 )lo( 1300 , 500 )\"/>"
        val lines = StructuredLyrics.parseQrc(qrc)
        assertEquals(1, lines.size)
        assertEquals("Hello", lines.single().text)
    }

    @Test
    fun decodesApostropheEntityOnce() {
        val qrc = "<Lyric_1 LyricContent=\"[1000,800]Don&apos;t(1000,800)\"/>"
        assertEquals("Don't", StructuredLyrics.parseQrc(qrc).single().text)
    }

    @Test
    fun dropsTmeTranslationCopyrightNoticeWithoutShiftingFollowingLines() {
        val original = listOf(
            TimedLine(0, 3000, listOf(TimedWord(0, 3000, "us. - Gracie Abrams/Taylor Swift"))),
            TimedLine(3000, 7000, listOf(TimedWord(3000, 7000, "Written by: Gracie Abrams/Taylor Swift/Aaron Dessner"))),
            TimedLine(7000, 10500, listOf(TimedWord(7000, 10500, "Produced by: Gracie Abrams/Taylor Swift/Aaron Dessner"))),
            TimedLine(11000, 13800, listOf(TimedWord(11000, 13800, "I know you know"))),
            TimedLine(14000, 16800, listOf(TimedWord(14000, 16800, "It felt just like a joke"))),
            TimedLine(17000, 20500, listOf(TimedWord(17000, 20500, "I show you don't"))),
            TimedLine(21000, 23800, listOf(TimedWord(21000, 23800, "And now we're talkin'"))),
            TimedLine(24000, 27000, listOf(TimedWord(24000, 27000, "I know your ghost")))
        )
        // Notice 5 sung lines and 5 non-empty trans lines (TME notice + 4 real translations,
        // last sung line untranslated) — previously triggered blind 1-to-1 shift.
        val trans = StructuredLyrics.parseLrc(
            """
            [00:00.00]TME享有本翻译作品的著作权
            [00:07.00]//
            [00:11.00]其实我们心底都清楚
            [00:14.00]我们的恋情不过是众人眼中的笑谈
            [00:17.00]我付出真心坦诚以待 而你却截然相反
            [00:21.00]此刻我们言不由衷地谈论着
            [00:24.00]//
            """.trimIndent()
        )

        val lrc = translationLrc(original, trans)
        assertEquals(
            listOf(
                "[00:11.000]其实我们心底都清楚",
                "[00:14.000]我们的恋情不过是众人眼中的笑谈",
                "[00:17.000]我付出真心坦诚以待 而你却截然相反",
                "[00:21.000]此刻我们言不由衷地谈论着"
            ).joinToString("\n"),
            lrc
        )
    }

    @Test
    fun filtersCopyrightAndTranslationCreditNotices() {
        assertTrue(StructuredLyrics.isCreditOrMeta("TME享有本翻译作品的著作权"))
        assertTrue(StructuredLyrics.isCreditOrMeta("TME 享有本翻译作品的著作权"))
        assertTrue(StructuredLyrics.isCreditOrMeta("腾讯音乐享有本翻译作品的著作权"))
        assertTrue(StructuredLyrics.isCreditOrMeta("本翻译作品著作权归TME所有"))
        assertTrue(StructuredLyrics.isCreditOrMeta("翻译：某某"))
        assertTrue(StructuredLyrics.isCreditOrMeta("译者: 某某"))
        assertTrue(StructuredLyrics.isCreditOrMeta("Translated by: Someone"))
        assertTrue(!StructuredLyrics.isCreditOrMeta("其实我们心底都清楚"))
    }

    @Test
    fun unrecognizedExtraTranslationDoesNotShiftOrStuffUnrelatedSungLine() {
        val original = listOf(
            TimedLine(10000, 12800, listOf(TimedWord(10000, 12800, "Line one"))),
            TimedLine(13000, 15800, listOf(TimedWord(13000, 15800, "Line two"))),
            TimedLine(16000, 18800, listOf(TimedWord(16000, 18800, "Oh"))),
            TimedLine(19000, 21800, listOf(TimedWord(19000, 21800, "Line four")))
        )
        // Same line count as original (4 == 4), with an unrecognized notice at 00:00 and missing line 3.
        val trans = listOf(
            TimedLine(0, 1000, listOf(TimedWord(0, 1000, "Some unknown provider notice"))),
            TimedLine(10050, 12800, listOf(TimedWord(10050, 12800, "第一行"))),
            TimedLine(13050, 15800, listOf(TimedWord(13050, 15800, "第二行"))),
            TimedLine(19050, 21800, listOf(TimedWord(19050, 21800, "第四行")))
        )

        val lrc = translationLrc(original, trans)
        assertEquals(
            listOf(
                "[00:10.000]第一行",
                "[00:13.000]第二行",
                "[00:19.000]第四行"
            ).joinToString("\n"),
            lrc
        )
    }

    @Test
    fun nearbyStrayTranslationDoesNotStealExactMatch() {
        val original = listOf(
            TimedLine(11000, 13800, listOf(TimedWord(11000, 13800, "I know you know"))),
            TimedLine(14000, 16800, listOf(TimedWord(14000, 16800, "It felt just like a joke")))
        )
        val trans = listOf(
            TimedLine(9800, 10900, listOf(TimedWord(9800, 10900, "Stray intro label"))),
            TimedLine(11020, 13800, listOf(TimedWord(11020, 13800, "其实我们心底都清楚"))),
            TimedLine(14030, 16800, listOf(TimedWord(14030, 16800, "我们的恋情不过是众人眼中的笑谈")))
        )

        val lrc = translationLrc(original, trans)
        assertEquals(
            listOf(
                "[00:11.000]其实我们心底都清楚",
                "[00:14.000]我们的恋情不过是众人眼中的笑谈"
            ).joinToString("\n"),
            lrc
        )
    }

    @Test
    fun alignsTranslationAgainstFirstWordStartOnQrcPreRoll() {
        val original = listOf(
            TimedLine(
                startMs = 9000,
                endMs = 13500,
                words = listOf(
                    TimedWord(11000, 12000, "I know "),
                    TimedWord(12000, 13500, "you know")
                )
            ),
            TimedLine(
                startMs = 14000,
                endMs = 17000,
                words = listOf(
                    TimedWord(14000, 15500, "It felt "),
                    TimedWord(15500, 17000, "just like a joke")
                )
            )
        )
        val trans = listOf(
            TimedLine(11050, 13500, listOf(TimedWord(11050, 13500, "其实我们心底都清楚"))),
            TimedLine(14050, 17000, listOf(TimedWord(14050, 17000, "我们的恋情不过是众人眼中的笑谈")))
        )

        val lrc = translationLrc(original, trans)
        assertEquals(
            listOf(
                "[00:09.000]其实我们心底都清楚",
                "[00:14.000]我们的恋情不过是众人眼中的笑谈"
            ).joinToString("\n"),
            lrc
        )
    }

    @Test
    fun everyLaneListsTheSameRows() {
        val result = LyricResult.of(
            document = requireNotNull(
                StructuredLyrics.document(
                    listOf(
                        TimedLine(1000, 1500, listOf(TimedWord(1000, 1200, "너와"), TimedWord(1200, 1500, " 나 "))),
                        TimedLine(1000, 1500, listOf(TimedWord(1000, 1200, "둘"), TimedWord(1200, 1500, "이"))),
                        TimedLine(3000, 4000, listOf(TimedWord(3000, 4000, "[Outro]")))
                    ),
                    listOf(TimedLine(3000, 4000, listOf(TimedWord(3000, 4000, "尾声"))))
                )
            ),
            query = TrackQuery("T", "A"),
            source = "universal/qq",
            sourceTrackId = null,
            format = LyricFormats.QRC
        )
        assertEquals(
            listOf("[00:00.990]너와 나", "[00:01.000]둘이", "[00:03.000]\u200B[Outro]"),
            result.lyric.lines()
        )
        assertEquals(
            listOf(
                "[00:00.990]<00:01.000>너와 <00:01.200>나<00:01.500>",
                "[00:01.000]<00:01.000>둘<00:01.200>이<00:01.500>",
                "[00:03.000]<00:03.000>[Outro]<00:04.000>"
            ),
            result.rawLyric?.lines()
        )
        assertEquals("[00:03.000]尾声", result.translationLyric)
    }

    private fun translationLrc(original: List<TimedLine>, translation: List<TimedLine>): String =
        requireNotNull(StructuredLyrics.document(original, translation)).translationLrc.trimEnd()

    private fun rawLrc(lines: List<TimedLine>): String =
        requireNotNull(StructuredLyrics.document(lines, emptyList())).rawLrc.trimEnd()
}
