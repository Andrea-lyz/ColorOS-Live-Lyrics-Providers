package io.github.andrealtb.coloroslyrics.provider.universal

import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UniversalSongOffsetsTest {
    @get:Rule val folder = TemporaryFolder()

    private val player = "com.amazon.mp3"
    private val track = UniversalSongOffsets.trackKey(" Song ", "Artist")

    private fun payload(lyric: String, raw: String? = null, translation: String? = null) = JSONObject().apply {
        put("lyric", lyric)
        raw?.let { put("rawLyric", it) }
        translation?.let { put("transLyric", it) }
    }

    private fun store() = UniversalSongOffsets(folder.root.resolve("song_offsets.json"))

    @Test
    fun `the lyric version ignores processing switches but follows the lyric`() {
        val full = UniversalSongOffsets.lyricVersion(
            payload("[00:10.00]<00:10.00>Line<00:11.00>", raw = "[00:10.00]<00:10.00>Line<00:11.00>", translation = "[00:10.00]Zeile")
        )
        val processed = UniversalSongOffsets.lyricVersion(payload("[00:10.00]Line"))
        val otherRelease = UniversalSongOffsets.lyricVersion(payload("[00:10.40]Line"))

        assertNotNull(full)
        assertEquals(full, processed)
        assertNotEquals(full, otherRelease)
        assertNull(UniversalSongOffsets.lyricVersion(JSONObject().put("noLyric", true).put("lyric", "[00:01.00]x")))
        assertNull(UniversalSongOffsets.lyricVersion(payload("")))
        assertNull(UniversalSongOffsets.lyricVersion(null))
    }

    @Test
    fun `a fine-tune applies only to its player, track and lyric version`() {
        val offsets = store()
        offsets.set(player, track, "v1", 250)

        assertTrue(offsets.hasAny(player))
        assertFalse(offsets.hasAny("com.other.player"))
        assertEquals(250, offsets.active(player, track, "v1"))
        assertEquals(0, offsets.active(player, track, "v2"))
        assertEquals(0, offsets.active(player, track, null))
        assertEquals(0, offsets.active("com.other.player", track, "v1"))
        assertEquals(0, offsets.active(player, UniversalSongOffsets.trackKey("Other", "Artist"), "v1"))
    }

    @Test
    fun `player offset and fine-tune add up when the payload is published`() {
        val offsets = store()
        val lyric = payload("[00:10.00]Line")
        val version = UniversalSongOffsets.lyricVersion(lyric)!!
        offsets.set(player, track, version, -150)

        val total = 500 + offsets.active(player, track, UniversalSongOffsets.lyricVersion(lyric))
        val published = JSONObject(UniversalLyricOffset.apply(lyric.toString(), total))

        assertEquals("[00:10.35]Line", published.getString("lyric"))
    }

    @Test
    fun `fine-tunes persist, zero removes one, and restoring a track removes it for every player`() {
        val first = store()
        first.set(player, track, "v1", 5_400)
        first.set("com.other.player", track, "v9", 100)
        first.set(player, UniversalSongOffsets.trackKey("Other", "Artist"), "v3", -50)

        val reloaded = store()
        assertEquals(5_000, reloaded.active(player, track, "v1"))
        assertEquals(100, reloaded.active("com.other.player", track, "v9"))

        val revision = reloaded.revision
        assertEquals(2, reloaded.removeTrack(track))
        assertTrue(reloaded.revision > revision)
        assertEquals(0, reloaded.active(player, track, "v1"))
        assertEquals(0, reloaded.active("com.other.player", track, "v9"))
        assertEquals(-50, reloaded.active(player, UniversalSongOffsets.trackKey("Other", "Artist"), "v3"))
        assertEquals(0, reloaded.removeTrack(track))

        reloaded.set(player, UniversalSongOffsets.trackKey("Other", "Artist"), "v3", 0)
        assertFalse(store().hasAny(player))
    }

    @Test
    fun `a broken file starts empty`() {
        folder.root.resolve("song_offsets.json").writeText("not json")
        val offsets = store()
        assertFalse(offsets.hasAny(player))
        offsets.set(player, track, "v1", 50)
        assertEquals(50, store().active(player, track, "v1"))
    }
}
