package io.github.andrealtb.coloroslyrics.provider.universal

/**
 * The track that Search actions (manual bind, confirm no lyrics, restore automatic) apply to.
 *
 * Opening Search from the bottom bar targets the currently playing track; opening it from a home
 * screen history row locks the target to that history track so editing an older track never
 * overwrites the song currently playing.
 */
data class SearchTarget(
    val title: String,
    val artist: String,
    val fromHistory: Boolean = false
) {
    val trackKey: String get() = trackKeyOf(title, artist)

    fun queryText(): String = listOf(title, artist)
        .map { it.trim() }
        .filter { it.isNotBlank() && it != "—" }
        .joinToString(" ")

    companion object {
        fun trackKeyOf(title: String?, artist: String?): String =
            "${title.orEmpty().trim()}|${artist.orEmpty().trim()}".lowercase()
    }
}

internal object SearchTargetPolicy {
    /**
     * Resolves the effective Search target. A history override stays active until cleared, even
     * while another track is playing; when the override matches the playing track, it behaves as
     * the live playing track (allowing real-time overlay and per-song offset tuning).
     */
    fun resolve(
        overrideTarget: SearchTarget?,
        playingTitle: String,
        playingArtist: String
    ): SearchTarget {
        if (overrideTarget != null && overrideTarget.title.isNotBlank()) {
            val matchesPlaying = matchesTrack(
                overrideTarget.trackKey,
                playingTitle,
                playingArtist
            )
            return overrideTarget.copy(fromHistory = !matchesPlaying)
        }
        return SearchTarget(title = playingTitle, artist = playingArtist, fromHistory = false)
    }

    /**
     * True when [targetTrackKey] names the same track as the active playback identity.
     */
    fun matchesTrack(
        targetTrackKey: String?,
        playingTitle: String?,
        playingArtist: String?
    ): Boolean {
        val target = targetTrackKey?.trim()?.lowercase().orEmpty()
        if (target.isBlank() || target == "|") return false
        val title = playingTitle?.trim().orEmpty()
        if (title.isBlank()) return false
        val targetTitle = target.substringBefore('|').trim()
        val targetArtist = target.substringAfter('|', "").trim()
        val playingKey = SearchTarget.trackKeyOf(title, playingArtist)
        if (target == playingKey) return true
        // Older history rows may lack an artist; match by normalized title only in that case.
        return targetArtist.isBlank() && targetTitle == title.lowercase()
    }

    /**
     * Decides whether an incoming lyric injection should update the live MediaSession overlay for
     * the active player session. When [trackKey] is present, it must match the playing track so
     * manually binding or confirming "no lyrics" for a history track never clobbers the live song.
     */
    fun shouldApplyToActiveSession(
        isManual: Boolean,
        trackKey: String?,
        playingTitle: String?,
        playingArtist: String?,
        requestedGeneration: Long,
        activeGeneration: Long
    ): Boolean {
        if (!trackKey.isNullOrBlank()) {
            return matchesTrack(trackKey, playingTitle, playingArtist)
        }
        if (isManual) return false
        return requestedGeneration <= 0L || activeGeneration == requestedGeneration
    }
}
