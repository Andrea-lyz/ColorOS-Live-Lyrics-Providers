/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseLyricInfoPayloadEncoderTest {

    @Test
    fun appendsLanesAndKeepsTheIdentityNetEaseWrote() {
        val existing = """{"lyric":"[00:12.34]第一行歌词\n","songName":"Host Song","artist":"Host \"Artist\""}"""
        val encoded = encode(
            document(
                yrc = "[12340,3660](12340,660,0)第(13000,1500,0)一行歌词",
                lrcTranslate = "[00:12.34]First \"line\" translation"
            ),
            existing = existing,
            generation = 3L
        )
        val payload = fields(encoded)
        assertEquals("Host Song", payload.text("songName"))
        assertEquals("Host \"Artist\"", payload.text("artist"))
        assertEquals("Album", payload.text("album"))
        assertEquals("314159", payload.text("songId"))
        assertEquals(NeteasePlayerConstants.HOST_PACKAGE, payload.text("provider"))
        assertEquals("netease-official-append", payload.text("source"))
        assertEquals(3L, payload.getValue("sessionGeneration").jsonPrimitive.long)
        assertTrue(payload.text("rawLyric").contains("[00:12.340]<00:12.340>第<00:13.000>一行歌词<00:16.000>"))
        assertEquals("[00:12.340]First \"line\" translation\n", payload.text("translationLyric"))
        assertTrue(NeteaseLyricInfoPayloadEncoder.isOfficialAppend(encoded.value))
        assertFalse(NeteaseLyricInfoPayloadEncoder.isOfficialAppend(existing))
        assertFalse(NeteaseLyricInfoPayloadEncoder.isOfficialAppend(null))
    }

    /**
     * SystemUI lists the rows of `lyric` and joins them to `rawLyric` by time and text; a row
     * without a partner is drawn blank. Each case is a way NetEase's LRC and YRC disagree.
     */
    @Test
    fun everyLaneHasTheSameRowsHoweverTheHostLyricDisagrees() {
        val y = "\"Y.Y.Y.!!!!\""
        val cases = mapOf(
            // Song 1385843361: two intro calls seconds apart, spelled with a blank rest syllable.
            "offset and rest syllable" to Case(
                lrc = "{\"t\":0,\"c\":[{\"tx\":\"作词: \"},{\"tx\":\"A\"}]}\n[00:04.860]$y\n[00:10.200]$y\n" +
                    "[00:17.290]次の行\n[01:01.990]$y\n[01:02.980]最後の行",
                yrc = "[0,5930](0,658,0)\"(658,658,0) (1316,658,0)Y(1974,658,0).(2632,658,0)Y(3290,658,0)." +
                    "(3948,658,0)Y(4606,658,0).(5264,666,0)!!!!\"\n" +
                    "[5930,11000](5930,1100,0)\"(7030,1100,0) (8130,5500,0)Y.Y.Y.(14730,1100,0)!!!!\"(15830,1100,0) \n" +
                    "[16930,900](16930,450,0)次(17380,450,0)の行\n" +
                    "[58160,4470](58160,496,0)\"(58656,496,0) (59152,2976,0)Y.Y.Y.(62128,502,0)!!!!\"\n" +
                    "[62630,900](62630,900,0)最後の行",
                texts = listOf(y, y, "次の行", y, "最後の行")
            ),
            "repeated text aliases a later row" to Case(
                lrc = "[01:04.920]Why do you hide?\n[01:23.370]Bigger!\n[01:24.270]Why do you hide?",
                yrc = "[64920,1080](64920,1080,0)Why do you hide?\n[83370,900](83370,900,0)Bigger!\n" +
                    "[84270,1530](84270,1530,0)Why do you ride?",
                texts = listOf("Why do you hide?", "Bigger!", "Why do you ride?")
            ),
            "one YRC row covers two LRC rows" to Case(
                lrc = "[01:02.950]前半句\n[01:04.890]后半句\n[01:06.870]下一句",
                yrc = "[62610,2000](62610,1000,0)前半句 (64560,900,0)后半句\n[66480,900](66480,900,0)下一句",
                texts = listOf("前半句 后半句", "下一句")
            ),
            "host rows out of order" to Case(
                lrc = "[00:10.000]Line 1\n[00:30.000]Line 3\n[00:20.000]Line 2",
                yrc = null,
                texts = listOf("Line 1", "Line 2", "Line 3")
            ),
            "blank placeholder past the track end" to Case(
                lrc = "[00:10.000]Line 1\n[00:20.000]Line 2\n[09:05.960]\n",
                yrc = null,
                texts = listOf("Line 1", "Line 2")
            )
        )
        cases.forEach { (name, case) ->
            NeteasePayloadMode.entries.forEach { mode ->
                val host = buildJsonObject { put("lyric", case.lrc); put("songName", "Song") }.toString()
                val payload = fields(encode(document(lrc = case.lrc, yrc = case.yrc), host, mode = mode))
                val display = rows(payload.text("lyric"))
                assertEquals("$name $mode", case.texts, display.map { it.second })
                assertEquals("$name $mode", display, rows(payload.text("rawLyric")))
                assertEquals("$name $mode", display.sortedBy { it.first }, display)
            }
        }
    }

    @Test
    fun translationRowsStartWithTheirLyricRow() {
        val payload = fields(
            encode(
                document(
                    yrc = "[1000,400](1000,400,0)one\n[1004,400](1004,400,0)two\n[9000,400](9000,400,0)three",
                    yrcTranslate = "[00:01.000]一\n[00:01.004]二\n[00:09.000]三"
                )
            )
        )
        assertEquals(
            rows(payload.text("lyric")).map { it.first },
            rows(payload.text("translationLyric")).map { it.first }
        )
    }

    @Test
    fun omitsTranslationWhenNoRowIsTranslated() {
        assertFalse("translationLyric" in fields(encode(document(lrc = "[00:01.00]夜"))))
    }

    @Test
    fun constructsCompletePayloadForModifiedNetease() {
        val encoded = encode(
            document(lrc = "[00:01.00]Line", lrcTranslate = "[00:01.00]Translation"),
            mode = NeteasePayloadMode.CONSTRUCTED
        )
        val payload = fields(encoded)
        assertEquals("netease-constructed", payload.text("source"))
        assertEquals("Song", payload.text("songName"))
        assertTrue(setOf("lyric", "rawLyric", "translationLyric").all { it in payload })
        assertTrue(NeteaseLyricInfoPayloadEncoder.isModulePayload(encoded.value))
        assertFalse(NeteaseLyricInfoPayloadEncoder.isOfficialAppend(encoded.value))
        assertTrue(NeteaseLyricInfoPayloadEncoder.isModulePayloadForTrack(encoded.value, TRACK))
        assertFalse(
            NeteaseLyricInfoPayloadEncoder.isModulePayloadForTrack(encoded.value, TRACK.copy(id = "271828"))
        )
    }

    @Test
    fun rejectsPreviousTrackModuleAppendOnLoveStoryMetadata() {
        val previous = encode(
            document(lrc = "[00:06.107]I knew you", lrcTranslate = "[00:06.107]我那样了解你"),
            track = TrackIdentity(id = "3390083812", title = "I Knew It, I Knew You", artist = "Cat Burns")
        )
        assertTrue(
            NeteaseLyricInfoPayloadEncoder.isAppendForTrack(
                previous.value,
                TrackIdentity(title = "I Knew It, I Knew You", artist = "Cat Burns")
            )
        )
        assertFalse(
            NeteaseLyricInfoPayloadEncoder.isAppendForTrack(
                previous.value,
                TrackIdentity(title = "Love Story", artist = "Taylor Swift")
            )
        )
    }

    @Test
    fun readsEscapedAndVeryLongHostPayloads() {
        val long = "[00:01.00]line\\n".repeat(20_000)
        val json = """{"lyric":"$long","songName":"\u591c\u66f2 \"Live\" \/ 1","songId":"42"}"""
        assertEquals("夜曲 \"Live\" / 1", NeteaseLyricInfoPayloadEncoder.extractJsonString(json, "songName"))
        assertEquals("42", NeteaseLyricInfoPayloadEncoder.extractJsonString(json, "songId"))
        assertEquals(null, NeteaseLyricInfoPayloadEncoder.extractJsonString("not json", "songId"))
    }

    @Test
    fun wordTagsStayStrictlyIncreasingAroundZeroDurationPunctuation() {
        val encoded = encode(
            document(
                yrc = "[8340,3090](8340,180,0)You (8520,330,0)know (10500,330,0)（(10830,30,0)Oh " +
                    "(10860,60,0)yeah(10920,0,0), (10920,90,0)you're (11010,90,0)right(11100,0,0), (11190,60,0)I" +
                    "(11430,0,0)）\n" +
                    "[44850,2130](44850,180,0)Said (45030,60,0)\"(45090,270,0)I'm (45360,360,0)fine(45720,0,0)," +
                    "(45720,0,0)\" (45780,210,0)but"
            )
        )
        val bodies = encoded.rawLyric.lines().filter { '<' in it }
        assertEquals(2, bodies.size)
        bodies.forEach { line ->
            val times = WORD_TAG.findAll(line).map { millis(it.groupValues[1]) }.toList()
            assertTrue(line, times.zipWithNext().all { (first, second) -> second > first })
        }
    }

    private data class Case(val lrc: String, val yrc: String?, val texts: List<String>)

    private fun document(
        lrc: String? = null,
        yrc: String? = null,
        lrcTranslate: String? = null,
        yrcTranslate: String? = null
    ): LyricDocument = requireNotNull(
        NeteaseLyricDecoder.decode(
            NeteaseLyricInfoReader.Snapshot(TRACK, TRACK.id, lrc, yrc, lrcTranslate, yrcTranslate)
        )
    )

    private fun encode(
        document: LyricDocument,
        existing: String? = null,
        generation: Long = 1L,
        mode: NeteasePayloadMode = NeteasePayloadMode.OFFICIAL_APPEND,
        track: TrackIdentity = TRACK
    ): NeteaseLyricInfoPayloadEncoder.Encoded = NeteaseLyricInfoPayloadEncoder.encode(
        track = track,
        document = document,
        trackGeneration = generation,
        hostPackage = NeteasePlayerConstants.HOST_PACKAGE,
        existingLyricInfo = existing,
        mode = mode
    )

    private fun fields(encoded: NeteaseLyricInfoPayloadEncoder.Encoded): JsonObject =
        Json.parseToJsonElement(encoded.value).jsonObject

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    /** (row start, visible text) of every timed row, as a consumer reads the lane. */
    private fun rows(lane: String): List<Pair<Long, String>> = lane.lines().mapNotNull { line ->
        ROW.matchEntire(line)?.let { match ->
            millis(match.groupValues[1]) to match.groupValues[2].replace(WORD_TAG, "")
        }
    }

    private fun millis(time: String): Long {
        val (minutes, seconds, millis) = time.split(':', '.').map { it.toLong() }
        return minutes * 60_000L + seconds * 1_000L + millis
    }

    private companion object {
        val TRACK = TrackIdentity(id = "314159", title = "Song", artist = "Artist", album = "Album")
        val ROW = Regex("""\[(\d{2}:\d{2}\.\d{3})](.*)""")
        val WORD_TAG = Regex("""<(\d{2}:\d{2}\.\d{3})>""")
    }
}
