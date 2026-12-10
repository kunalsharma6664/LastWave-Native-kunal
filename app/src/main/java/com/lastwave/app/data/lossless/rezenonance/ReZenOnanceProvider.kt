package com.lastwave.app.data.lossless.rezenonance

import android.os.SystemClock
import android.util.Log
import com.lastwave.app.data.lossless.AddonTrackMatched
import com.lastwave.app.data.lossless.LosslessAudioStream
import com.lastwave.app.data.lossless.LosslessMusicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Native Kotlin port of the ReZenOnance lossless multi-source gateway
 * (`arcod`, `monochrome`, `qobuzdl`, `lastbabe`, `eljohnzc`, `deezer`).
 * Runs directly in-process over OkHttp without a Node.js backend.
 */
@Singleton
class ReZenOnanceProvider @Inject constructor(
    okHttpClient: OkHttpClient,
) {
    private val httpClient = okHttpClient.newBuilder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .build()

    private val probeClient = okHttpClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val lastBabeMutex = Mutex()
    @Volatile private var lastBabeBaseUrl: String? = null
    @Volatile private var lastBabeExpiresAtMs: Long = 0L

    private val trackCache = object : LinkedHashMap<String, CandidateTrack>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CandidateTrack>?) = size > 200
    }

    private data class CandidateTrack(
        val upstreamId: String,
        val title: String,
        val artist: String,
        val albumArtist: String = "",
        val durationSec: Int = 0,
        val isHiRes: Boolean = false,
        val isAtmos: Boolean = false,
    )

    private data class HttpResp(val code: Int, val text: String, val json: JSONObject?, val array: JSONArray?)

    private enum class SourceId(val id: String, val baseUrl: String) {
        ARCOD("arcod", "https://arcod.xyz"),
        MONOCHROME("monochrome", "https://tracks.monochrome.st"),
        QOBUZ_DL("qobuzdl", "https://qobuz-dll.foreyou.workers.dev"),
        LAST_BABE("lastbabe", "https://lastbabe.velixir.run"),
        ELJOHNZC("eljohnzc", "https://eljohnzc-addon.de.deplexo.com/59efe06a96"),
        DEEZER_ADDON("deezer", "https://dzr.tabs-vs-spaces.wtf"),
    }

    suspend fun warmSearch(
        title: String,
        artist: String,
        expectedDurationSeconds: Int? = null,
    ) = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext
        val query = buildQueries(title, artist).firstOrNull() ?: return@withContext
        coroutineScope {
            for (src in listOf(SourceId.ARCOD, SourceId.MONOCHROME, SourceId.QOBUZ_DL)) {
                if (isSourceCoolingDown(src)) continue
                launch {
                    runCatching { searchSource(src, query, "LOSSLESS", "off") }
                        .onFailure { if (it is CancellationException) throw it }
                }
            }
        }
    }

    suspend fun resolveStream(
        title: String,
        artist: String,
        expectedDurationSeconds: Int? = null,
        preferredQuality: Int = LosslessMusicApi.QUALITY_MAX_HI_RES,
        excludedUrls: Set<String> = emptySet(),
    ): LosslessAudioStream? = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext null

        val qualityToken = when (preferredQuality) {
            LosslessMusicApi.QUALITY_MP3_320 -> "HIGH"
            LosslessMusicApi.QUALITY_DATA_SAVER -> "LOW"
            LosslessMusicApi.QUALITY_DOLBY_ATMOS -> "DOLBY_ATMOS"
            else -> "LOSSLESS"
        }
        val atmosToken = if (preferredQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS) "prefer" else "off"
        val queries = buildQueries(title, artist)
        val activeSources = SourceId.entries.filter { !isSourceCoolingDown(it) }
            .ifEmpty { SourceId.entries.toList() }

        val matchCtx = currentCoroutineContext()[AddonTrackMatched]
        val winner = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            coroutineScope {
                val results = Channel<LosslessAudioStream?>(activeSources.size)
                val jobs = activeSources.map { src ->
                    launch {
                        val stream = try {
                            resolveFromSingleSource(
                                src = src,
                                queries = queries,
                                title = title,
                                artist = artist,
                                expectedDurationSec = expectedDurationSeconds,
                                qualityToken = qualityToken,
                                atmosToken = atmosToken,
                                preferredQuality = preferredQuality,
                                excludedUrls = excludedUrls,
                                onMatched = { matchCtx?.matched = true },
                                diag = null,
                            )
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            null
                        }
                        results.trySend(stream)
                    }
                }
                var best: LosslessAudioStream? = null
                for (i in activeSources.indices) {
                    val item = results.receive()
                    if (item != null) {
                        best = item
                        jobs.forEach { it.cancel() }
                        break
                    }
                }
                best
            }
        }
        if (winner != null) {
            Log.i(TAG, "ReZenOnance resolved '${title}' (${winner.bitDepth}-bit/${winner.samplingRate}kHz, mime=${winner.mimeType})")
        }
        winner
    }

    /** Verbose diagnostic trace for MornyeSourcesActivity's Test Track tool. */
    suspend fun resolveStreamDiagnostic(
        title: String = "Starboy",
        artist: String = "The Weeknd",
        expectedDurationSeconds: Int? = 230,
    ): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        val queries = buildQueries(title, artist)
        lines += "\n[ReZenOnance] queries=${queries.take(2).joinToString(" | ")}"
        for (src in SourceId.entries) {
            val cooling = isSourceCoolingDown(src)
            lines += "\n[rezenonance:${src.id}] base=${src.baseUrl} coolingDown=$cooling"
            val diag = mutableListOf<String>()
            val stream = runCatching {
                resolveFromSingleSource(
                    src = src,
                    queries = queries,
                    title = title,
                    artist = artist,
                    expectedDurationSec = expectedDurationSeconds,
                    qualityToken = "LOSSLESS",
                    atmosToken = "off",
                    preferredQuality = LosslessMusicApi.QUALITY_MAX_HI_RES,
                    excludedUrls = emptySet(),
                    onMatched = {},
                    diag = diag,
                )
            }.getOrNull()
            lines += diag
            if (stream != null) {
                lines += "  SUCCESS (${stream.sourceName}): ${stream.bitDepth}-bit/${stream.samplingRate}kHz -> ${stream.url.take(120)}"
            } else {
                lines += "  FAILED: no playable stream returned"
            }
        }
        lines.joinToString("\n")
    }

    private suspend fun resolveFromSingleSource(
        src: SourceId,
        queries: List<String>,
        title: String,
        artist: String,
        expectedDurationSec: Int?,
        qualityToken: String,
        atmosToken: String,
        preferredQuality: Int,
        excludedUrls: Set<String>,
        onMatched: () -> Unit,
        diag: MutableList<String>?,
    ): LosslessAudioStream? {
        val cacheKey = "${src.id}|${title.lowercase(Locale.ROOT)}|${artist.lowercase(Locale.ROOT)}|${expectedDurationSec ?: 0}"
        val cachedTrack = if (diag == null) synchronized(trackCache) { trackCache[cacheKey] } else null
        if (cachedTrack != null) {
            onMatched()
            fetchStreamForCandidate(src, cachedTrack, qualityToken, atmosToken, preferredQuality, expectedDurationSec, excludedUrls, diag)?.let {
                return it
            }
        }

        for (q in queries.take(3)) {
            currentCoroutineContext().ensureActive()
            val candidates = searchSource(src, q, qualityToken, atmosToken, diag) ?: continue
            val matched = candidates.filter {
                matchesTrack(it, title, artist, expectedDurationSec, allowAtmos = preferredQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS)
            }.sortedByDescending { if (it.isHiRes) 1 else 0 }

            for (cand in matched.take(2)) {
                onMatched()
                val stream = fetchStreamForCandidate(
                    src = src,
                    cand = cand,
                    qualityToken = qualityToken,
                    atmosToken = atmosToken,
                    preferredQuality = preferredQuality,
                    expectedDurationSec = cand.durationSec.takeIf { it > 0 } ?: expectedDurationSec,
                    excludedUrls = excludedUrls,
                    diag = diag,
                )
                if (stream != null) {
                    synchronized(trackCache) { trackCache[cacheKey] = cand }
                    return stream
                }
            }
        }
        return null
    }

    private suspend fun searchSource(
        src: SourceId,
        query: String,
        qualityToken: String,
        atmosToken: String,
        diag: MutableList<String>? = null,
    ): List<CandidateTrack>? {
        val resp = when (src) {
            SourceId.ARCOD -> executeGet(
                url = "${src.baseUrl}/api/search?q=${enc(query)}",
                headers = mapOf(
                    "Referer" to "${src.baseUrl}/",
                    "Origin" to src.baseUrl,
                    "User-Agent" to DESKTOP_UA,
                ),
            )
            SourceId.MONOCHROME -> executeGet(
                url = "${src.baseUrl}/search/tracks?q=${enc(query)}&limit=10",
                headers = mapOf(
                    "Referer" to "https://monochrome.st/",
                    "Origin" to "https://monochrome.st",
                    "User-Agent" to DESKTOP_UA,
                ),
            )
            SourceId.QOBUZ_DL -> executeGet(
                url = "${src.baseUrl}/api/get-music?q=${enc(query)}&offset=0",
                headers = mapOf("User-Agent" to DESKTOP_UA),
            )
            SourceId.LAST_BABE -> {
                val base = resolveLastBabeBaseUrl() ?: return null
                executeGet(
                    url = "$base/search?q=${enc(query)}",
                    headers = mapOf("User-Agent" to DESKTOP_UA),
                )
            }
            SourceId.ELJOHNZC, SourceId.DEEZER_ADDON -> executeGet(
                url = "${src.baseUrl}/search?q=${enc(query)}&quality=$qualityToken&atmos=$atmosToken",
                headers = mapOf("User-Agent" to ADDON_UA),
            )
        }

        diag?.add("  search ($query) -> HTTP ${resp?.code ?: "err"}")
        if (resp == null || resp.code !in 200..299) {
            if (resp == null || resp.code == 429 || resp.code >= 500) {
                markCooldown(src, resp?.code ?: 0)
            }
            return null
        }

        return when (src) {
            SourceId.ARCOD, SourceId.QOBUZ_DL -> {
                val arr = resp.json?.optJSONObject("data")?.optJSONObject("tracks")?.optJSONArray("items") ?: return emptyList()
                parseQobuzStyleArray(arr)
            }
            SourceId.MONOCHROME -> {
                val arr = resp.json?.optJSONArray("tracks") ?: return emptyList()
                parseMonochromeArray(arr)
            }
            SourceId.LAST_BABE -> {
                val arr = resp.json?.optJSONArray("tracks") ?: resp.array ?: return emptyList()
                parseGenericAddonArray(arr)
            }
            SourceId.ELJOHNZC, SourceId.DEEZER_ADDON -> {
                val arr = resp.json?.optJSONArray("tracks") ?: resp.array ?: return emptyList()
                parseGenericAddonArray(arr)
            }
        }
    }

    private suspend fun fetchStreamForCandidate(
        src: SourceId,
        cand: CandidateTrack,
        qualityToken: String,
        atmosToken: String,
        preferredQuality: Int,
        expectedDurationSec: Int?,
        excludedUrls: Set<String>,
        diag: MutableList<String>?,
    ): LosslessAudioStream? {
        val cleanId = cand.upstreamId.substringAfterLast(':').trim()
        if (!cleanId.matches(Regex("""^[A-Za-z0-9_-]+$"""))) return null

        if (src == SourceId.MONOCHROME) {
            val streamUrl = "${src.baseUrl}/track/${enc(cleanId)}"
            if (streamUrl in excludedUrls) return null
            val ok = headProbe(
                url = streamUrl,
                headers = mapOf(
                    "Referer" to "https://monochrome.st/",
                    "Origin" to "https://monochrome.st",
                    "User-Agent" to DESKTOP_UA,
                ),
            )
            diag?.add("  HEAD /track/$cleanId -> ${if (ok) "OK" else "blocked/429"}")
            if (!ok) {
                markCooldown(src, 429)
                return null
            }
            return LosslessAudioStream(
                url = streamUrl,
                mimeType = "audio/flac",
                bitDepth = 16,
                samplingRate = 44.1,
                formatId = LosslessMusicApi.QUALITY_CD_LOSSLESS,
                durationSeconds = expectedDurationSec ?: 0,
                sourceName = "ReZenOnance",
            )
        }

        val resp = when (src) {
            SourceId.ARCOD -> {
                val qParam = when (preferredQuality) {
                    LosslessMusicApi.QUALITY_MP3_320, LosslessMusicApi.QUALITY_DATA_SAVER -> "5"
                    LosslessMusicApi.QUALITY_CD_LOSSLESS -> "6"
                    LosslessMusicApi.QUALITY_HI_RES_96 -> "7"
                    else -> "27"
                }
                executeGet(
                    url = "${src.baseUrl}/api/player/stream/${enc(cleanId)}?quality=$qParam",
                    headers = mapOf(
                        "Referer" to "${src.baseUrl}/",
                        "Origin" to src.baseUrl,
                        "User-Agent" to DESKTOP_UA,
                    ),
                )
            }
            SourceId.QOBUZ_DL -> {
                val qParam = when (preferredQuality) {
                    LosslessMusicApi.QUALITY_MP3_320, LosslessMusicApi.QUALITY_DATA_SAVER -> "5"
                    LosslessMusicApi.QUALITY_CD_LOSSLESS -> "6"
                    LosslessMusicApi.QUALITY_HI_RES_96 -> "7"
                    else -> "27"
                }
                executeGet(
                    url = "${src.baseUrl}/api/download-music?track_id=${enc(cleanId)}&quality=$qParam",
                    headers = mapOf("User-Agent" to DESKTOP_UA),
                )
            }
            SourceId.LAST_BABE -> {
                val base = resolveLastBabeBaseUrl() ?: return null
                executeGet(
                    url = "$base/stream/${enc(cleanId)}?quality=$qualityToken",
                    headers = mapOf("User-Agent" to DESKTOP_UA),
                )
            }
            SourceId.ELJOHNZC, SourceId.DEEZER_ADDON -> executeGet(
                url = "${src.baseUrl}/stream/${enc(cleanId)}?quality=$qualityToken&atmos=$atmosToken",
                headers = mapOf("User-Agent" to ADDON_UA),
            )
            SourceId.MONOCHROME -> null
        }

        diag?.add("  stream ($cleanId) -> HTTP ${resp?.code ?: "err"}")
        if (resp == null || resp.code !in 200..299 || resp.json == null) {
            if (resp == null || resp.code == 429 || resp.code >= 500) markCooldown(src, resp?.code ?: 0)
            return null
        }

        val root = resp.json
        if (root.has("success") && !root.optBoolean("success", true)) return null
        val payload = if (src == SourceId.QOBUZ_DL) (root.optJSONObject("data") ?: root) else root
        if (payload.optBoolean("encrypted", false)) return null

        val url = payload.optString("url", "").trim()
        if (!url.startsWith("https://", ignoreCase = true) || url in excludedUrls) return null
        if (LosslessMusicApi.isDecoyStream(url)) return null

        val rawMime = payload.optString("mimeType", "").trim().lowercase(Locale.ROOT)
        val rawFormat = payload.optString("format", "").trim().lowercase(Locale.ROOT)
        val manifestType = payload.optString("manifest", "none").trim().lowercase(Locale.ROOT)
        val mime = when {
            manifestType == "dash" -> "application/dash+xml"
            manifestType == "hls" -> "application/x-mpegURL"
            rawMime.contains("/") -> rawMime
            rawFormat == "mp3" -> "audio/mpeg"
            rawFormat == "m4a" || rawFormat == "aac" -> "audio/mp4"
            else -> "audio/flac"
        }

        val bits = payload.optInt("bitDepth", 0).takeIf { it in 8..32 }
            ?: if (mime == "audio/flac" && cand.isHiRes) 24 else if (mime == "audio/flac") 16 else 0
        val rawRate = payload.optDouble("sampleRate", 0.0)
        val rateKhz = when {
            rawRate > 1000.0 -> rawRate / 1000.0
            rawRate > 0.0 -> rawRate
            else -> 44.1
        }
        val bitrateKbps = payload.optInt("bitrate", 0).takeIf { it > 0 }
        val formatId = when {
            cand.isAtmos || preferredQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS -> LosslessMusicApi.QUALITY_DOLBY_ATMOS
            mime == "audio/mpeg" || rawFormat == "mp3" || preferredQuality == LosslessMusicApi.QUALITY_MP3_320 -> LosslessMusicApi.QUALITY_MP3_320
            preferredQuality == LosslessMusicApi.QUALITY_DATA_SAVER -> LosslessMusicApi.QUALITY_DATA_SAVER
            bits > 16 && rateKhz > 96.0 -> LosslessMusicApi.QUALITY_MAX_HI_RES
            bits > 16 || rateKhz > 48.0 -> LosslessMusicApi.QUALITY_HI_RES_96
            else -> LosslessMusicApi.QUALITY_CD_LOSSLESS
        }

        return LosslessAudioStream(
            url = url,
            mimeType = mime,
            bitDepth = bits,
            samplingRate = rateKhz,
            formatId = formatId,
            bitrateKbps = bitrateKbps,
            trackId = cleanId.toLongOrNull() ?: 0L,
            durationSeconds = expectedDurationSec ?: 0,
            sourceName = "ReZenOnance",
        )
    }

    private suspend fun resolveLastBabeBaseUrl(): String? = lastBabeMutex.withLock {
        val now = System.currentTimeMillis()
        lastBabeBaseUrl?.takeIf { now < lastBabeExpiresAtMs - 60_000L }?.let { return@withLock it }
        val root = SourceId.LAST_BABE.baseUrl
        val chResp = executeGet("$root/challenge", emptyMap()) ?: return@withLock null
        if (chResp.code !in 200..299 || chResp.json == null) return@withLock null
        val challenge = chResp.json.optString("challenge", "").trim()
        if (challenge.isBlank()) return@withLock null
        val difficulty = chResp.json.optInt("difficulty", 4).coerceIn(1, 6)
        val prefix = "0".repeat(difficulty)

        val md = MessageDigest.getInstance("SHA-256")
        var nonce = 0L
        var found: String? = null
        while (nonce < 200_000L) {
            currentCoroutineContext().ensureActive()
            nonce++
            val candidate = nonce.toString()
            val digest = md.digest((challenge + candidate).toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            if (hex.startsWith(prefix)) {
                found = candidate
                break
            }
        }
        val winningNonce = found ?: return@withLock null
        val mintBody = JSONObject().put("challenge", challenge).put("nonce", winningNonce).toString()
        val mintResp = executePost("$root/mint", mintBody) ?: return@withLock null
        if (mintResp.code !in 200..299 || mintResp.json == null) return@withLock null
        val manifestUrl = mintResp.json.optString("manifestUrl", "")
            .ifBlank { mintResp.json.optString("addonUrl", "") }.trim()
        if (!manifestUrl.startsWith("https://", ignoreCase = true)) return@withLock null
        val resolved = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
        val expSec = mintResp.json.optLong("expiresAt", 0L)
        lastBabeBaseUrl = resolved
        lastBabeExpiresAtMs = if (expSec > 0L) {
            if (expSec > 1_000_000_000_000L) expSec else expSec * 1_000L
        } else {
            now + 48L * 60L * 60L * 1000L
        }
        resolved
    }

    private fun parseQobuzStyleArray(arr: JSONArray): List<CandidateTrack> = buildList {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.opt("id")?.toString()?.trim().orEmpty()
            val title = item.optString("title", "").trim()
            if (id.isBlank() || title.isBlank()) continue
            val performer = item.optJSONObject("performer")?.optString("name", "").orEmpty().trim()
            val albumArtist = item.optJSONObject("album")?.optJSONObject("artist")?.optString("name", "").orEmpty().trim()
            val maxBits = item.optInt("maximum_bit_depth", 0)
            add(
                CandidateTrack(
                    upstreamId = id,
                    title = title,
                    artist = performer.ifBlank { albumArtist },
                    albumArtist = albumArtist,
                    durationSec = item.optInt("duration", 0),
                    isHiRes = maxBits > 16,
                ),
            )
        }
    }

    private fun parseMonochromeArray(arr: JSONArray): List<CandidateTrack> = buildList {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = (item.opt("id") ?: item.opt("trackId"))?.toString()?.trim().orEmpty()
            val title = item.optString("title", "").trim()
            if (id.isBlank() || title.isBlank()) continue
            val artistsArr = item.optJSONArray("artistNames")
            val artist = buildString {
                if (artistsArr != null) {
                    for (j in 0 until artistsArr.length()) {
                        val name = artistsArr.optString(j, "").trim()
                        if (name.isNotBlank()) {
                            if (isNotEmpty()) append(", ")
                            append(name)
                        }
                    }
                }
            }
            val durSec = (item.optDouble("duration", 0.0) / 1000.0).toInt()
            add(CandidateTrack(upstreamId = id, title = title, artist = artist, durationSec = durSec))
        }
    }

    private fun parseGenericAddonArray(arr: JSONArray): List<CandidateTrack> = buildList {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = (item.opt("upstreamId") ?: item.opt("trackId") ?: item.opt("id"))?.toString()?.trim().orEmpty()
            val title = item.optString("title", "").trim()
            if (id.isBlank() || title.isBlank()) continue
            val rawArtist = item.opt("artist")
            val artist = when (rawArtist) {
                is String -> rawArtist.trim()
                is JSONObject -> rawArtist.optString("name", "").trim()
                else -> {
                    val arrA = item.optJSONArray("artists")
                    (0 until (arrA?.length() ?: 0)).mapNotNull { arrA?.optString(it)?.trim()?.takeIf(String::isNotBlank) }.joinToString(", ")
                }
            }
            val q = item.optString("audioQuality", "").ifBlank { item.optString("quality", "") }.uppercase(Locale.ROOT)
            val atmos = item.optBoolean("atmos", false) || q.contains("ATMOS")
            add(
                CandidateTrack(
                    upstreamId = id,
                    title = title,
                    artist = artist,
                    durationSec = item.optInt("duration", 0),
                    isHiRes = q.contains("HI_RES") || q.contains("HI-RES") || q.contains("24"),
                    isAtmos = atmos,
                ),
            )
        }
    }

    private fun matchesTrack(
        cand: CandidateTrack,
        expectedTitle: String,
        expectedArtist: String,
        expectedDurationSec: Int?,
        allowAtmos: Boolean,
    ): Boolean {
        if (cand.isAtmos && !allowAtmos) return false
        val wantParsed = LosslessMusicApi.parseTitle(expectedTitle, expectedArtist)
        val wantCore = LosslessMusicApi.normalizeText(LosslessMusicApi.cleanForSearch(wantParsed.core.ifBlank { expectedTitle }))
        val wantStripped = fold(LosslessMusicApi.cleanForSearch(expectedTitle))
        if (wantCore.isBlank() && wantStripped.isBlank()) return false

        val candParsed = LosslessMusicApi.parseTitle(cand.title, cand.artist)
        val candKeys = setOf(
            LosslessMusicApi.normalizeText(LosslessMusicApi.cleanForSearch(candParsed.core.ifBlank { cand.title })),
            fold(LosslessMusicApi.cleanForSearch(cand.title)),
        ).filter { it.isNotBlank() }

        val titleOk = (wantCore.isNotBlank() && wantCore in candKeys) ||
            (wantStripped.isNotBlank() && wantStripped in candKeys)
        if (!titleOk) return false

        val blockedVariant = listOf("karaoke", "instrumental", "live", "remix", "acoustic", "slowed", "sped up", "tribute")
        val wantFull = fold(expectedTitle)
        val candFull = fold(cand.title)
        for (kw in blockedVariant) {
            val re = Regex("""\b${Regex.escape(kw)}\b""")
            if (re.containsMatchIn(candFull) && !re.containsMatchIn(wantFull)) return false
        }

        val artistOk = (expectedArtist.isNotBlank() &&
            LosslessMusicApi.isVerifiedArtistMatch(expectedArtist, cand.artist, cand.albumArtist, null)) ||
            fallbackArtistMatch(expectedArtist, cand.artist)
        if (!artistOk) return false

        if (expectedDurationSec != null && expectedDurationSec > 0 && cand.durationSec > 0) {
            if (expectedDurationSec > 45 && cand.durationSec <= 35) return false
            if (abs(expectedDurationSec - cand.durationSec) > 45) return false
        }
        return true
    }

    private fun fallbackArtistMatch(expected: String, found: String): Boolean {
        val a = fold(expected)
        val b = fold(found)
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        val first = a.split(' ').firstOrNull { it.length >= 3 } ?: return false
        return b.contains(first)
    }

    private fun buildQueries(title: String, artist: String): List<String> {
        val raw = title.trim()
        if (raw.isBlank()) return emptyList()
        val parsed = LosslessMusicApi.parseTitle(raw, artist)
        val cleanCore = LosslessMusicApi.cleanForSearch(parsed.core.ifBlank { raw }).ifBlank { raw }
        val cleanFull = LosslessMusicApi.cleanForSearch(raw).ifBlank { raw }
        val mainArtist = artist.replace(Regex("""\s*-\s*topic\s*$""", RegexOption.IGNORE_CASE), "")
            .split(Regex("""\s*(?:[,;&]|\s+(?:feat\.?|ft\.?|featuring)\s+)\s*""", RegexOption.IGNORE_CASE))
            .firstOrNull().orEmpty().trim()
        return buildList {
            if (mainArtist.isNotBlank()) add("$cleanCore $mainArtist")
            if (cleanFull != cleanCore && mainArtist.isNotBlank()) add("$cleanFull $mainArtist")
            add(cleanCore)
            if (cleanFull != cleanCore) add(cleanFull)
        }.map { it.replace(Regex("""\s+"""), " ").trim() }.filter { it.isNotBlank() }.distinct()
    }

    private fun fold(value: String): String {
        val nfd = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("""[\u0300-\u036f]"""), "")
        return nfd.lowercase(Locale.ROOT)
            .replace(Regex("""[’'`´]"""), "")
            .replace(Regex("""[^a-z0-9\u00c0-\uffff]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isSourceCoolingDown(src: SourceId): Boolean =
        (cooldownUntilMs[src.id] ?: 0L) > SystemClock.elapsedRealtime()

    private fun markCooldown(src: SourceId, status: Int) {
        val dur = if (status == 429) COOLDOWN_429_MS else COOLDOWN_ERR_MS
        cooldownUntilMs[src.id] = SystemClock.elapsedRealtime() + dur
    }

    private fun headProbe(url: String, headers: Map<String, String>): Boolean = runCatching {
        val req = Request.Builder().url(url).head().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        probeClient.newCall(req).execute().use { it.code < 400 && it.code != 429 }
    }.getOrDefault(false)

    private fun executeGet(url: String, headers: Map<String, String>): HttpResp? = runCatching {
        val req = Request.Builder().url(url).header("Accept", "application/json").apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        httpClient.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            val obj = runCatching { if (txt.trimStart().startsWith("{")) JSONObject(txt) else null }.getOrNull()
            val arr = runCatching { if (txt.trimStart().startsWith("[")) JSONArray(txt) else null }.getOrNull()
            HttpResp(resp.code, txt, obj, arr)
        }
    }.getOrNull()

    private fun executePost(url: String, jsonBody: String): HttpResp? = runCatching {
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json")
            .header("User-Agent", DESKTOP_UA)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            val obj = runCatching { if (txt.trimStart().startsWith("{")) JSONObject(txt) else null }.getOrNull()
            HttpResp(resp.code, txt, obj, null)
        }
    }.getOrNull()

    private companion object {
        const val TAG = "ReZenOnanceProvider"
        const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        const val ADDON_UA = "BitChord-Addon/1.0"
        const val RESOLVE_TIMEOUT_MS = 13_000L
        const val COOLDOWN_429_MS = 120_000L
        const val COOLDOWN_ERR_MS = 60_000L

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
