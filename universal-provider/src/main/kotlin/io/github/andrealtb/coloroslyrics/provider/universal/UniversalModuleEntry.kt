package io.github.andrealtb.coloroslyrics.provider.universal

import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.UserHandle
import android.os.SystemClock
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.DiagnosticEvent
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.StructuredDiagnostics
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.DiagnosticHasher
import io.github.andrealtb.coloroslyrics.provider.universal.session.ActiveSessionSelector
import io.github.andrealtb.coloroslyrics.provider.universal.session.BluetoothLyricDemux
import io.github.andrealtb.coloroslyrics.provider.universal.session.PlaybackClockQuality
import io.github.andrealtb.coloroslyrics.provider.universal.session.PlaybackStates
import io.github.andrealtb.coloroslyrics.provider.universal.session.RawSessionMetadata
import io.github.andrealtb.coloroslyrics.provider.universal.session.ResolvedSession
import io.github.andrealtb.coloroslyrics.provider.universal.session.SessionObservation
import io.github.andrealtb.coloroslyrics.provider.universal.session.SessionRepository
import io.github.andrealtb.coloroslyrics.provider.universal.session.TrackDescriptor
import io.github.andrealtb.coloroslyrics.provider.universal.session.TrackIdentityResolver
import io.github.andrealtb.coloroslyrics.provider.universal.session.UniversalMonitorSnapshot
import io.github.andrealtb.coloroslyrics.provider.universal.cache.UniversalLyricCache
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import org.json.JSONObject

class UniversalModuleEntry : XposedModule() {
    companion object {
        private val DEFAULT_BOUND_PACKAGES = setOf(
            "com.salt.music",
            "com.apple.android.music",
            "com.spotify.music",
            "remix.myplayer",
            "com.maxmpz.audioplayer",
            "ink.trantor.coneplayer"
        )
        private const val BINDINGS_FILE_PATH = "/data/system/universal_bindings.json"
        private const val APP_BINDINGS_FILE_PATH =
            "/data/user/0/io.github.andrealtb.coloroslyrics.provider.universal/files/universal_bound_packages.json"
    }

    private val repository = SessionRepository(
        resolver = TrackIdentityResolver(),
        selector = ActiveSessionSelector()
    )
    @Volatile
    private var latestSnapshotText: String? = null
    @Volatile
    private var lastBroadcastSnapshotText: String? = null
    @Volatile
    private var lastBroadcastArtworkRevision = 0L
    private val snapshotLock = Any()
    /**
     * Recent bound-player tracks with their latest lyric status, sent with every snapshot. Kept
     * here because the app misses broadcasts while it is frozen or not running. Written under
     * [snapshotLock].
     */
    @Volatile
    private var recentHistory = ""
    @Volatile
    private var historyCleared = false
    private var historyClearedForKey: String? = null
    private val configExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "UniversalConfigWriter").apply { isDaemon = true }
    }
    @Volatile
    private var receiverRegistered = false
    private var lastSelectedInstanceId: String? = null
    private var lastGeneration: Long? = null
    private val isOverriding = ThreadLocal<Boolean>()
    @Volatile
    private var boundPackages: Set<String> = emptySet()
    @Volatile
    private var cachedMetadataField: Field? = null
    @Volatile
    private var cachedLockField: Field? = null
    @Volatile
    private var cachedPushMetadataUpdateMethod: Method? = null
    private val realLyricsByPackage = java.util.concurrent.ConcurrentHashMap<String, String>()
    /**
     * Title/artist the lyric lookup used when the resolved identity had no title yet
     * (`package|generation`). The monitor snapshot shows the same identity the lyric matched.
     */
    private val lookupIdentityByKey = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String?>>()
    private val activeRecords = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val backgroundExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "UniversalLyricWorker").apply { isDaemon = true }
    }
    /**
     * SystemUI creates its media card asynchronously after the first
     * MediaSession callback.  A metadata push that happens before that card
     * exists can be missed, which is why a cold-start track used to require a
     * manual skip.  Keep a tiny, bounded replay queue for the freshly fetched
     * payload; each replay is generation guarded and therefore cannot leak a
     * previous song into the current session.
     */
    private val metadataReplayExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "UniversalLyricMetadataReplay").apply { isDaemon = true }
    }
    private val aggregator by lazy { UniversalFeatureConfig.ensureLoaded(); io.github.andrealtb.coloroslyrics.provider.universal.api.LyricsSourceAggregator() }
    @Volatile
    private var sourcePriority: List<io.github.andrealtb.coloroslyrics.provider.universal.api.LyricsSourceAggregator.SourceId> =
        io.github.andrealtb.coloroslyrics.provider.universal.LyricsSourceConfigStore.decode(loadSourceConfig()).mapNotNull {
            runCatching { io.github.andrealtb.coloroslyrics.provider.universal.api.LyricsSourceAggregator.SourceId.valueOf(it) }.getOrNull()
        }
    @Volatile
    private var wordTimingEnabled: Boolean = loadWordTimingEnabled()
    @Volatile
    private var translationEnabled: Boolean = loadTranslationEnabled()
    @Volatile
    private var rawLyricEnabled: Boolean = loadRawLyricEnabled()
    @Volatile
    private var debugEnabled: Boolean = loadDebugEnabled()
    @Volatile
    private var clockLineFallbackEnabled: Boolean = loadClockLineFallbackEnabled()
    /** Read-only PlaybackState grain per player; coarse clocks publish line-timed rawLyric. */
    private val clockQuality = PlaybackClockQuality()
    private val scheduledIdentitySettle = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val fetchBackoffUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val fetchGate = UniversalFetchGate()
    private val songOffsets = UniversalSongOffsets(java.io.File("/data/system/universal_song_offsets.json"))
    /** Last offset-shifted payload per player, so repeated metadata pushes do not shift again. */
    private class OffsetPayload(
        val base: String,
        val trackKey: String?,
        val playerMs: Int,
        val songRevision: Long,
        val published: String
    )
    private val offsetPayloads = java.util.concurrent.ConcurrentHashMap<String, OffsetPayload>()
    private data class ArtworkSnapshot(
        val source: java.lang.ref.WeakReference<android.graphics.Bitmap>,
        val sourceGenerationId: Int,
        val bitmap: android.graphics.Bitmap,
        val revision: Long
    )
    private val nextArtworkRevision = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtimeNanos())
    private val artworkByPackage = java.util.concurrent.ConcurrentHashMap<String, ArtworkSnapshot>()

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        runCatching {
            io.github.andrealtb.coloroslyrics.provider.runtimediagnostics.ProviderRuntimeDiagnostics.initialize(
                moduleApplicationInfo.packageName, param.processName,
                io.github.andrealtb.coloroslyrics.provider.core.diagnostics.ProviderBuildIdentity.describe(javaClass),
                "$frameworkName / $frameworkVersion ($frameworkVersionCode)", apiVersion, frameworkProperties)
        }
        StructuredDiagnostics.configure(debugEnabled = debugEnabled)
        io.github.andrealtb.coloroslyrics.provider.runtimediagnostics.ProviderRuntimeDiagnostics.configConsumed(
            debugEnabled, -1L, "BOOTSTRAP_NO_REVISION")
        StructuredDiagnostics.logInfo(
            DiagnosticEvent(
                component = UniversalDiagnostics.COMPONENT,
                area = "bootstrap",
                event = "MODULE_LOADED",
                process = param.processName,
                reason = "framework=${frameworkName} api=${apiVersion} buildId=" +
                    io.github.andrealtb.coloroslyrics.provider.core.diagnostics.ProviderBuildIdentity.describe(javaClass)
            )
        )
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        val classLoader = param.classLoader
        val stubClass = classLoader.loadClass("com.android.server.media.MediaSessionRecord\$SessionStub")
        val recordClass = classLoader.loadClass("com.android.server.media.MediaSessionRecord")
        val setMetadata = stubClass.getDeclaredMethod(
            "setMetadata",
            MediaMetadata::class.java,
            java.lang.Long.TYPE,
            String::class.java
        )
        val setPlaybackState = stubClass.getDeclaredMethod(
            "setPlaybackState",
            PlaybackState::class.java
        )
        // ColorOS 17 (Android 17) refactored SessionStub: the record is now held through the
        // field "mRecord" as a WeakReference; older builds used the synthetic outer field
        // "this$0" (a direct reference). Resolve by known names first, then by any field
        // typed as the record, and unwrap the weak reference when reading.
        val recordField = arrayOf("this\$0", "mRecord").firstNotNullOfOrNull { name ->
            runCatching { stubClass.getDeclaredField(name) }.getOrNull()
        } ?: stubClass.declaredFields.firstOrNull { it.type.name == recordClass.name }
        ?: error("SessionStub record reference field not found")
        recordField.isAccessible = true
        fun recordOf(stub: Any?): Any? {
            if (stub == null) return null
            val raw = recordField.get(stub) ?: return null
            return if (raw is java.lang.ref.WeakReference<*>) raw.get() else raw
        }
        val packageField = fieldOrNull(recordClass, "mPackageName")
        val userField = fieldOrNull(recordClass, "mUserId")
        val metadataField = fieldOrNull(recordClass, "mMetadata")
        val playbackField = fieldOrNull(recordClass, "mPlaybackState")
        val contextField = fieldOrNull(recordClass, "mContext")
        val lockField = fieldOrNull(recordClass, "mLock")
        val pushMetadataUpdateMethod = runCatching {
            recordClass.getDeclaredMethod("pushMetadataUpdate").apply { isAccessible = true }
        }.getOrNull()
        val pushSessionDestroyedMethod = runCatching {
            recordClass.getDeclaredMethod("pushSessionDestroyed").apply { isAccessible = true }
        }.getOrNull()
        boundPackages = loadBoundPackages()
        repository.updateBoundFilter(boundPackages, SystemClock.elapsedRealtime())
        scheduleRequestReceiverRegistration()
        currentSystemContext()?.let { UniversalBridgeBindingNotifier.notify(it, boundPackages) }
        hook(setMetadata)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId("universal:setMetadata")
            .intercept { chain ->
                val stub = chain.thisObject
                val record = recordOf(stub) ?: return@intercept chain.proceed()
                val ownerPackage = packageField?.get(record) as? String ?: return@intercept chain.proceed()
                val commandContext = (contextField?.get(record) as? Context) ?: currentSystemContext()
                commandContext?.let(::ensureRequestReceiver)
                val incoming = chain.getArg(0) as? MediaMetadata
                UniversalDiagnostics.metadataHookEntered(
                    ownerPackage,
                    incoming != null,
                    incoming?.getString(MediaMetadata.METADATA_KEY_TITLE),
                    incoming?.getString(MediaMetadata.METADATA_KEY_ARTIST),
                    incoming?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                    chain.getArg(2) as? String
                )
                if (!boundPackages.contains(ownerPackage)) {
                    refreshBindingsFromDisk()
                    if (!boundPackages.contains(ownerPackage)) {
                        UniversalDiagnostics.metadataFiltered(ownerPackage, boundPackages.size)
                        return@intercept chain.proceed()
                    }
                }
                cachedMetadataField = metadataField
                cachedLockField = lockField
                cachedPushMetadataUpdateMethod = pushMetadataUpdateMethod
                activeRecords[ownerPackage] = record

                if (incoming != null) {
                    try {
                        val rewritten = enrichMetadataBeforeSet(
                            record,
                            ownerPackage,
                            incoming,
                            chain.getArg(2) as? String,
                            userField,
                            playbackField,
                            contextField
                        )
                        if (rewritten != null) {
                            val newArgs = chain.args.toTypedArray()
                            newArgs[0] = rewritten
                            return@intercept chain.proceed(newArgs)
                        }
                    } catch (error: Throwable) {
                        UniversalDiagnostics.metadataHookFailed(ownerPackage, error)
                    }
                }
                chain.proceed()
            }
        hookAfter(setPlaybackState, "setPlaybackState") {
            val record = recordOf(it) ?: return@hookAfter
            publish(record, packageField, userField, metadataField, playbackField, contextField, lockField, pushMetadataUpdateMethod)
        }
        if (pushSessionDestroyedMethod != null) {
            hookAfter(pushSessionDestroyedMethod, "pushSessionDestroyed") {
                val record = it
                val sessionId = System.identityHashCode(record).toString(16)
                repository.drop(sessionId, SystemClock.elapsedRealtime())
            }
        }
        StructuredDiagnostics.logInfo(
            DiagnosticEvent(
                component = UniversalDiagnostics.COMPONENT,
                area = "bootstrap",
                event = "SYSTEM_SERVER_HOOKED",
                process = "system_server",
                reason = "record=${recordClass.name}"
            )
        )
    }

    private fun hookAfter(method: Method, id: String, block: (Any?) -> Unit) {
        hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId("universal:$id")
            .intercept(AfterHooker(block))
    }

    private class AfterHooker(private val block: (Any?) -> Unit) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            block(chain.thisObject)
            return result
        }
    }

    private fun publish(
        stub: Any,
        packageField: Field?,
        userField: Field?,
        metadataField: Field?,
        playbackField: Field?,
        contextField: Field?,
        lockField: Field?,
        pushMetadataUpdateMethod: Method?
    ) {
        val record = stub
        val ownerPackage = packageField?.get(record) as? String ?: return
        cachedMetadataField = metadataField
        cachedLockField = lockField
        cachedPushMetadataUpdateMethod = pushMetadataUpdateMethod
        activeRecords[ownerPackage] = record

        val context = (contextField?.get(record) as? Context) ?: currentSystemContext()
        context?.let(::ensureRequestReceiver)

        // GATE CHECK: If package is not in user's bound player list, completely ignore it.
        // This prevents video apps (Bilibili, YouTube) from being tracked or hijacking lyrics!
        if (!boundPackages.contains(ownerPackage)) {
            return
        }

        val metadata = metadataField?.get(record) as? MediaMetadata
        metadata?.let { rememberArtwork(ownerPackage, it) }
        val playback = playbackField?.get(record) as? PlaybackState
        val state = playback?.state
        val observation = SessionObservation(
            userId = (userField?.get(record) as? Int) ?: 0,
            ownerPackage = ownerPackage,
            sessionInstanceId = System.identityHashCode(record).toString(16),
            raw = RawSessionMetadata(
                mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
                displayTitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
                albumArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                displaySubtitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                ,playbackQueueItemId = playback?.activeQueueItemId?.takeIf { it >= 0L }
                ,playbackExtrasMediaId = playbackExtrasMediaId(playback)
                ,mediaUri = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
                ,positionMs = playback?.position
            ),
            playbackState = state,
            playing = PlaybackStates.isPlaying(state),
            observedAtElapsedMs = SystemClock.elapsedRealtime()
        )
        repository.setNotificationAccessGranted(true)
        repository.onListenerConnected()
        repository.upsert(observation, boundPackages)
        val snapshot = publishSnapshot(context)

        val recordSession = repository.get(observation.sessionInstanceId)
        if (recordSession != null) {
            UniversalDiagnostics.metadataObserved(recordSession, "after-setPlaybackState")
            noteIdentityGate(recordSession)
            syncSessionLyrics(record, recordSession)
            if (playback != null) observeClockQuality(record, recordSession, playback)
        }
        logSelection(snapshot)
    }

    /** Drops other generations' payloads, re-attaches the current one, and fetches when missing. */
    private fun syncSessionLyrics(record: Any, session: ResolvedSession) {
        val ownerPackage = session.descriptor.ownerPackage
        val currentGen = session.descriptor.trackGeneration
        realLyricsByPackage.keys.filter { it.startsWith("$ownerPackage|") && it != "$ownerPackage|$currentGen" }.forEach {
            realLyricsByPackage.remove(it)
        }
        overlayMetadata(record, session, cachedMetadataField, cachedLockField, cachedPushMetadataUpdateMethod)

        val title = session.descriptor.title
        val existingPayload = realLyricsByPackage["$ownerPackage|$currentGen"]
        val retryUpgradedMiss = shouldRetryMiss(existingPayload, session.descriptor.artist, session.descriptor.durationMs)
        if ((existingPayload.isNullOrBlank() || retryUpgradedMiss) && !title.isNullOrBlank()) {
            if (retryUpgradedMiss) fetchBackoffUntil.remove("$ownerPackage|$currentGen")
            triggerBackgroundFetch(
                ownerPackage,
                title,
                session.descriptor.artist.orEmpty(),
                session.descriptor.album,
                session.descriptor.durationMs,
                currentGen
            )
        }
    }

    private fun logSelection(snapshot: UniversalMonitorSnapshot) {
        val selected = snapshot.selected ?: return
        if (lastSelectedInstanceId != selected.descriptor.sessionInstanceId) {
            UniversalDiagnostics.sessionSelected(selected, snapshot.selectionRevision)
            lastSelectedInstanceId = selected.descriptor.sessionInstanceId
            lastGeneration = selected.descriptor.trackGeneration
        } else if (lastGeneration != selected.descriptor.trackGeneration) {
            UniversalDiagnostics.trackChanged(selected)
            lastGeneration = selected.descriptor.trackGeneration
        }
    }

    /**
     * A held partial identity change (see [TrackIdentityResolver]) must still land when the player
     * sends no further callback, so re-observe the stored payload once its settle window ends.
     */
    private fun noteIdentityGate(session: ResolvedSession) {
        if (session.identityGate != TrackIdentityResolver.GATE_STANDARD) {
            UniversalDiagnostics.identityGate(session)
        }
        val settleAt = session.identitySettleAtElapsedMs ?: return
        val sessionId = session.descriptor.sessionInstanceId
        if (scheduledIdentitySettle.put(sessionId, settleAt) == settleAt) return
        val delayMs = (settleAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 50L
        metadataReplayExecutor.schedule(
            { settleIdentity(session.descriptor.ownerPackage, sessionId, settleAt) },
            delayMs,
            java.util.concurrent.TimeUnit.MILLISECONDS
        )
    }

    private fun settleIdentity(ownerPackage: String, sessionId: String, settleAt: Long) {
        runCatching {
            scheduledIdentitySettle.remove(sessionId, settleAt)
            val latest = repository.get(sessionId) ?: return
            // A newer payload already resolved or restarted the hold.
            if (latest.identitySettleAtElapsedMs != settleAt) return
            repository.upsert(latest.observation.copy(observedAtElapsedMs = SystemClock.elapsedRealtime()), boundPackages)
            val settled = repository.get(sessionId) ?: return
            noteIdentityGate(settled)
            activeRecords[ownerPackage]?.let { syncSessionLyrics(it, settled) }
            logSelection(publishSnapshot(null))
        }.onFailure { error -> UniversalDiagnostics.identitySettleFailed(ownerPackage, error) }
    }

    private fun observeClockQuality(record: Any, session: ResolvedSession, playback: PlaybackState) {
        val ownerPackage = session.descriptor.ownerPackage
        val before = clockQuality.verdict(ownerPackage)
        val after = clockQuality.observe(
            ownerPackage = ownerPackage,
            sessionId = session.descriptor.sessionInstanceId,
            generation = session.descriptor.trackGeneration,
            state = playback.state,
            positionMs = playback.position,
            updateTimeMs = playback.lastPositionUpdateTime,
            speed = playback.playbackSpeed
        )
        if (after == before) return
        UniversalDiagnostics.clockQualityChanged(ownerPackage, before.name, clockQuality.stats(ownerPackage))
        // Downgrade the current track at once; a steadier clock returns to word timing from the
        // next track, so a verdict change cannot flip one track back and forth.
        if (after == PlaybackClockQuality.Verdict.COARSE && clockLineFallbackEnabled && wordTimingEnabled) {
            realLyricsByPackage.replaceAll { key, value ->
                if (key.substringBefore('|') == ownerPackage) publishedPayload(value, ownerPackage) else value
            }
            overlayMetadata(record, session, cachedMetadataField, cachedLockField, cachedPushMetadataUpdateMethod, force = true)
        }
        publishSnapshot(null)
    }

    /**
     * [payload] as published to [ownerPackage]'s metadata: shifted by the player's lyric offset
     * plus the fine-tune set for this track and this lyric ([UniversalSongOffsets]).
     */
    private fun withLyricOffset(ownerPackage: String, trackKey: String?, payload: String): String {
        val playerMs = UniversalFeatureConfig.lyricOffsetMs(ownerPackage)
        val songTuned = trackKey != null && songOffsets.hasAny(ownerPackage)
        if (playerMs == 0 && !songTuned) {
            offsetPayloads.remove(ownerPackage)
            return payload
        }
        val songRevision = songOffsets.revision
        offsetPayloads[ownerPackage]?.let { last ->
            if (last.playerMs == playerMs && last.songRevision == songRevision &&
                last.trackKey == trackKey && last.base == payload) return last.published
        }
        val songMs = if (trackKey != null && songTuned) songOffsetFor(ownerPackage, trackKey, payload) else 0
        val published = UniversalLyricOffset.apply(payload, playerMs + songMs)
        offsetPayloads[ownerPackage] = OffsetPayload(payload, trackKey, playerMs, songRevision, published)
        return published
    }

    private fun songOffsetFor(ownerPackage: String, trackKey: String, payload: String): Int =
        songOffsets.active(ownerPackage, trackKey, UniversalSongOffsets.lyricVersion(runCatching { JSONObject(payload) }.getOrNull()))

    /** The manual-binding key of the track as shown to the user (see [displayIdentity]). */
    private fun trackKeyOf(descriptor: TrackDescriptor): String? {
        val (title, artist) = displayIdentity(descriptor)
        return title?.takeIf { it.isNotBlank() }?.let { UniversalSongOffsets.trackKey(it, artist) }
    }

    /** A changed offset republishes the player's current lyric; nothing is searched again. */
    private fun republishLyricOffset(ownerPackage: String, scope: String) {
        val record = activeRecords[ownerPackage]
        val session = repository.snapshot().sessions.find { it.descriptor.ownerPackage == ownerPackage }
        val stored = session?.let { realLyricsByPackage["$ownerPackage|${it.descriptor.trackGeneration}"] }
        val songMs = if (session != null && !stored.isNullOrBlank()) {
            trackKeyOf(session.descriptor)?.let { songOffsetFor(ownerPackage, it, stored) } ?: 0
        } else 0
        val republished = record != null && !stored.isNullOrBlank()
        UniversalDiagnostics.lyricOffsetChanged(ownerPackage, scope, UniversalFeatureConfig.lyricOffsetMs(ownerPackage), songMs, republished)
        if (record != null && session != null && republished) {
            overlayMetadata(record, session, cachedMetadataField, cachedLockField, cachedPushMetadataUpdateMethod, force = true)
        }
    }

    private fun clockLineFallbackActive(ownerPackage: String): Boolean =
        clockLineFallbackEnabled && clockQuality.verdict(ownerPackage) == PlaybackClockQuality.Verdict.COARSE

    private fun enrichMetadataBeforeSet(
        record: Any,
        ownerPackage: String,
        metadata: MediaMetadata,
        metadataDescription: String?,
        userField: Field?,
        playbackField: Field?,
        contextField: Field?
    ): MediaMetadata? {
        rememberArtwork(ownerPackage, metadata)
        val playback = playbackField?.get(record) as? PlaybackState
        val state = playback?.state
        val observation = SessionObservation(
            userId = (userField?.get(record) as? Int) ?: 0,
            ownerPackage = ownerPackage,
            sessionInstanceId = System.identityHashCode(record).toString(16),
            raw = RawSessionMetadata(
                mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
                displayTitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
                albumArtist = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                displaySubtitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM),
                durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
                ,playbackQueueItemId = playback?.activeQueueItemId?.takeIf { it >= 0L }
                ,playbackExtrasMediaId = playbackExtrasMediaId(playback)
                ,mediaUri = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
                ,positionMs = playback?.position
            ),
            playbackState = state,
            playing = PlaybackStates.isPlaying(state),
            observedAtElapsedMs = SystemClock.elapsedRealtime()
        )
        repository.setNotificationAccessGranted(true)
        repository.onListenerConnected()
        repository.upsert(observation, boundPackages)

        val context = (contextField?.get(record) as? Context) ?: currentSystemContext()
        context?.let(::ensureRequestReceiver)

        val recordSession = repository.get(observation.sessionInstanceId)
        if (recordSession == null) {
            publishSnapshot(context)
            return null
        }
        UniversalDiagnostics.metadataObserved(recordSession, "before-setMetadata")
        noteIdentityGate(recordSession)
        val currentGen = recordSession.descriptor.trackGeneration

        realLyricsByPackage.keys.filter { it.startsWith("$ownerPackage|") && it != "$ownerPackage|$currentGen" }.forEach {
            realLyricsByPackage.remove(it)
        }

        // During Salt cold start the resolver can temporarily reject the
        // stored title as Bluetooth lyric churn even though this incoming
        // metadata already contains the clean track identity. Use it as a
        // guarded lookup fallback so the first song does not require a skip.
        val descriptionParts = metadataDescription?.split(",").orEmpty().map { it.trim() }
        val descriptionTitle = descriptionParts.firstOrNull()
            ?.takeIf { it.isNotEmpty() && !BluetoothLyricDemux.looksLikeLyricTitle(it) }
        val descriptionArtist = descriptionParts.getOrNull(1)?.takeIf { it.isNotEmpty() }
        val incomingTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim()?.takeIf { it.isNotEmpty() && !BluetoothLyricDemux.looksLikeLyricTitle(it) }
        val incomingArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val recovered = if (recordSession.descriptor.title == null && incomingTitle == null) {
            recoverIdentityFromCache(
                metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
                recordSession.descriptor.artist ?: incomingArtist,
                recordSession.descriptor.album ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM),
                recordSession.descriptor.durationMs
            )
        } else null
        val title = recordSession.descriptor.title ?: incomingTitle ?: recovered?.first ?: descriptionTitle
        val artist = recordSession.descriptor.artist ?: incomingArtist ?: descriptionArtist
        val album = recordSession.descriptor.album
        val durationMs = recordSession.descriptor.durationMs
        val cacheKey = "$ownerPackage|$currentGen"
        lookupIdentityByKey.keys.filter { it.startsWith("$ownerPackage|") && it != cacheKey }
            .forEach(lookupIdentityByKey::remove)
        if (recordSession.descriptor.title == null && !title.isNullOrBlank()) {
            lookupIdentityByKey[cacheKey] = title to artist
        }

        var realJson = realLyricsByPackage[cacheKey]
        val retryUpgradedMiss = shouldRetryMiss(realJson, artist, durationMs)
        if ((realJson.isNullOrBlank() || retryUpgradedMiss) && !title.isNullOrBlank()) {
            if (retryUpgradedMiss) fetchBackoffUntil.remove(cacheKey)
            val manualKey = bindingKey(title, artist.orEmpty())
            val manual = loadManualBinding(manualKey)
            if (!manual.isNullOrBlank()) {
                realJson = updateGeneration(manual, currentGen, ownerPackage)
                realLyricsByPackage[cacheKey] = realJson
            } else {
                val cached = loadCachedLyric(title, artist.orEmpty())
                // An automatically missed track is retried; only a real lyric or a user decision wins.
                if (!cached.isNullOrBlank() && !NoLyricPolicy.isRetryableMiss(cached)) {
                    realJson = updateGeneration(cached, currentGen, ownerPackage)
                    realLyricsByPackage[cacheKey] = realJson
                } else if (UniversalFetchGate.isPlaceholderLookup(
                        recordSession.descriptor.title, incomingTitle, recovered?.first, durationMs
                    )
                ) {
                    // The caches were checked above; a placeholder title never reaches the network.
                    UniversalDiagnostics.fetchSkipped(ownerPackage, currentGen, "placeholder")
                } else {
                    triggerBackgroundFetch(ownerPackage, title, artist.orEmpty(), album, durationMs, currentGen)
                }
            }
        }
        // Publish after the lookup so a cache hit is not reported as pending.
        publishSnapshot(context)

        if (!realJson.isNullOrBlank() && !NoLyricPolicy.isRetryableMiss(realJson)) {
            UniversalDiagnostics.lyricInfoAttached(ownerPackage, currentGen, "metadata-rewrite")
            // Same identity as the overlay path and the snapshot, so the fine-tune cannot flip between them.
            val published = withLyricOffset(ownerPackage, trackKeyOf(recordSession.descriptor), realJson)
            return MediaMetadata.Builder(metadata).putString("lyricInfo", published).build()
        }

        return null
    }

    private fun overlayMetadata(
        record: Any,
        session: ResolvedSession,
        metadataField: Field?,
        lockField: Field?,
        pushMetadataUpdateMethod: Method?,
        force: Boolean = false
    ) {
        if (isOverriding.get() == true) return
        val ownerPackage = session.descriptor.ownerPackage
        if (!boundPackages.contains(ownerPackage)) {
            return
        }
        val gen = session.descriptor.trackGeneration
        val storedJson = realLyricsByPackage["$ownerPackage|$gen"]
        if (storedJson.isNullOrBlank() || NoLyricPolicy.isRetryableMiss(storedJson)) {
            return
        }
        val realJson = withLyricOffset(ownerPackage, trackKeyOf(session.descriptor), storedJson)
        val originalMetadata = metadataField?.get(record) as? MediaMetadata ?: return
        val existing = originalMetadata.getString("lyricInfo")
        val genMarker = "\"sessionGeneration\":$gen"
        if (!force && existing != null && existing.contains("[CLLUniversal]") && existing.contains(genMarker) && existing == realJson) {
            return
        }
        if (UniversalMetadataOverlayPolicy.shouldPreserveExisting(existing, force)) {
            return
        }

        try {
            isOverriding.set(true)
            val builder = MediaMetadata.Builder(originalMetadata)
            builder.putString("lyricInfo", realJson)
            val newMetadata = builder.build()

            val lock = lockField?.get(record) ?: record
            synchronized(lock) {
                metadataField?.set(record, newMetadata)
            }

            pushMetadataUpdateMethod?.invoke(record)

            StructuredDiagnostics.logInfo(
                DiagnosticEvent(
                    component = UniversalDiagnostics.COMPONENT,
                    area = "overlay",
                    event = "LYRIC_OVERLAY_INJECTED",
                    session = session.descriptor.sessionInstanceId,
                    generation = session.descriptor.trackGeneration,
                    reason = "bytes=${realJson.length}"
                )
            )
        } catch (t: Throwable) {
            StructuredDiagnostics.logWarning(
                DiagnosticEvent(
                    component = UniversalDiagnostics.COMPONENT,
                    area = "overlay",
                    event = "LYRIC_OVERLAY_FAILED",
                    session = session.descriptor.sessionInstanceId,
                    generation = session.descriptor.trackGeneration,
                    reason = t.message
                )
            )
        } finally {
            isOverriding.set(false)
        }
    }


    /**
     * At early boot (`onSystemServerLoaded`) ActivityManagerService is not yet ready, so the
     * first `registerReceiver` attempt fails. Retry on a short backoff so commands like
     * `ACTION_CLEAR_CACHE` work right after reboot before any player has emitted metadata.
     */
    private fun scheduleRequestReceiverRegistration(attempt: Int = 0) {
        if (receiverRegistered) return
        currentSystemContext()?.let(::ensureRequestReceiver)
        if (receiverRegistered) return
        val delaysSec = longArrayOf(2L, 5L, 10L, 15L, 30L)
        if (attempt >= delaysSec.size) return
        metadataReplayExecutor.schedule(
            { scheduleRequestReceiverRegistration(attempt + 1) },
            delaysSec[attempt],
            java.util.concurrent.TimeUnit.SECONDS
        )
    }

    private fun ensureRequestReceiver(context: Context) {
        io.github.andrealtb.coloroslyrics.provider.runtimediagnostics.ProviderRuntimeDiagnostics.register(context)
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            try {
                val filter = IntentFilter().apply {
                    addAction(UniversalSnapshotStore.ACTION_REQUEST_SNAPSHOT)
                    addAction(UniversalSnapshotStore.ACTION_UPDATE_PLAYER_BINDINGS)
                    addAction(UniversalSnapshotStore.ACTION_INJECT_REAL_LYRIC)
                    addAction(UniversalSnapshotStore.ACTION_UPDATE_SOURCE_CONFIG)
                    addAction(UniversalSnapshotStore.ACTION_SET_SONG_OFFSET)
                    addAction(UniversalSnapshotStore.ACTION_CLEAR_CACHE)
                    addAction(UniversalSnapshotStore.ACTION_RESTORE_AUTO_LYRIC)
                    addAction(UniversalFeatureConfig.ACTION_UPDATE)
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        when (intent?.action) {
                            UniversalSnapshotStore.ACTION_REQUEST_SNAPSHOT -> {
                                publishSnapshot(context, force = true)
                            }
                            UniversalFeatureConfig.ACTION_UPDATE -> {
                                val change = UniversalFeatureConfig.consume(intent)
                                if (change.ttmlChanged) retryMissedTracks()
                                change.offsetPackages.forEach { republishLyricOffset(it, "player") }
                                publishSnapshot(context, force = true)
                            }
                            UniversalSnapshotStore.ACTION_UPDATE_PLAYER_BINDINGS -> {
                                val list = intent.getStringArrayListExtra(UniversalSnapshotStore.EXTRA_BOUND_PACKAGES)
                                if (list != null) {
                                    boundPackages = PlayerBindingPolicy.sanitize(list.toSet())
                                    persistBoundPackages(boundPackages)
                                    repository.updateBoundFilter(boundPackages, SystemClock.elapsedRealtime())
                                    UniversalBridgeBindingNotifier.notify(context, boundPackages)
                                    publishSnapshot(context)
                                    StructuredDiagnostics.logInfo(
                                        DiagnosticEvent(
                                            component = UniversalDiagnostics.COMPONENT,
                                            area = "bindings",
                                            event = "PLAYER_BINDINGS_UPDATED",
                                            reason = "count=${boundPackages.size}"
                                        )
                                    )
                                } else {
                                    StructuredDiagnostics.logWarning(
                                        DiagnosticEvent(
                                            component = UniversalDiagnostics.COMPONENT,
                                            area = "bindings",
                                            event = "PLAYER_BINDINGS_UPDATE_EMPTY",
                                            reason = "missing extra_bound_packages"
                                        )
                                    )
                                }
                            }
                            UniversalSnapshotStore.ACTION_INJECT_REAL_LYRIC -> {
                                val pkg = intent.getStringExtra(UniversalSnapshotStore.EXTRA_OWNER_PACKAGE).orEmpty()
                                val gen = intent.getLongExtra(UniversalSnapshotStore.EXTRA_GENERATION, -1L)
                                val lyricInfo = intent.getStringExtra(UniversalSnapshotStore.EXTRA_LYRIC_INFO) ?: return
                                val isManual = intent.getBooleanExtra("extra_is_manual", false)
                                val trackKey = intent.getStringExtra("extra_track_key")
                                val payload = runCatching { JSONObject(lyricInfo) }.getOrNull()
                                val targetTitle = payload?.optString("songName").orEmpty()
                                    .ifBlank { trackKey?.substringBefore("|").orEmpty() }
                                val targetArtist = payload?.optString("artist").orEmpty()
                                    .ifBlank { trackKey?.substringAfter("|", "").orEmpty() }
                                if (isManual && !trackKey.isNullOrBlank() && trackKey != "|") {
                                    saveManualBinding(trackKey, lyricInfo)
                                    saveCachedLyric(targetTitle, targetArtist, lyricInfo)
                                }
                                val activeSession = pkg.takeIf { it.isNotBlank() }?.let { owner ->
                                    repository.snapshot().sessions.find { it.descriptor.ownerPackage == owner }
                                }
                                val (playingTitle, playingArtist) = activeSession?.descriptor?.let(::displayIdentity) ?: (null to null)
                                val applyLive = activeSession != null && SearchTargetPolicy.shouldApplyToActiveSession(
                                    isManual = isManual,
                                    trackKey = trackKey,
                                    playingTitle = playingTitle,
                                    playingArtist = playingArtist,
                                    requestedGeneration = gen,
                                    activeGeneration = activeSession.descriptor.trackGeneration
                                )
                                if (applyLive) {
                                    val liveGen = activeSession!!.descriptor.trackGeneration
                                    val cacheKey = if (liveGen > 0) "$pkg|$liveGen" else pkg
                                    realLyricsByPackage[cacheKey] = publishedPayload(lyricInfo, pkg)
                                    activeRecords[pkg]?.let { activeRecord ->
                                        overlayMetadata(activeRecord, activeSession, cachedMetadataField, cachedLockField, cachedPushMetadataUpdateMethod, force = true)
                                    }
                                    synchronized(snapshotLock) {
                                        historyCleared = false
                                        historyClearedForKey = null
                                    }
                                } else if (isManual && targetTitle.isNotBlank()) {
                                    UniversalLyricHistory.row(
                                        targetTitle,
                                        targetArtist,
                                        lyricSourceOf(payload),
                                        lyricStatusOf(payload)
                                    )?.let { row ->
                                        synchronized(snapshotLock) {
                                            historyCleared = false
                                            historyClearedForKey = null
                                            recentHistory = UniversalLyricHistory.replaceInPlace(recentHistory, row)
                                        }
                                    }
                                }
                                publishSnapshot(context, force = true)
                            }
                            UniversalSnapshotStore.ACTION_SET_SONG_OFFSET -> {
                                val pkg = intent.getStringExtra(UniversalSnapshotStore.EXTRA_OWNER_PACKAGE) ?: return
                                val trackKey = intent.getStringExtra(UniversalSnapshotStore.EXTRA_TRACK_KEY)?.takeIf { it.isNotBlank() } ?: return
                                val version = intent.getStringExtra(UniversalSnapshotStore.EXTRA_LYRIC_VERSION)
                                    ?.takeIf { it.isNotBlank() } ?: return
                                songOffsets.set(pkg, trackKey, version, intent.getIntExtra(UniversalSnapshotStore.EXTRA_OFFSET_MS, 0))
                                republishLyricOffset(pkg, "song")
                                publishSnapshot(context, force = true)
                            }
                            UniversalSnapshotStore.ACTION_UPDATE_SOURCE_CONFIG -> {
                                val encoded = intent.getStringExtra(UniversalSnapshotStore.EXTRA_SOURCE_PRIORITY) ?: return
                                val priority = LyricsSourceConfigStore.decode(encoded).mapNotNull {
                                    runCatching { io.github.andrealtb.coloroslyrics.provider.universal.api.LyricsSourceAggregator.SourceId.valueOf(it) }.getOrNull()
                                }
                                val wordTiming = intent.getBooleanExtra(UniversalSnapshotStore.EXTRA_WORD_TIMING_ENABLED, wordTimingEnabled)
                                val translation = intent.getBooleanExtra(UniversalSnapshotStore.EXTRA_TRANSLATION_ENABLED, translationEnabled)
                                val rawLyric = intent.getBooleanExtra(UniversalSnapshotStore.EXTRA_RAW_LYRIC_ENABLED, rawLyricEnabled)
                                val debug = intent.getBooleanExtra(UniversalSnapshotStore.EXTRA_DEBUG_ENABLED, debugEnabled)
                                val clockFallback = intent.getBooleanExtra(
                                    UniversalSnapshotStore.EXTRA_CLOCK_LINE_FALLBACK_ENABLED,
                                    clockLineFallbackEnabled
                                )
                                val priorityChanged = priority != sourcePriority
                                val wordTimingChanged = wordTiming != wordTimingEnabled
                                val translationChanged = translation != translationEnabled
                                val rawLyricChanged = rawLyric != rawLyricEnabled
                                val debugChanged = debug != debugEnabled
                                val clockFallbackChanged = clockFallback != clockLineFallbackEnabled
                                sourcePriority = priority
                                wordTimingEnabled = wordTiming
                                translationEnabled = translation
                                rawLyricEnabled = rawLyric
                                debugEnabled = debug
                                clockLineFallbackEnabled = clockFallback
                                // Only a processing downgrade may rewrite the in-memory payloads;
                                // upgrades apply from the full cached payload when the next track loads.
                                if ((wordTimingChanged && !wordTiming) || (rawLyricChanged && !rawLyric) ||
                                    (translationChanged && !translation) || (clockFallbackChanged && clockFallback)) {
                                    realLyricsByPackage.replaceAll { key, value -> publishedPayload(value, key.substringBefore('|')) }
                                }
                                if (debugChanged) {
                                    StructuredDiagnostics.configure(debugEnabled = debug)
                                }
                                configExecutor.execute {
                                    if (priorityChanged) persistSourceConfig(priority)
                                    if (wordTimingChanged) persistWordTimingEnabled(wordTiming)
                                    if (translationChanged) persistTranslationEnabled(translation)
                                    if (rawLyricChanged) persistRawLyricEnabled(rawLyric)
                                    if (debugChanged) persistDebugEnabled(debug)
                                    if (clockFallbackChanged) persistClockLineFallbackEnabled(clockFallback)
                                }
                                io.github.andrealtb.coloroslyrics.provider.runtimediagnostics.ProviderRuntimeDiagnostics.configConsumed(
                                    debugEnabled, runCatching { intent.getLongExtra(UniversalSnapshotStore.EXTRA_CONFIG_REVISION, -1L) }.getOrDefault(-1L), "CONSUMED")
                                if (priorityChanged) retryMissedTracks()
                                UniversalDiagnostics.sourceConfigUpdated(sourcePriority.map { it.name })
                                // The home screen shows whether the current player is on the clock fallback.
                                publishSnapshot(context)
                            }
                            UniversalSnapshotStore.ACTION_RESTORE_AUTO_LYRIC -> {
                                val pkg = intent.getStringExtra(UniversalSnapshotStore.EXTRA_OWNER_PACKAGE).orEmpty()
                                val trackKey = intent.getStringExtra(UniversalSnapshotStore.EXTRA_TRACK_KEY)
                                    ?.takeIf { it.isNotBlank() && it != "|" } ?: return
                                val gen = intent.getLongExtra(UniversalSnapshotStore.EXTRA_GENERATION, -1L)
                                restoreAutomaticLyric(pkg, trackKey, gen)
                                publishSnapshot(context, force = true)
                            }
                            UniversalSnapshotStore.ACTION_CLEAR_CACHE -> {
                                val cleared = UniversalLyricCache.clear()
                                UniversalManualBindings.clear()
                                // Drop negative, missed, and manual entries so confirmed "no lyric"
                                // and manual bindings do not linger in memory, while keeping an
                                // already-published automatic lyric for the active generation from
                                // immediately re-fetching on the next 1s playback tick.
                                val droppedPackages = mutableSetOf<String>()
                                realLyricsByPackage.entries
                                    .filter { (_, value) ->
                                        runCatching {
                                            val obj = JSONObject(value)
                                            obj.optBoolean("noLyric", false) ||
                                                obj.optString("lyric").isBlank() ||
                                                obj.optString("source").contains("manual", ignoreCase = true)
                                        }.getOrDefault(true)
                                    }
                                    .forEach { entry ->
                                        realLyricsByPackage.remove(entry.key)
                                        droppedPackages += entry.key.substringBefore('|')
                                    }
                                fetchBackoffUntil.clear()
                                val liveSnapshot = repository.snapshot()
                                droppedPackages.forEach { pkg ->
                                    activeRecords[pkg]?.let(::withdrawPublishedLyric)
                                    val session = liveSnapshot.sessions.find { it.descriptor.ownerPackage == pkg }
                                    val descriptor = session?.descriptor
                                    if (descriptor != null && descriptor.playing && boundPackages.contains(pkg)) {
                                        val (title, artist) = displayIdentity(descriptor)
                                        if (!title.isNullOrBlank()) {
                                            triggerBackgroundFetch(
                                                pkg,
                                                title,
                                                artist.orEmpty(),
                                                descriptor.album,
                                                descriptor.durationMs,
                                                descriptor.trackGeneration
                                            )
                                        }
                                    }
                                }
                                synchronized(snapshotLock) {
                                    recentHistory = ""
                                    historyCleared = true
                                    historyClearedForKey = liveSnapshot.selected?.descriptor?.let {
                                        "${it.ownerPackage}|${it.trackGeneration}"
                                    }
                                    val updated = format(
                                        liveSnapshot.selected,
                                        liveSnapshot.sessions.size,
                                        liveSnapshot.selectionRevision
                                    )
                                    latestSnapshotText = updated
                                    (c ?: context ?: currentSystemContext())?.let { ctx ->
                                        sendSnapshotBroadcast(ctx, updated, cacheCleared = cleared.songs, force = true)
                                    }
                                }
                            }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
                receiverRegistered = true
                UniversalDiagnostics.commandReceiverRegistered(true)
                requestPlayerBindingsSync(context)
            } catch (error: Throwable) {
                UniversalDiagnostics.commandReceiverRegistered(false, error.javaClass.simpleName)
            }
        }
    }

    private fun requestPlayerBindingsSync(context: Context) {
        val intent = Intent(UniversalSnapshotStore.ACTION_REQUEST_PLAYER_BINDINGS_SYNC).apply {
            setPackage("io.github.andrealtb.coloroslyrics.provider.universal")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            addFlags(0x01000000)
        }
        val sent = UniversalBridgeBindingNotifier.sendSafely(context, intent)
        UniversalDiagnostics.bridgeBindingsNotified(
            boundPackages.size,
            "provider-bindings-request",
            sent.isSuccess,
            sent.exceptionOrNull()?.javaClass?.simpleName
        )
    }

    /**
     * Formats the live session and lyric state, so a finished fetch reaches the UI without waiting
     * for the player's next callback. Serialized: a slower thread cannot broadcast an older status.
     */
    private fun publishSnapshot(context: Context?, force: Boolean = false): UniversalMonitorSnapshot =
        synchronized(snapshotLock) {
            val snapshot = repository.snapshot()
            val descriptor = snapshot.selected?.descriptor
            val lyricPayload = descriptor?.let { lyricPayloadFor(it.ownerPackage, it.trackGeneration) }
            val currentKey = descriptor?.let { "${it.ownerPackage}|${it.trackGeneration}" }
            if (historyCleared && currentKey != null && currentKey != historyClearedForKey) {
                historyCleared = false
                historyClearedForKey = null
            }
            if (!historyCleared && descriptor != null && boundPackages.contains(descriptor.ownerPackage)) {
                val (title, artist) = displayIdentity(descriptor)
                UniversalLyricHistory.row(
                    title,
                    artist,
                    lyricSourceOf(lyricPayload),
                    lyricStatusOf(lyricPayload)
                )?.let { recentHistory = UniversalLyricHistory.moveToTop(recentHistory, it) }
            }
            val formatted = format(
                snapshot.selected,
                snapshot.sessions.size,
                snapshot.selectionRevision,
                lyricPayload
            )
            latestSnapshotText = formatted
            (context ?: currentSystemContext())?.let { sendSnapshotBroadcast(it, formatted, force = force) }
            snapshot
        }

    /** The resolved identity, falling back to the title/artist the lyric lookup actually used. */
    private fun displayIdentity(descriptor: TrackDescriptor): Pair<String?, String?> {
        if (descriptor.title != null) return descriptor.title to descriptor.artist
        val lookup = lookupIdentityByKey["${descriptor.ownerPackage}|${descriptor.trackGeneration}"]
            ?: return null to descriptor.artist
        return lookup.first to (descriptor.artist ?: lookup.second)
    }

    private fun sendSnapshotBroadcast(context: Context, text: String, cacheCleared: Int? = null, force: Boolean = false) {
        var sent = false
        runCatching {
            val owner = text.lineSequence().firstOrNull { it.startsWith("package=") }?.substringAfter('=')
            val artwork = owner?.let(artworkByPackage::get)
            val artworkRevision = artwork?.revision ?: 0L
            if (!force && cacheCleared == null && text == lastBroadcastSnapshotText &&
                artworkRevision == lastBroadcastArtworkRevision) {
                return@runCatching
            }
            val intent = Intent(UniversalSnapshotStore.ACTION_SNAPSHOT_UPDATE).apply {
                setPackage("io.github.andrealtb.coloroslyrics.provider.universal")
                putExtra(UniversalSnapshotStore.EXTRA_SNAPSHOT, text)
                val count = text.lineSequence().firstOrNull { it.startsWith("cachedSongs=") }
                    ?.substringAfter('=')?.toIntOrNull() ?: 0
                putExtra(UniversalSnapshotStore.EXTRA_CACHED_SONGS, count)
                artwork?.let { putExtra(UniversalSnapshotStore.EXTRA_ARTWORK, it.bitmap) }
                putExtra(UniversalSnapshotStore.EXTRA_ARTWORK_REVISION, artworkRevision)
                if (cacheCleared != null) {
                    putExtra(UniversalSnapshotStore.EXTRA_CACHE_CLEARED, cacheCleared)
                }
                addFlags(0x00000020)
            }
            val allUser = runCatching {
                Class.forName("android.os.UserHandle").getDeclaredField("ALL").get(null) as? UserHandle
            }.getOrNull()
            // Snapshots are usually built inside a hooked binder call from the player
            // (setMetadata/setPlaybackState), so the calling identity is the player's uid and a
            // broadcast to UserHandle.ALL is rejected with SecurityException. Send as system_server.
            val identity = Binder.clearCallingIdentity()
            try {
                if (allUser != null) {
                    context.sendBroadcastAsUser(intent, allUser)
                } else {
                    context.sendBroadcast(intent)
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            lastBroadcastSnapshotText = text
            lastBroadcastArtworkRevision = artworkRevision
            sent = true
        }.onFailure { error ->
            UniversalDiagnostics.snapshotSent(text, force, error)
        }
        if (sent) UniversalDiagnostics.snapshotSent(text, force, null)
    }

    private fun rememberArtwork(ownerPackage: String, metadata: MediaMetadata) {
        val bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: run {
                artworkByPackage.remove(ownerPackage)
                return
            }
        artworkByPackage.compute(ownerPackage) { _, previous ->
            if (previous != null && previous.source.get() === bitmap &&
                previous.sourceGenerationId == bitmap.generationId) {
                return@compute previous
            }
            val longest = maxOf(bitmap.width, bitmap.height)
            val preview = if (longest > 256) {
                val scale = 256f / longest.toFloat()
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bitmap
            // Re-parcelled metadata can carry identical pixels in a new Bitmap object.
            // Compare only the bounded preview here, never in the app's UI callback.
            if (previous != null && runCatching { previous.bitmap.sameAs(preview) }.getOrDefault(false)) {
                return@compute previous.copy(
                    source = java.lang.ref.WeakReference(bitmap),
                    sourceGenerationId = bitmap.generationId
                )
            }
            ArtworkSnapshot(
                java.lang.ref.WeakReference(bitmap),
                bitmap.generationId,
                preview,
                nextArtworkRevision.incrementAndGet()
            )
        }
    }

    private fun loadBoundPackages(): Set<String> {
        val appBindings = readBindingFile(APP_BINDINGS_FILE_PATH)
        if (appBindings != null) {
            persistBoundPackages(appBindings)
            return appBindings
        }
        val systemBindings = readBindingFile(BINDINGS_FILE_PATH)
        if (!systemBindings.isNullOrEmpty()) {
            return systemBindings
        }
        return PlayerBindingPolicy.sanitize(DEFAULT_BOUND_PACKAGES)
    }

    private fun readBindingFile(path: String): Set<String>? {
        val file = java.io.File(path)
        if (!file.isFile) return null
        return runCatching {
            val array = org.json.JSONArray(file.readText())
            val set = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                set.add(array.getString(i))
            }
            PlayerBindingPolicy.sanitize(set)
        }.getOrNull()
    }

    private fun refreshBindingsFromDisk(): Boolean {
        val loaded = loadBoundPackages()
        if (loaded == boundPackages) return false
        boundPackages = loaded
        persistBoundPackages(loaded)
        repository.updateBoundFilter(loaded, SystemClock.elapsedRealtime())
        currentSystemContext()?.let { UniversalBridgeBindingNotifier.notify(it, loaded) }
        UniversalDiagnostics.playerBindingsReloaded(loaded.size, "disk")
        return true
    }

    private fun persistBoundPackages(packages: Set<String>) {
        runCatching {
            val array = org.json.JSONArray(PlayerBindingPolicy.sanitize(packages))
            java.io.File(BINDINGS_FILE_PATH).writeText(array.toString())
        }
    }

    private fun currentSystemContext(): Context? {
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentActivityThread = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)
            activityThreadClass.getDeclaredMethod("getSystemContext").invoke(currentActivityThread) as? Context
        }.getOrNull()
    }

    private fun lyricPayloadFor(ownerPackage: String, generation: Long): JSONObject? =
        (realLyricsByPackage["$ownerPackage|$generation"] ?: realLyricsByPackage[ownerPackage])
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun lyricSourceOf(payload: JSONObject?): String = UniversalLyricPayloadPolicy.sourceWithFormat(payload)

    private fun lyricStatusOf(payload: JSONObject?): String = when {
        payload == null -> "pending"
        payload.optString("lyricStatus") == NoLyricPolicy.STATUS_MISS -> "failed"
        // Legacy caches stored an automatic miss as a negative result; report it honestly.
        payload.optBoolean("noLyric") ->
            if (NoLyricPolicy.isRetryableMiss(payload.toString())) "failed" else "noLyric"
        payload.optString("lyric").isNotBlank() -> "success"
        else -> "failed"
    }

    private fun format(
        selected: ResolvedSession?,
        sessionCount: Int,
        selectionRevision: Long,
        lyricPayload: JSONObject? = selected?.descriptor?.let { lyricPayloadFor(it.ownerPackage, it.trackGeneration) }
    ): String {
        val descriptor = selected?.descriptor
        val isBound = boundPackages.contains(descriptor?.ownerPackage)
        val (displayTitle, displayArtist) = descriptor?.let(::displayIdentity) ?: (null to null)
        return buildString {
            append("source=system_server\n")
            append("writeBack=true network=false\n")
            append("boundPlayer=").append(isBound).append('\n')
            append("boundCount=").append(boundPackages.size).append('\n')
            append("selectionRevision=").append(selectionRevision).append('\n')
            append("sessions=").append(sessionCount).append('\n')
            append("package=").append(descriptor?.ownerPackage ?: "(none)").append('\n')
            append("title=").append(displayTitle ?: "(missing)").append('\n')
            append("artist=").append(displayArtist ?: "(missing)").append('\n')
            // Diagnostic: "lookup" means the title came from the lyric lookup fallback.
            append("titleSource=").append(
                when {
                    descriptor?.title != null -> "resolved"
                    displayTitle != null -> "lookup"
                    else -> "none"
                }
            ).append('\n')
            append("album=").append(descriptor?.album ?: "(missing)").append('\n')
            append("durationMs=").append(descriptor?.durationMs?.toString() ?: "unknown").append('\n')
            append("generation=").append(descriptor?.trackGeneration ?: 0).append('\n')
            append("titlePolluted=").append(descriptor?.titlePolluted ?: false).append('\n')
            append("rawTitle=").append(descriptor?.rawTitle ?: "(missing)").append('\n')
            append("demux=").append(selected?.demuxSource ?: "none").append('\n')
            append("playbackState=").append(descriptor?.playbackState ?: -1).append('\n')
            append("lyricSource=").append(lyricSourceOf(lyricPayload)).append('\n')
            append("lyricStatus=").append(lyricStatusOf(lyricPayload)).append('\n')
            append("lyricClockFallback=").append(
                descriptor != null && wordTimingEnabled && rawLyricEnabled && clockLineFallbackActive(descriptor.ownerPackage)
            ).append('\n')
            append("cachedSongs=").append(UniversalLyricCache.getCacheCount()).append('\n')
            val lyricVersion = UniversalSongOffsets.lyricVersion(lyricPayload)
            val trackKey = displayTitle?.takeIf { it.isNotBlank() }?.let { UniversalSongOffsets.trackKey(it, displayArtist) }
            append(UniversalSnapshotStore.SNAPSHOT_PLAYER_OFFSET).append('=')
                .append(descriptor?.let { UniversalFeatureConfig.lyricOffsetMs(it.ownerPackage) } ?: 0).append('\n')
            append(UniversalSnapshotStore.SNAPSHOT_SONG_OFFSET).append('=').append(
                if (descriptor != null && trackKey != null) songOffsets.active(descriptor.ownerPackage, trackKey, lyricVersion) else 0
            ).append('\n')
            append(UniversalSnapshotStore.SNAPSHOT_LYRIC_VERSION).append('=').append(lyricVersion.orEmpty()).append('\n')
            append(UniversalFeatureConfig.snapshotLines())
            if (historyCleared) {
                append(UniversalLyricHistory.SNAPSHOT_HISTORY_CLEARED).append("=true\n")
            }
            append(UniversalLyricHistory.snapshotLines(recentHistory))
        }
    }

    private fun fieldOrNull(type: Class<*>, name: String): Field? =
        runCatching { type.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()

    /**
     * Re-resolves tracks that previously produced nothing. A miss is only a statement about the
     * source order that was in effect, so changing that order must retry instead of showing a
     * stale "failed" state until the app is restarted.
     */
    /**
     * True when a previous attempt missed with incomplete metadata (missing artist or duration)
     * and the player has now supplied the missing field for the same generation.
     */
    private fun shouldRetryMiss(existingJson: String?, artist: String?, durationMs: Long?): Boolean {
        if (existingJson.isNullOrBlank() || !NoLyricPolicy.isRetryableMiss(existingJson)) return false
        val obj = runCatching { JSONObject(existingJson) }.getOrNull() ?: return false
        val prevArtist = obj.optString("artist")
        val prevDuration = obj.optLong("durationMs", 0L)
        val artistArrived = prevArtist.isBlank() && !artist.isNullOrBlank()
        val durationArrived = prevDuration <= 0L && (durationMs ?: 0L) > 0L
        return artistArrived || durationArrived
    }

    private fun retryMissedTracks() {
        realLyricsByPackage.entries
            .filter { (_, value) ->
                runCatching { JSONObject(value).optString("lyricStatus") == NoLyricPolicy.STATUS_MISS }
                    .getOrDefault(false)
            }
            .forEach { entry -> realLyricsByPackage.remove(entry.key) }
        fetchBackoffUntil.clear()
        val descriptor = repository.snapshot().selected?.descriptor ?: return
        val title = descriptor.title?.takeIf { it.isNotBlank() } ?: return
        triggerBackgroundFetch(
            descriptor.ownerPackage,
            title,
            descriptor.artist.orEmpty(),
            descriptor.album,
            descriptor.durationMs,
            descriptor.trackGeneration
        )
    }

    private fun triggerBackgroundFetch(
        ownerPackage: String,
        title: String,
        artist: String,
        album: String?,
        durationMs: Long?,
        generation: Long
    ) {
        // Bluetooth projection changes TITLE every few seconds. Fetches are
        // keyed by the resolved session generation instead of display text,
        // with a short retry backoff for an empty/failed response.
        val fetchKey = "$ownerPackage|$generation"
        val now = SystemClock.elapsedRealtime()
        val previousBackoff = fetchBackoffUntil[fetchKey] ?: 0L
        if (now < previousBackoff) return
        fetchBackoffUntil[fetchKey] = now + 5_000L
        // The worker is single-threaded: a lookup for a track the player has already left
        // must not hold up the current one.
        fetchGate.register(ownerPackage, title, artist)
        val superseded = { fetchGate.isSuperseded(ownerPackage, title, artist) }

        backgroundExecutor.execute {
            runCatching {
                android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.LAX)
                if (superseded()) {
                    UniversalDiagnostics.fetchSkipped(ownerPackage, generation, "superseded stage=queued")
                    fetchBackoffUntil.remove(fetchKey)
                    return@execute
                }
                val manualKey = bindingKey(title, artist)
                val manual = loadManualBinding(manualKey)
                if (!manual.isNullOrBlank()) {
                    val negative = runCatching { JSONObject(manual).optBoolean("noLyric", false) }.getOrDefault(false)
                    UniversalDiagnostics.cacheLookup("manual", generation, hit = true, noLyric = negative)
                    UniversalDiagnostics.fetchStarted(ownerPackage, generation, "manual-cache")
                    if (negative) {
                        return@execute
                    }
                    val updated = updateGeneration(manual, generation, ownerPackage)
                    applyFetchedLyric(ownerPackage, generation, updated, title, artist)
                    fetchBackoffUntil.remove(fetchKey)
                    UniversalDiagnostics.fetchFinished(ownerPackage, generation, "manual-cache", updated.length)
                    return@execute
                }
                UniversalDiagnostics.cacheLookup("manual", generation, hit = false, noLyric = false)

                val cached = loadCachedLyric(title, artist)
                // A legacy automatic miss is retried instead of being replayed forever.
                if (!cached.isNullOrBlank() && !NoLyricPolicy.isRetryableMiss(cached)) {
                    val negative = runCatching { JSONObject(cached).optBoolean("noLyric", false) }.getOrDefault(false)
                    UniversalDiagnostics.cacheLookup("auto", generation, hit = true, noLyric = negative)
                    UniversalDiagnostics.fetchStarted(ownerPackage, generation, "auto-cache")
                    if (negative) {
                        return@execute
                    }
                    val updated = updateGeneration(cached, generation, ownerPackage)
                    applyFetchedLyric(ownerPackage, generation, updated, title, artist)
                    fetchBackoffUntil.remove(fetchKey)
                    UniversalDiagnostics.fetchFinished(ownerPackage, generation, "auto-cache", updated.length)
                    return@execute
                }
                UniversalDiagnostics.cacheLookup("auto", generation, hit = false, noLyric = false)

                UniversalDiagnostics.fetchStarted(
                    ownerPackage,
                    generation,
                    "network priority=" + sourcePriority.joinToString(",") { it.name } +
                        " titleHash=" + DiagnosticHasher.sha256(title).take(12) +
                        " artistHash=" + DiagnosticHasher.sha256(artist).take(12) +
                        " durationMs=" + (durationMs?.toString() ?: "unknown") +
                        " wordTiming=" + wordTimingEnabled
                )
                val query = io.github.andrealtb.coloroslyrics.provider.universal.api.TrackQuery(
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    generation = generation
                )
                val report = aggregator.fetchFirst(
                    query,
                    sourcePriority,
                    preferWordTiming = wordTimingEnabled,
                    preferTtml = UniversalFeatureConfig.ttmlFirst,
                    isCancelled = superseded
                )
                if (report.cancelled) {
                    UniversalDiagnostics.fetchSkipped(ownerPackage, generation, "superseded stage=network " + report.reason)
                    fetchBackoffUntil.remove(fetchKey)
                    return@execute
                }
                val result = report.result
                val instrumental = result != null && io.github.andrealtb.coloroslyrics.provider.universal.api.SongMatchScorer.isInstrumentalOrCreditsOnly(result.lyric)
                val usable = result != null && result.lyric.isNotBlank() && !instrumental
                val outcome = NoLyricPolicy.decide(
                    hasUsableLyric = usable,
                    instrumental = instrumental,
                    transientFailure = report.transientFailure && !usable
                )
                if (outcome == NoLyricPolicy.Outcome.PUBLISH_LYRICS && result != null) {
                    val plainLyric = UniversalLyricPayloadPolicy.stripWordTiming(result.lyric)
                    val alignedTranslation = run {
                        val primary = io.github.andrealtb.coloroslyrics.provider.universal.api.StructuredLyrics.parseLrc(plainLyric)
                        val trans = io.github.andrealtb.coloroslyrics.provider.universal.api.StructuredLyrics.parseLrc(result.translationLyric)
                        io.github.andrealtb.coloroslyrics.provider.universal.api.StructuredLyrics.toTranslationLrc(
                            io.github.andrealtb.coloroslyrics.provider.universal.api.StructuredLyrics.merge(primary, trans)
                        ).takeIf { it.isNotBlank() }
                    }
                    // Cache the complete payload; publishing applies the processing switches, so
                    // turning a switch back on does not need a cache clear.
                    val json = JSONObject().apply {
                        put("songName", result.title)
                        put("artist", result.artist)
                        put("album", album.orEmpty())
                        put("durationMs", durationMs ?: 0L)
                        put("songId", "universal-$generation")
                        put("lyricType", 0)
                        put("id", "")
                        put("noLyric", false)
                        put("lyric", plainLyric)
                        if (!result.rawLyric.isNullOrBlank()) {
                            put("rawLyric", result.rawLyric)
                        }
                        UniversalLyricPayloadPolicy.putTtmlAndFormat(this, result)
                        if (!alignedTranslation.isNullOrBlank()) {
                            put("transLyric", alignedTranslation)
                            put("translationLyric", alignedTranslation)
                            put("translationLanguageTag", java.util.Locale.getDefault().toLanguageTag())
                        }
                        put("provider", "io.github.andrealtb.coloroslyrics.provider.universal")
                        put("source", result.source)
                        put("sessionGeneration", generation)
                        put("remark", "[CLLUniversal]")
                    }.toString()

                    saveCachedLyric(title, artist, json)
                    val published = applyFetchedLyric(ownerPackage, generation, json, title, artist)
                    fetchBackoffUntil.remove(fetchKey)
                    UniversalDiagnostics.fetchFinished(ownerPackage, generation, result.source, json.length)
                    UniversalDiagnostics.lyricInfoComposed(
                        ownerPackage = ownerPackage,
                        generation = generation,
                        source = result.source,
                        lyricChars = result.lyric.length,
                        rawLyricAttached = published.rawAttached,
                        translationAttached = translationEnabled && !alignedTranslation.isNullOrBlank(),
                        wordTimingEnabled = wordTimingEnabled
                    )
                } else {
                    val rejectReason = when {
                        report.transientFailure -> "transient:" + report.reason
                        instrumental -> "instrumentalOrCreditsOnly source=" + result.source
                        else -> "miss:" + report.reason
                    }
                    UniversalDiagnostics.fetchEmpty(ownerPackage, generation, rejectReason)
                    when (outcome) {
                        NoLyricPolicy.Outcome.AUTO_NEGATIVE -> {
                            val reason = NoLyricPolicy.autoReason(instrumental)
                            val noLyricJson = NoLyricPolicy.payloadJson(title, artist, reason)
                            // Only a complete identity may be cached as a negative result.
                            if (artist.isNotBlank()) saveCachedLyric(title, artist, noLyricJson)
                            applyFetchedLyric(ownerPackage, generation, noLyricJson, title, artist)
                        }
                        NoLyricPolicy.Outcome.AUTO_MISS -> {
                            // A miss describes this attempt, not the track: keep it in memory so a
                            // later callback with fuller metadata or a source-order change can retry.
                            val missJson = NoLyricPolicy.missPayloadJson(title, artist, durationMs)
                            applyFetchedLyric(ownerPackage, generation, missJson, title, artist, replay = false)
                        }
                        else -> fetchBackoffUntil.remove(fetchKey)
                    }
                }
            }.onFailure { error ->
                UniversalDiagnostics.fetchEmpty(
                    ownerPackage,
                    generation,
                    "exception=${error.javaClass.simpleName}"
                )
                fetchBackoffUntil.remove(fetchKey)
            }
        }
    }

    private fun playbackExtrasMediaId(state: PlaybackState?): String? {
        val extras = state?.extras ?: return null
        val keys = arrayOf(
            "androidx.media.PlaybackStateCompat.Extras.KEY_MEDIA_ID",
            "android.media.playback.extra.MEDIA_ID",
            "media_id"
        )
        return keys.firstNotNullOfOrNull { key ->
            extras.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun updateGeneration(jsonStr: String, generation: Long, ownerPackage: String): String {
        return runCatching {
            val json = JSONObject(jsonStr)
            json.put("sessionGeneration", generation)
            json.put("songId", "universal-$generation")
            applyWordTimingPolicy(json, ownerPackage)
            json.toString()
        }.getOrDefault(jsonStr)
    }

    private fun applyFetchedLyric(
        ownerPackage: String,
        generation: Long,
        json: String,
        title: String,
        artist: String,
        replay: Boolean = true
    ): UniversalLyricPayloadPolicy.Result {
        val payload = JSONObject(json)
        val published = applyWordTimingPolicy(payload, ownerPackage)
        realLyricsByPackage["$ownerPackage|$generation"] = payload.toString()
        // A miss only updates the status; it must not overwrite the host's current lyric payload.
        if (replay) replayMetadataForGeneration(ownerPackage, generation)
        // The track may already have been skipped, so its row takes the result where it stands.
        UniversalLyricHistory.row(title, artist, lyricSourceOf(payload), lyricStatusOf(payload))?.let { row ->
            synchronized(snapshotLock) {
                historyCleared = false
                historyClearedForKey = null
                recentHistory = UniversalLyricHistory.replaceInPlace(recentHistory, row)
            }
        }
        publishSnapshot(null)
        // The first callback can race SystemUI's notification/card creation.
        // Replay after the normal load window as a fail-open compatibility
        // measure for ColorOS builds that ignore pushMetadataUpdate early.
        if (replay) {
            listOf(250L, 750L, 1500L).forEach { delayMs ->
                metadataReplayExecutor.schedule(
                    { replayMetadataForGeneration(ownerPackage, generation) },
                    delayMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS
                )
            }
        }
        return published
    }

    private fun replayMetadataForGeneration(ownerPackage: String, generation: Long) {
        val record = activeRecords[ownerPackage] ?: return
        val session = repository.snapshot().sessions.firstOrNull {
            it.descriptor.ownerPackage == ownerPackage && it.descriptor.trackGeneration == generation
        } ?: return
        if (realLyricsByPackage["$ownerPackage|$generation"].isNullOrBlank()) return
        overlayMetadata(
            record,
            session,
            cachedMetadataField,
            cachedLockField,
            cachedPushMetadataUpdateMethod,
            force = true
        )
    }

    private fun loadCachedLyric(key: String): String? {
        val file = java.io.File("/data/system/universal_lyric_cache.json")
        if (!file.isFile) return null
        return runCatching {
            JSONObject(file.readText()).optString(key).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun loadSourceConfig(): String = runCatching {
        java.io.File("/data/system/universal_source_config.json").takeIf { it.isFile }?.readText()
    }.getOrNull() ?: LyricsSourceConfigStore.encode(listOf("QQ", "NETEASE", "APPLE_MUSIC"))

    private fun persistSourceConfig(priority: List<io.github.andrealtb.coloroslyrics.provider.universal.api.LyricsSourceAggregator.SourceId>) {
        runCatching { java.io.File("/data/system/universal_source_config.json").writeText(LyricsSourceConfigStore.encode(priority.map { it.name })) }
    }

    private fun loadWordTimingEnabled(): Boolean = runCatching {
        java.io.File("/data/system/universal_word_timing.enabled").readText().trim() == "1"
    }.getOrDefault(false)

    private fun persistWordTimingEnabled(enabled: Boolean) {
        runCatching { java.io.File("/data/system/universal_word_timing.enabled").writeText(if (enabled) "1" else "0") }
    }

    private fun loadRawLyricEnabled(): Boolean = runCatching {
        java.io.File("/data/system/universal_raw_lyric.enabled").readText().trim() != "0"
    }.getOrDefault(true)

    private fun persistRawLyricEnabled(enabled: Boolean) {
        runCatching { java.io.File("/data/system/universal_raw_lyric.enabled").writeText(if (enabled) "1" else "0") }
    }

    private fun loadDebugEnabled(): Boolean = runCatching {
        java.io.File("/data/system/universal_debug.enabled").readText().trim() == "1"
    }.getOrDefault(false)

    private fun persistDebugEnabled(enabled: Boolean) {
        runCatching { java.io.File("/data/system/universal_debug.enabled").writeText(if (enabled) "1" else "0") }
    }

    private fun loadTranslationEnabled(): Boolean = runCatching {
        java.io.File("/data/system/universal_translation.enabled").readText().trim() != "0"
    }.getOrDefault(true)

    private fun persistTranslationEnabled(enabled: Boolean) {
        runCatching { java.io.File("/data/system/universal_translation.enabled").writeText(if (enabled) "1" else "0") }
    }

    private fun loadClockLineFallbackEnabled(): Boolean = runCatching {
        java.io.File("/data/system/universal_clock_line_fallback.enabled").readText().trim() != "0"
    }.getOrDefault(true)

    private fun persistClockLineFallbackEnabled(enabled: Boolean) {
        runCatching { java.io.File("/data/system/universal_clock_line_fallback.enabled").writeText(if (enabled) "1" else "0") }
    }

    private fun bindingKey(title: String, artist: String): String =
        "${title.trim()}|${artist.trim()}".lowercase()

    private fun applyWordTimingPolicy(json: JSONObject, ownerPackage: String): UniversalLyricPayloadPolicy.Result {
        // A coarse player clock turns word fill into twitching; publish line timing for it instead.
        val clockFallback = wordTimingEnabled && clockLineFallbackActive(ownerPackage)
        val result = UniversalLyricPayloadPolicy.apply(
            json,
            wordTiming = wordTimingEnabled && !clockFallback,
            rawLyric = rawLyricEnabled,
            translation = translationEnabled
        )
        UniversalDiagnostics.rawLyricPolicy(
            generation = json.optLong("sessionGeneration"),
            enabled = wordTimingEnabled,
            hadRaw = result.hadRaw,
            hadWordTiming = result.hadWordTiming,
            attached = result.rawAttached,
            wordTimed = result.wordTimed,
            clockFallback = clockFallback
        )
        return result
    }

    private fun publishedPayload(value: String, ownerPackage: String): String = runCatching {
        JSONObject(value).also { applyWordTimingPolicy(it, ownerPackage) }.toString()
    }.getOrDefault(value)

    private fun recoverIdentityFromCache(
        rawTitle: String?,
        artist: String?,
        album: String?,
        durationMs: Long?
    ): Pair<String, String>? {
        val needle = normalizeLyricText(rawTitle)
        if (needle.length < 8) return null
        val file = java.io.File("/data/system/universal_lyric_cache.json")
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val matches = mutableListOf<Pair<String, String>>()
            root.keys().forEach { key ->
                if (UniversalLyricCache.identityFromKey(key) == null) return@forEach
                val payload = runCatching { JSONObject(root.optString(key)) }.getOrNull() ?: return@forEach
                if (payload.optBoolean("noLyric", false)) return@forEach
                val candidateArtist = payload.optString("artist")
                val candidateAlbum = payload.optString("album")
                if (!sameIdentityText(artist, candidateArtist)) return@forEach
                if (!album.isNullOrBlank() && candidateAlbum.isNotBlank() && !sameIdentityText(album, candidateAlbum)) return@forEach
                val candidateDuration = payload.optLong("durationMs").takeIf { it > 0L }
                if (durationMs != null && candidateDuration != null && kotlin.math.abs(durationMs - candidateDuration) > 2_500L) return@forEach
                val lyricText = normalizeLyricText(payload.optString("lyric"))
                if (lyricText.contains(needle)) {
                    val songName = payload.optString("songName")
                    if (songName.isNotBlank()) matches += songName to candidateArtist
                }
            }
            matches.distinct().singleOrNull()
        }.getOrNull()
    }

    private fun normalizeLyricText(value: String?): String = value.orEmpty().lowercase()
        .replace(Regex("[\\[<]\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?[\\]>]"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), "")

    private fun sameIdentityText(left: String?, right: String?): Boolean =
        left?.trim()?.equals(right?.trim(), ignoreCase = true) == true

    /** Callers publish the snapshot once the payload is applied, which also carries the new count. */
    private fun saveCachedLyric(title: String, artist: String, jsonStr: String) {
        UniversalLyricCache.put(title, artist, jsonStr)
    }

    private fun loadCachedLyric(title: String, artist: String): String? =
        UniversalLyricCache.get(title, artist)

    private fun upsertCachedSongs(text: String): String {
        val count = UniversalLyricCache.getCacheCount()
        val lines = text.lines().filterNot { it.startsWith("cachedSongs=") }
        return (lines + ("cachedSongs=" + count)).joinToString("\n").trimEnd() + "\n"
    }

    private fun loadManualBinding(key: String): String? = UniversalManualBindings.get(key)

    private fun saveManualBinding(key: String, jsonStr: String) {
        UniversalManualBindings.put(key, jsonStr)
    }

    /**
     * Undoes a manual choice for one track (#30): drops its manual binding (a chosen lyric or a
     * confirmed "no lyric"), its cached lyric, which a manual choice also writes, and its per-song
     * fine-tunes (#31). When the track is playing, its published lyric is withdrawn and fetched
     * again automatically.
     */
    private fun restoreAutomaticLyric(ownerPackage: String, trackKey: String, generation: Long) {
        val title = trackKey.substringBefore('|')
        val artist = trackKey.substringAfter('|', "")
        val hadBinding = UniversalManualBindings.remove(trackKey)
        val hadCache = UniversalLyricCache.remove(title, artist)
        val songTunes = songOffsets.removeTrack(trackKey)
        val session = ownerPackage.takeIf { it.isNotBlank() }?.let { pkg ->
            repository.snapshot().sessions.find { it.descriptor.ownerPackage == pkg }
        }
        val descriptor = session?.descriptor
        val cacheKey = descriptor?.let { "$ownerPackage|${it.trackGeneration}" }
        val identity = descriptor?.let(::displayIdentity)?.let { (t, a) ->
            t?.takeIf { it.isNotBlank() }?.let { it to a.orEmpty() }
        }
        val playing = descriptor != null && cacheKey != null && identity != null &&
            SearchTargetPolicy.matchesTrack(trackKey, identity.first, identity.second)
        if (playing) {
            realLyricsByPackage.remove(cacheKey)
            fetchBackoffUntil.remove(cacheKey)
            activeRecords[ownerPackage]?.let(::withdrawPublishedLyric)
            triggerBackgroundFetch(
                ownerPackage,
                identity!!.first,
                identity.second,
                descriptor!!.album,
                descriptor.durationMs,
                descriptor.trackGeneration
            )
        } else if (title.isNotBlank()) {
            synchronized(snapshotLock) {
                recentHistory = UniversalLyricHistory.removeTitle(recentHistory, title)
            }
        }
        UniversalDiagnostics.autoLyricRestored(ownerPackage, hadBinding, hadCache, songTunes, playing)
    }

    /** Removes this module's lyricInfo from the player's current metadata; a player's own is kept. */
    private fun withdrawPublishedLyric(record: Any) {
        if (isOverriding.get() == true) return
        val metadataField = cachedMetadataField ?: return
        val original = runCatching { metadataField.get(record) as? MediaMetadata }.getOrNull() ?: return
        val existing = original.getString("lyricInfo") ?: return
        if (UniversalMetadataOverlayPolicy.shouldPreserveExisting(existing, force = false)) return
        try {
            isOverriding.set(true)
            runCatching {
                val updated = MediaMetadata.Builder(original).putString("lyricInfo", null).build()
                val lock = cachedLockField?.get(record) ?: record
                synchronized(lock) { metadataField.set(record, updated) }
                cachedPushMetadataUpdateMethod?.invoke(record)
            }
        } finally {
            isOverriding.set(false)
        }
    }

    private fun clearCache(): Int {
        return UniversalLyricCache.clear().songs
    }
}
