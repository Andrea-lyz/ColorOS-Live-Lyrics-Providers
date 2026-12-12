package io.github.andrealtb.coloroslyrics.provider.universal

import io.github.andrealtb.coloroslyrics.provider.universal.cache.UniversalLyricCache
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Restoring automatic lyrics (#30) must undo both records a manual choice leaves. */
class UniversalManualBindingsTest {
    @get:Rule val folder = TemporaryFolder()

    private val noLyric = NoLyricPolicy.payloadJson("Song", "Artist", NoLyricPolicy.REASON_USER)

    @Test
    fun `removing a binding keeps the other tracks`() {
        val file = folder.newFile().apply { delete() }
        UniversalManualBindings.put("song|artist", noLyric, file)
        UniversalManualBindings.put("other|artist", "{\"lyric\":\"[00:01.00]x\"}", file)

        assertTrue(UniversalManualBindings.remove("song|artist", file))

        assertNull(UniversalManualBindings.get("song|artist", file))
        assertEquals("{\"lyric\":\"[00:01.00]x\"}", UniversalManualBindings.get("other|artist", file))
        assertFalse(UniversalManualBindings.remove("song|artist", file))
    }

    @Test
    fun `removing from a missing or broken file is a no-op`() {
        val missing = folder.root.resolve("missing.json")
        assertFalse(UniversalManualBindings.remove("song|artist", missing))
        assertFalse(missing.exists())
        val broken = folder.newFile().apply { writeText("not json") }
        assertFalse(UniversalManualBindings.remove("song|artist", broken))
        assertNull(UniversalManualBindings.get("song|artist", broken))
    }

    @Test
    fun `the cached copy of a manual choice is removed under every key version`() {
        val file = folder.newFile()
        UniversalLyricCache.put("Song", "Artist", noLyric, file)
        // A legacy plain key for the same track, and an unrelated track.
        val root = JSONObject(file.readText())
            .put("song|artist", noLyric)
            .put(UniversalLyricCache.trackKey("Other", "Artist"), "{\"lyric\":\"[00:01.00]x\"}")
        file.writeText(root.toString())

        assertTrue(UniversalLyricCache.remove(" song ", "ARTIST", file))

        assertNull(UniversalLyricCache.get("Song", "Artist", file))
        assertEquals("{\"lyric\":\"[00:01.00]x\"}", UniversalLyricCache.get("Other", "Artist", file))
        assertFalse(UniversalLyricCache.remove("Song", "Artist", file))
    }

    @Test
    fun `clearing manual bindings removes both manual lyrics and confirmed no-lyric entries`() {
        val file = folder.newFile().apply { delete() }
        UniversalManualBindings.put("song|artist", noLyric, file)
        UniversalManualBindings.put("other|artist", "{\"lyric\":\"[00:01.00]x\"}", file)

        assertEquals(2, UniversalManualBindings.clear(file))
        assertNull(UniversalManualBindings.get("song|artist", file))
        assertNull(UniversalManualBindings.get("other|artist", file))
        assertEquals(0, UniversalManualBindings.clear(file))
    }

    @Test
    fun `clearing manual bindings truncates to empty even if file stays on disk`() {
        val file = folder.newFile()
        UniversalManualBindings.put("song|artist", noLyric, file)

        assertEquals(1, UniversalManualBindings.clear(file))
        if (!file.isFile) file.writeText("{}")
        assertNull(UniversalManualBindings.get("song|artist", file))
        assertEquals(0, UniversalManualBindings.clear(file))
    }
}
