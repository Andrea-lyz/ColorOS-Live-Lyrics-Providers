package io.github.andrealtb.coloroslyrics.provider.universal

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UniversalFetchGateTest {
    private val player = "com.example.player"

    @Test
    fun `a lookup for another track supersedes the queued one`() {
        val gate = UniversalFetchGate()
        gate.register(player, "Old Song", "Artist")
        gate.register(player, "New Song", "Artist")

        assertTrue(gate.isSuperseded(player, "Old Song", "Artist"))
        assertFalse(gate.isSuperseded(player, "New Song", "Artist"))
    }

    @Test
    fun `a new generation of the same track keeps the running lookup`() {
        val gate = UniversalFetchGate()
        gate.register(player, "Song", "Artist")
        gate.register(player, " song ", "ARTIST")

        assertFalse(gate.isSuperseded(player, "Song", "Artist"))
    }

    @Test
    fun `returning to a track revives its lookup`() {
        val gate = UniversalFetchGate()
        gate.register(player, "A", "Artist")
        gate.register(player, "B", "Artist")
        gate.register(player, "A", "Artist")

        assertFalse(gate.isSuperseded(player, "A", "Artist"))
        assertTrue(gate.isSuperseded(player, "B", "Artist"))
    }

    @Test
    fun `players do not supersede each other`() {
        val gate = UniversalFetchGate()
        gate.register(player, "Song", "Artist")
        gate.register("com.example.other", "Other", "Artist")

        assertFalse(gate.isSuperseded(player, "Song", "Artist"))
    }

    @Test
    fun `a description-only title without duration is a placeholder`() {
        assertTrue(UniversalFetchGate.isPlaceholderLookup(null, null, null, null))
        assertTrue(UniversalFetchGate.isPlaceholderLookup(null, " ", null, 0L))
    }

    @Test
    fun `a real title or a duration is not a placeholder`() {
        assertFalse(UniversalFetchGate.isPlaceholderLookup("Song", null, null, null))
        assertFalse(UniversalFetchGate.isPlaceholderLookup(null, "Song", null, null))
        assertFalse(UniversalFetchGate.isPlaceholderLookup(null, null, "Song", null))
        assertFalse(UniversalFetchGate.isPlaceholderLookup(null, null, null, 161_000L))
    }
}
