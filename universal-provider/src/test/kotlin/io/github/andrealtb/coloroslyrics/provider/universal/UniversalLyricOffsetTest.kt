package io.github.andrealtb.coloroslyrics.provider.universal

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class UniversalLyricOffsetTest {
    @Test
    fun `line and word stamps move together and keep their precision`() {
        val raw = "[00:12.34]<00:12.34>Hello <00:12.900>world<00:13.5>\n[01:59.80]<01:59.80>Next"
        assertEquals(
            "[00:12.84]<00:12.84>Hello <00:13.400>world<00:14.0>\n[02:00.30]<02:00.30>Next",
            UniversalLyricOffset.shiftLrc(raw, 500)
        )
    }

    @Test
    fun `a negative offset clamps at zero and tags without time are left alone`() {
        val lrc = "[ti:Song]\n[offset:+0]\n[00:00.20]Intro\n[00:01:50]Colon fraction\n[00:03]No fraction"
        assertEquals(
            "[ti:Song]\n[offset:+0]\n[00:00.00]Intro\n[00:01:00]Colon fraction\n[00:02.50]No fraction",
            UniversalLyricOffset.shiftLrc(lrc, -500)
        )
    }

    @Test
    fun `ttml begin and end move in the form they were written in`() {
        val ttml = """<tt><body dur="3:10.000"><div begin="1.000s" end="190000ms">""" +
            """<p begin="00:12.340" end='1:02.000'><span begin="12.340" end="0:00:13.000">a</span></p>""" +
            """<p begin="0.100" end="1.000">b</p></div></body></tt>"""
        assertEquals(
            """<tt><body dur="3:10.000"><div begin="0.750s" end="189750ms">""" +
                """<p begin="00:12.090" end='1:01.750'><span begin="12.090" end="0:00:12.750">a</span></p>""" +
                """<p begin="0.000" end="0.750">b</p></div></body></tt>""",
            UniversalLyricOffset.shiftTtml(ttml, -250)
        )
    }

    @Test
    fun `every timed lane of a payload moves and other fields stay`() {
        val payload = JSONObject().apply {
            put("songName", "Song")
            put("lyric", "[00:10.00]Line")
            put("rawLyric", "[00:10.00]<00:10.00>Line<00:11.00>")
            put("transLyric", "[00:10.00]Zeile")
            put("translationLyric", "[00:10.00]Zeile")
            put("ttml", """<tt><body><div><p begin="00:10.000" end="00:11.000">Line</p></div></body></tt>""")
            put("sessionGeneration", 7)
        }.toString()

        val shifted = JSONObject(UniversalLyricOffset.apply(payload, 500))

        assertEquals("[00:10.50]Line", shifted.getString("lyric"))
        assertEquals("[00:10.50]<00:10.50>Line<00:11.50>", shifted.getString("rawLyric"))
        assertEquals("[00:10.50]Zeile", shifted.getString("transLyric"))
        assertEquals("[00:10.50]Zeile", shifted.getString("translationLyric"))
        assertEquals(
            """<tt><body><div><p begin="00:10.500" end="00:11.500">Line</p></div></body></tt>""",
            shifted.getString("ttml")
        )
        assertEquals("Song", shifted.getString("songName"))
        assertEquals(7, shifted.getInt("sessionGeneration"))
    }

    @Test
    fun `zero offset, no-lyric and untimed payloads publish unchanged`() {
        val timed = """{"lyric":"[00:10.00]Line"}"""
        assertSame(timed, UniversalLyricOffset.apply(timed, 0))
        val noLyric = """{"noLyric":true,"lyric":""}"""
        assertSame(noLyric, UniversalLyricOffset.apply(noLyric, 500))
        val plain = """{"lyric":"Just text"}"""
        assertSame(plain, UniversalLyricOffset.apply(plain, 500))
        val broken = "not json"
        assertSame(broken, UniversalLyricOffset.apply(broken, 500))
    }

    @Test
    fun `stored offsets stay in range on the step grid and drop zeros`() {
        assertEquals(3_000, UniversalLyricOffset.normalize(9_999))
        assertEquals(-3_000, UniversalLyricOffset.normalize(-9_999))
        assertEquals(500, UniversalLyricOffset.normalize(510))
        assertEquals(-550, UniversalLyricOffset.normalize(-530))

        val encoded = UniversalLyricOffset.encode(mapOf("com.amazon.mp3" to 510, "com.example.zero" to 10, " " to 300))
        assertEquals("""{"com.amazon.mp3":500}""", encoded)
        assertEquals(mapOf("com.amazon.mp3" to 500), UniversalLyricOffset.decode(encoded))
        assertEquals(mapOf("a.b" to 3_000), UniversalLyricOffset.decode("""{"a.b":4000,"c.d":0}"""))
        assertEquals(emptyMap(), UniversalLyricOffset.decode("broken"))
        assertEquals(emptyMap(), UniversalLyricOffset.decode(null))
    }
}
