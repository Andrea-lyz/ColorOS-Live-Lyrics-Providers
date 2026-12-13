package io.github.andrealtb.coloroslyrics.provider.universal

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchTargetPolicyTest {

    @Test
    fun `history override stays locked to clicked history track while another song is playing`() {
        val override = SearchTarget("us.", "Gracie Abrams, Taylor Swift", fromHistory = true)

        val resolved = SearchTargetPolicy.resolve(
            overrideTarget = override,
            playingTitle = "Let It Happen",
            playingArtist = "Gracie Abrams"
        )

        assertEquals("us.", resolved.title)
        assertEquals("Gracie Abrams, Taylor Swift", resolved.artist)
        assertTrue(resolved.fromHistory)
        assertEquals("us.|gracie abrams, taylor swift", resolved.trackKey)
    }

    @Test
    fun `history override promotes to live playing track when it matches active playback`() {
        val override = SearchTarget("us.", "Gracie Abrams, Taylor Swift", fromHistory = true)

        val resolved = SearchTargetPolicy.resolve(
            overrideTarget = override,
            playingTitle = "us.",
            playingArtist = "Gracie Abrams, Taylor Swift"
        )

        assertEquals("us.", resolved.title)
        assertFalse(resolved.fromHistory)
    }

    @Test
    fun `without override search targets the currently playing track`() {
        val resolved = SearchTargetPolicy.resolve(
            overrideTarget = null,
            playingTitle = "Let It Happen",
            playingArtist = "Gracie Abrams"
        )

        assertEquals("Let It Happen", resolved.title)
        assertEquals("Gracie Abrams", resolved.artist)
        assertFalse(resolved.fromHistory)
    }

    @Test
    fun `manual injection for a history track never applies live to a different playing track`() {
        assertFalse(
            SearchTargetPolicy.shouldApplyToActiveSession(
                isManual = true,
                trackKey = "us.|gracie abrams, taylor swift",
                playingTitle = "Let It Happen",
                playingArtist = "Gracie Abrams",
                requestedGeneration = 7L,
                activeGeneration = 7L
            )
        )
    }

    @Test
    fun `manual injection applies live when trackKey matches the playing track`() {
        assertTrue(
            SearchTargetPolicy.shouldApplyToActiveSession(
                isManual = true,
                trackKey = "us.|gracie abrams, taylor swift",
                playingTitle = "us.",
                playingArtist = "Gracie Abrams, Taylor Swift",
                requestedGeneration = 7L,
                activeGeneration = 7L
            )
        )
    }

    @Test
    fun `blank or separator-only trackKey never matches any playing track`() {
        assertFalse(SearchTargetPolicy.matchesTrack("|", "us.", "Gracie Abrams, Taylor Swift"))
        assertFalse(SearchTargetPolicy.matchesTrack("", "us.", "Gracie Abrams, Taylor Swift"))
        assertFalse(SearchTargetPolicy.matchesTrack("us.|gracie abrams", "", ""))
    }

    @Test
    fun `legacy artist-less history target still matches active track by title`() {
        assertTrue(SearchTargetPolicy.matchesTrack("us.|", "us.", "Gracie Abrams, Taylor Swift"))
        assertFalse(SearchTargetPolicy.matchesTrack("us.|", "Let It Happen", "Gracie Abrams"))
    }
}
