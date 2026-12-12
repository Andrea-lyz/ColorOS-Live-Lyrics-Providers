package io.github.andrealtb.coloroslyrics.provider.universal

/**
 * Keeps the single lyric worker on the track each player is playing now.
 *
 * Every lookup a player asks for is registered as that player's latest track. A lookup for a
 * different track is superseded once a newer one is registered: it is skipped while still queued
 * and stops before its next source while running. A newer generation of the same title/artist
 * does not supersede, so metadata that flickers between generations cannot cancel a lookup whose
 * result the next generation reads from the cache.
 */
internal class UniversalFetchGate {
    private val latestTrackByPackage = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun register(ownerPackage: String, title: String, artist: String) {
        latestTrackByPackage[ownerPackage] = trackKey(title, artist)
    }

    fun isSuperseded(ownerPackage: String, title: String, artist: String): Boolean {
        val latest = latestTrackByPackage[ownerPackage] ?: return false
        return latest != trackKey(title, artist)
    }

    companion object {
        fun trackKey(title: String, artist: String): String =
            "${title.trim()}|${artist.trim()}".lowercase()

        /**
         * True when the only lookup title is the MediaSession description and the track has no
         * duration. Amazon Music publishes such a placeholder (no title key, a fixed description)
         * around every track change; searching it misses every source and blocks the worker.
         */
        fun isPlaceholderLookup(
            resolvedTitle: String?,
            incomingTitle: String?,
            recoveredTitle: String?,
            durationMs: Long?
        ): Boolean = resolvedTitle.isNullOrBlank() &&
            incomingTitle.isNullOrBlank() &&
            recoveredTitle.isNullOrBlank() &&
            (durationMs ?: 0L) <= 0L
    }
}
