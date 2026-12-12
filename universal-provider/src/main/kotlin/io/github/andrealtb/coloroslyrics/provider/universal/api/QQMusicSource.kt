package io.github.andrealtb.coloroslyrics.provider.universal.api

import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import io.github.andrealtb.coloroslyrics.provider.parser.qrc.decrypt.QrcDecrypter
import io.github.andrealtb.coloroslyrics.provider.universal.UniversalDiagnostics
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class QQMusicSource(private val client: OkHttpClient) : LyricsSource {
    override val name: String = "qq"

    private companion object {
        const val MATCH_THRESHOLD = 0.45
        const val CONFIDENT_MATCH_THRESHOLD = 0.75
        const val PROBE_SCORE_SLACK = 0.15
        /** The top candidates are probed in order, so one instrumental upload cannot deny the track. */
        const val PROBE_LIMIT = 3
        const val MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val MUSICU_DESKTOP_URL = "https://shu6.y.qq.com/cgi-bin/musicu.fcg"
        const val WEB_SEARCH_URL = "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp"
        /** A healthy search endpoint answers within about a second; a slower one gets company. */
        const val SEARCH_HEDGE_DELAY_MS = 1_200L
        /** One keyword never waits longer than this; the next keyword or source is tried instead. */
        const val SEARCH_KEYWORD_DEADLINE_MS = 6_000L
        /** Bounds the search calls left running after their keyword moved on. */
        const val SEARCH_CALL_TIMEOUT_MS = 8_000L
        val searchExecutor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "UniversalQqSearch").apply { isDaemon = true }
        }
    }

    private val searchClient: OkHttpClient =
        client.newBuilder().callTimeout(SEARCH_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    private val hedgedSearch = HedgedSearch(searchExecutor, SEARCH_HEDGE_DELAY_MS, SEARCH_KEYWORD_DEADLINE_MS)

    override fun fetchLyrics(query: TrackQuery): LyricResult? {
        val ranked = search(query)
        if (ranked.isEmpty()) return null
        var instrumental: LyricResult? = null
        for (song in ranked) {
            val songMid = QqSearchResponseParser.mid(song)
            if (songMid.isBlank()) continue
            val songId = QqSearchResponseParser.songId(song)
            val match = query.copy(
                album = query.album ?: QqSearchResponseParser.album(song).takeIf { it.isNotBlank() },
                durationMs = query.durationMs ?: QqSearchResponseParser.durationMs(song).takeIf { it > 0L }
            )
            val result = fetch(songMid, songId, match) ?: continue
            if (result.lyric.isBlank()) continue
            if (SongMatchScorer.isInstrumentalOrCreditsOnly(result.lyric)) {
                if (instrumental == null) instrumental = result
                continue
            }
            return result
        }
        // A genuinely instrumental track still reports its nature to the caller.
        return instrumental
    }

    /** Scored candidates, best first, bounded by [PROBE_LIMIT]. */
    private fun search(query: TrackQuery): List<JSONObject> {
        val core = SongMatchScorer.coreTitle(query.title)
        val attempts = buildList {
            add("title+artist" to "${query.title} ${query.artist}".trim())
            if (core.isNotBlank() && !core.equals(query.title.trim(), ignoreCase = true)) {
                add("core+artist" to "$core ${query.artist}".trim())
            }
            add("title" to query.title.trim())
        }
        var bestScore = -1.0
        var bestCount = 0
        var bestMode = "title+artist"
        var ranked: List<Pair<JSONObject, Double>> = emptyList()

        for ((mode, keyword) in attempts) {
            if (keyword.isBlank()) continue
            val songs = searchSongs(query.generation, keyword, mode) ?: continue
            val scored = mutableListOf<Pair<JSONObject, Double>>()
            for (i in 0 until songs.length()) {
                val item = songs.optJSONObject(i) ?: continue
                val score = SongMatchScorer.calculate(
                    query.title,
                    query.artist,
                    query.durationMs,
                    QqSearchResponseParser.title(item),
                    QqSearchResponseParser.artist(item),
                    QqSearchResponseParser.durationMs(item).takeIf { it > 0L },
                    rankIndex = i
                )
                scored += item to score
            }
            val localBest = scored.maxOfOrNull { it.second } ?: -1.0
            if (localBest > bestScore) {
                bestScore = localBest
                bestCount = songs.length()
                bestMode = mode
                ranked = scored.sortedByDescending { it.second }
            }
            if (bestScore >= CONFIDENT_MATCH_THRESHOLD) break
        }

        UniversalDiagnostics.sourceMatch(
            source = name,
            generation = query.generation,
            candidateCount = bestCount,
            bestScore = bestScore,
            threshold = MATCH_THRESHOLD,
            accepted = bestScore >= MATCH_THRESHOLD,
            keywordMode = bestMode,
            durationPresent = query.durationMs != null && query.durationMs > 0L
        )
        if (bestScore < MATCH_THRESHOLD) return emptyList()
        val probeFloor = maxOf(MATCH_THRESHOLD, bestScore - PROBE_SCORE_SLACK)
        return ranked.filter { it.second >= probeFloor }.take(PROBE_LIMIT).map { it.first }
    }

    /**
     * QQ Music answers from several endpoints and which of them work depends on the network and
     * the hour. In 2026-12 every musicu endpoint (`u.y`, `shu6`) intermittently answered code
     * 2001 with no songs (risk control), the Lite method almost always did, and on mobile data
     * the web search and `shu6` hung or failed for 5-12 s while on Wi-Fi the web search was the
     * steadiest. Walking them one by one cost up to about 20 s per keyword, so they are asked as
     * a hedged race: distinct hosts first, the first answer with songs wins, and a keyword never
     * waits longer than [SEARCH_KEYWORD_DEADLINE_MS].
     */
    private fun searchSongs(generation: Long, keyword: String, mode: String): JSONArray? {
        val attempts = listOf(
            HedgedSearch.Attempt("desktop") { searchSongsDesktop(generation, keyword, mode, MUSICU_URL) },
            HedgedSearch.Attempt("web") { searchSongsWeb(generation, keyword, mode) },
            HedgedSearch.Attempt("desktop-shu6") { searchSongsDesktop(generation, keyword, mode, MUSICU_DESKTOP_URL) },
            HedgedSearch.Attempt("lite-post") { searchSongsLitePost(generation, keyword, mode) },
            HedgedSearch.Attempt("lite-get") { searchSongsLiteGet(generation, keyword, mode) }
        )
        val result = hedgedSearch.run(attempts) { it.length() > 0 }
        result.outcomes.forEach { outcome ->
            val error = outcome.error ?: return@forEach
            UniversalDiagnostics.networkCall(
                source = name,
                op = "search-" + mode + "-" + outcome.label,
                generation = generation,
                httpCode = 0,
                durationMs = outcome.elapsedMs,
                bodyChars = 0,
                parseOk = false,
                extra = "error=" + error.javaClass.simpleName
            )
        }
        val winner = result.winner
        if (winner?.value != null) {
            if (winner.label != "desktop") {
                UniversalDiagnostics.networkCall(
                    source = name,
                    op = "search-" + mode + "-fallback",
                    generation = generation,
                    httpCode = 200,
                    durationMs = winner.elapsedMs,
                    bodyChars = 0,
                    parseOk = true,
                    extra = "strategy=" + winner.label + " songs=" + winner.value.length()
                )
            }
            return winner.value
        }
        val reason = if (result.timedOut) {
            "searchDeadline keywordMode=" + mode + " pending=" + result.unanswered.joinToString(",")
        } else {
            "searchExhausted keywordMode=" + mode
        }
        UniversalDiagnostics.sourceEmpty(name, generation, 0L, reason)
        return null
    }

    private fun searchSongsDesktop(generation: Long, keyword: String, mode: String, url: String): JSONArray? {
        val payload = JSONObject().apply {
            put("comm", desktopComm())
            put("req", JSONObject().apply {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicDesktop")
                put("param", JSONObject().apply {
                    put("search_id", System.currentTimeMillis().toString())
                    put("query", keyword)
                    put("search_type", 0)
                    put("num_per_page", 10)
                    put("page_num", 1)
                    put("grp", 1)
                })
            })
        }
        val op = if (url == MUSICU_URL) "search-desktop-" else "search-shu6-"
        val json = postJson(generation, op + mode, payload, url, searchClient) ?: return null
        return QqSearchResponseParser.songArray(json)
    }

    /** The web search stays silent without a Referer. */
    private fun searchSongsWeb(generation: Long, keyword: String, mode: String): JSONArray? {
        val url = WEB_SEARCH_URL.toHttpUrl().newBuilder()
            .addQueryParameter("format", "json")
            .addQueryParameter("aggr", "1")
            .addQueryParameter("w", keyword)
            .addQueryParameter("n", "10")
            .addQueryParameter("p", "1")
            .build()
        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader("User-Agent", "Mozilla/5.0")
            .addHeader("Referer", "https://y.qq.com/")
            .build()
        val started = System.currentTimeMillis()
        searchClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("qq web http=" + response.code)
            val songs = if (body.isBlank()) JSONArray() else QqSearchResponseParser.webSongArray(JSONObject(body))
            UniversalDiagnostics.networkCall(
                source = name,
                op = "search-web-" + mode,
                generation = generation,
                httpCode = response.code,
                durationMs = System.currentTimeMillis() - started,
                bodyChars = body.length,
                parseOk = songs.length() > 0,
                extra = "songs=" + songs.length()
            )
            return songs
        }
    }

    private fun searchSongsLitePost(generation: Long, keyword: String, mode: String): JSONArray? {
        val payload = JSONObject().apply {
            put("comm", qqComm())
            put("req_0", JSONObject().apply {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicLite")
                put("param", JSONObject().apply {
                    put("search_id", System.currentTimeMillis().toString())
                    put("remoteplace", "search.android.keyboard")
                    put("query", keyword)
                    put("search_type", 0)
                    put("num_per_page", 10)
                    put("page_num", 1)
                    put("highlight", 0)
                    put("nqc_flag", 0)
                    put("page_id", 1)
                    put("grp", 1)
                })
            })
        }
        val json = postJson(generation, "search-lite-" + mode, payload, httpClient = searchClient) ?: return null
        return QqSearchResponseParser.songArray(json)
    }

    private fun searchSongsLiteGet(generation: Long, keyword: String, mode: String): JSONArray? {
        val payload = JSONObject().apply {
            put("comm", JSONObject().apply {
                put("ct", "19")
                put("cv", "1859")
                put("uin", "0")
            })
            put("req", JSONObject().apply {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicLite")
                put("param", JSONObject().apply {
                    put("search_type", 0)
                    put("query", keyword)
                    put("page_num", 1)
                    put("num_per_page", 10)
                })
            })
        }
        val encodedData = java.net.URLEncoder.encode(payload.toString(), "UTF-8")
        val request = Request.Builder()
            .url("https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&data=" + encodedData)
            .get()
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .addHeader("Referer", "https://y.qq.com/")
            .build()
        val started = System.currentTimeMillis()
        searchClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("qq lite http=" + response.code)
            val json = if (body.isBlank()) JSONObject() else JSONObject(body)
            val songs = QqSearchResponseParser.songArray(json)
            UniversalDiagnostics.networkCall(
                source = name,
                op = "search-lite-get-" + mode,
                generation = generation,
                httpCode = response.code,
                durationMs = System.currentTimeMillis() - started,
                bodyChars = body.length,
                parseOk = songs.length() > 0,
                extra = "songs=" + songs.length()
            )
            return songs
        }
    }

    private fun fetch(songMid: String, songId: Long, query: TrackQuery): LyricResult? {
        // The mobile client comm is refused on some networks; the desktop comm still answers.
        val json = requestLyric(songMid, songId, query, qqComm())
            ?: requestLyric(songMid, songId, query, desktopComm())
            ?: return null
        val data = json.optJSONObject("req_0")?.optJSONObject("data")
            ?: json.optJSONObject("req")?.optJSONObject("data")
        if (data == null) {
            UniversalDiagnostics.sourceEmpty(name, query.generation, 0L, "lyricDataMissing")
            return null
        }

        val qrcText = decodeQqLyricPayload(data.optString("lyric").ifBlank { data.optString("qrc") })
        val transText = decodeQqLyricPayload(data.optString("trans"))
        val qrc = StructuredLyrics.parseQrc(qrcText)
        val original = qrc.ifEmpty { StructuredLyrics.parseLrc(qrcText) }
        if (original.isEmpty()) {
            UniversalDiagnostics.sourceEmpty(name, query.generation, 0L, "structuredEmpty qrcChars=" + qrcText.length)
            return null
        }

        val isChineseSystem = Locale.getDefault().language == "zh"
        val transLines = StructuredLyrics.parseLrc(transText).ifEmpty { StructuredLyrics.parseQrc(transText) }
        val merged = if (isChineseSystem) StructuredLyrics.merge(original, transLines) else emptyList()
        val lineLyric = StructuredLyrics.toPlainLrc(original)
        val raw = StructuredLyrics.toEnhancedLrc(original)
        val translation = StructuredLyrics.toTranslationLrc(merged).takeIf { it.isNotBlank() }
        UniversalDiagnostics.lyricPayload(
            source = name,
            generation = query.generation,
            lyricChars = lineLyric.length,
            rawChars = raw.length,
            hasWordTiming = StructuredLyrics.hasWordTiming(original),
            hasTranslation = !translation.isNullOrBlank(),
            converted = StructuredLyrics.hasWordTiming(original)
        )

        return LyricResult(
            title = query.title,
            artist = query.artist,
            lyric = lineLyric,
            rawLyric = raw,
            translationLyric = translation,
            source = "universal/qq",
            sourceTrackId = songMid,
            format = if (qrc.isNotEmpty()) LyricFormats.QRC else LyricFormats.LRC
        )
    }

    private fun requestLyric(
        songMid: String,
        songId: Long,
        query: TrackQuery,
        comm: JSONObject
    ): JSONObject? {
        val payload = JSONObject().apply {
            put("comm", comm)
            put("req_0", JSONObject().apply {
                put("module", "music.musichallSong.PlayLyricInfo")
                put("method", "GetPlayLyricInfo")
                put("param", JSONObject().apply {
                    put("songMID", songMid)
                    put("songID", songId)
                    put("songName", Base64.encodeToString(query.title.toByteArray(), Base64.NO_WRAP))
                    put("singerName", Base64.encodeToString(query.artist.toByteArray(), Base64.NO_WRAP))
                    query.album?.takeIf { it.isNotBlank() }?.let {
                        put("albumName", Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP))
                    }
                    query.durationMs?.takeIf { it > 0L }?.let { put("interval", (it + 500L) / 1000L) }
                    put("crypt", 1)
                    put("qrc", 1)
                    put("roma", 0)
                    put("trans", 1)
                    put("cv", 2111)
                    put("ct", 19)
                    put("lrc_t", 0)
                    put("qrc_t", 0)
                    put("roma_t", 0)
                    put("trans_t", 0)
                    put("type", 0)
                })
            })
        }
        return runCatching { postJson(query.generation, "lyric", payload) }.getOrNull()
    }

    private fun postJson(
        generation: Long,
        op: String,
        payload: JSONObject,
        url: String = MUSICU_URL,
        httpClient: OkHttpClient = client
    ): JSONObject? {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(mediaType))
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/115.0")
            .addHeader("Referer", "https://y.qq.com/n/ryqq/search")
            .addHeader("Origin", "https://y.qq.com")
            .addHeader("Accept", "application/json, text/plain, */*")
            .build()
        val started = System.currentTimeMillis()
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            val json = if (response.isSuccessful && body.isNotBlank()) runCatching { JSONObject(body) }.getOrNull() else null
            // code 2001 is QQ's risk-control answer: HTTP 200 with no songs.
            val qqCode = json?.let(QqSearchResponseParser::requestCode)
            UniversalDiagnostics.networkCall(
                source = name,
                op = op,
                generation = generation,
                httpCode = response.code,
                durationMs = System.currentTimeMillis() - started,
                bodyChars = body.length,
                parseOk = json != null,
                extra = if (qqCode != null) "qqCode=$qqCode" else ""
            )
            if (!response.isSuccessful) {
                throw IOException("qq " + op + " http=" + response.code)
            }
            if (body.isBlank()) return null
            return json ?: JSONObject(body)
        }
    }

    private fun decodeBase64OrSelf(value: String): String {
        if (value.isBlank()) return ""
        return runCatching {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrDefault(value)
    }

    private fun qqComm(): JSONObject = JSONObject().apply {
        put("ct", "11")
        put("cv", "1003006")
        put("v", "1003006")
        put("os_ver", "15")
        put("phonetype", "24122RKC7C")
        put("tmeAppID", "qqmusiclight")
        put("nettype", "NETWORK_WIFI")
    }

    private fun desktopComm(): JSONObject = JSONObject().apply {
        put("ct", "19")
        put("cv", "1873")
        put("uin", "0")
    }

    private fun isHexPayload(value: String): Boolean {
        if (value.length < 32 || value.length % 2 != 0) return false
        return value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }
    }

    private fun decodeQqLyricPayload(raw: String): String {
        if (raw.isBlank()) return ""
        if (isHexPayload(raw)) {
            return QrcDecrypter.decrypt(raw)?.takeIf { it.isNotBlank() } ?: raw
        }
        val decoded = decodeBase64OrSelf(raw)
        if (isHexPayload(decoded)) {
            return QrcDecrypter.decrypt(decoded)?.takeIf { it.isNotBlank() } ?: decoded
        }
        return decoded
    }

    override fun searchCandidates(query: String): List<SearchCandidate> {
        return runCatching {
            val items = searchSongs(0L, query.trim(), "manual") ?: return emptyList()
            val list = mutableListOf<SearchCandidate>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val mid = QqSearchResponseParser.mid(item)
                if (mid.isBlank()) continue
                list.add(
                    SearchCandidate(
                        id = mid + "|" + QqSearchResponseParser.songId(item),
                        title = QqSearchResponseParser.title(item),
                        artist = QqSearchResponseParser.artist(item),
                        album = QqSearchResponseParser.album(item),
                        source = "QQ音乐",
                        coverUrl = QqSearchResponseParser.coverUrl(item),
                        durationMs = QqSearchResponseParser.durationMs(item)
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    override fun fetchLyricByCandidate(candidate: SearchCandidate): LyricResult? {
        val mid = candidate.id.substringBefore('|')
        val songId = candidate.id.substringAfter('|', "").toLongOrNull() ?: 0L
        return fetch(
            mid,
            songId,
            TrackQuery(candidate.title, candidate.artist, candidate.album, candidate.durationMs.takeIf { it > 0L })
        )
    }
}
