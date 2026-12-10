package com.lastwave.app.data.lossless.mornye

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import com.lastwave.app.data.addon.HybridMediaServer
import com.lastwave.app.data.lossless.AddonTrackMatched
import com.lastwave.app.data.lossless.LosslessAudioStream
import com.lastwave.app.data.lossless.LosslessMusicApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

data class MornyeSession(
    val id: String,
    val secret: String,
    val expiresAt: String,
    val installId: String,
)

private data class TrackCandidate(
    val id: String,
    val hires: Boolean? = null,
    val maxBits: Int = 0,
    val durationSec: Int = 0,
)

@Singleton
class MornyeProvider @Inject constructor(
    @ApplicationContext private val appContext: Context,
    okHttpClient: OkHttpClient,
    private val configSync: MornyeConfigSync,
    private val hybridMediaServer: HybridMediaServer,
) {
    private val httpClient = okHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private val trackIdCache = object : LinkedHashMap<String, TrackCandidate>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrackCandidate>?) = size > 200
    }

    private val tidalTokenMutex = Mutex()
    @Volatile
    private var tidalAccessToken: String = ""
    @Volatile
    private var tidalTokenExpiresAtMs: Long = 0L

    @Volatile
    private var lastHttpError: String? = null
    @Volatile
    private var lastDebugToastMs = 0L

    private val prefs get() = appContext.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE)

    /** True when at least one Laya-supported Mornye source is toggled ON and has a valid saved session. */
    fun hasAnyActiveProvider(): Boolean {
        val now = System.currentTimeMillis()
        return MornyeConfigSync.STREAM_SUPPORTED_PROVIDERS.any { kind ->
            if (!MornyeConfigSync.isProviderEnabled(appContext, kind)) return@any false
            val session = getSavedSession(appContext, kind) ?: return@any false
            val expMs = parseIsoMs(session.expiresAt)
            expMs <= 0L || expMs > now
        }
    }

    suspend fun resolveStream(
        title: String,
        artist: String,
        expectedDurationSeconds: Int? = null,
        preferredQuality: Int = LosslessMusicApi.QUALITY_MAX_HI_RES,
        allowInteractiveAuth: Boolean = true,
    ): LosslessAudioStream? = withContext(Dispatchers.IO) {
        val cfg = configSync.getConfig(forceRefresh = false)
        if (!cfg.enabled) return@withContext null

        lastHttpError = null
        var anyAttempted = false

        val wantsHiRes = preferredQuality == LosslessMusicApi.QUALITY_MAX_HI_RES ||
            preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96 ||
            preferredQuality == LosslessMusicApi.QUALITY_DOLBY_ATMOS
        val wantsLossy = preferredQuality == LosslessMusicApi.QUALITY_MP3_320 ||
            preferredQuality == LosslessMusicApi.QUALITY_DATA_SAVER

        if (wantsLossy) {
            if (!MornyeConfigSync.isProviderEnabled(appContext, "tidal")) return@withContext null
            val tidalSession = getValidSession(cfg, "tidal") ?: return@withContext null
            val ti = findTidalTrack(cfg, title, artist, expectedDurationSeconds) ?: return@withContext null
            currentCoroutineContext()[AddonTrackMatched]?.matched = true
            val q = if (preferredQuality == LosslessMusicApi.QUALITY_DATA_SAVER) "LOW" else "HIGH"
            return@withContext fetchTidalStream(
                cfg = cfg,
                session = tidalSession,
                tidalId = ti.id,
                qualities = listOf(q),
                preferredQuality = preferredQuality,
                expectedDurationSec = ti.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds,
            )
        }

        val orderedProviders = (cfg.providerOrder + listOf("qobuz", "tidal", "deezer"))
            .map { it.lowercase(Locale.ROOT) }
            .distinct()

        for (kind in orderedProviders) {
            when (kind) {
                "qobuz" -> {
                    if (!MornyeConfigSync.isProviderEnabled(appContext, "qobuz")) continue
                    val qSession = getValidSession(cfg, "qobuz") ?: continue
                    anyAttempted = true
                    val qTrack = findQobuzTrack(cfg, qSession, title, artist, expectedDurationSeconds) ?: continue
                    currentCoroutineContext()[AddonTrackMatched]?.matched = true
                    val qualities = if (wantsHiRes) listOf("hi-res-max", "cd") else listOf("cd")
                    val durationSec = qTrack.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds
                    fetchQobuzStream(
                        cfg = cfg,
                        session = qSession,
                        qobuzId = qTrack.id,
                        qualities = qualities,
                        preferredQuality = preferredQuality,
                        expectedDurationSec = durationSec,
                    )?.let { return@withContext it }
                }

                "tidal" -> {
                    if (!MornyeConfigSync.isProviderEnabled(appContext, "tidal")) continue
                    val tSession = getValidSession(cfg, "tidal") ?: continue
                    anyAttempted = true
                    val tTrack = findTidalTrack(cfg, title, artist, expectedDurationSeconds) ?: continue
                    currentCoroutineContext()[AddonTrackMatched]?.matched = true
                    val tiers = if (wantsHiRes && tTrack.hires != false) {
                        listOf("HI_RES_LOSSLESS", "LOSSLESS")
                    } else {
                        listOf("LOSSLESS")
                    }
                    val durationSec = tTrack.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds
                    fetchTidalStream(
                        cfg = cfg,
                        session = tSession,
                        tidalId = tTrack.id,
                        qualities = tiers,
                        preferredQuality = preferredQuality,
                        expectedDurationSec = durationSec,
                    )?.let { return@withContext it }
                }

                "deezer" -> {
                    if (!MornyeConfigSync.isProviderEnabled(appContext, "deezer")) continue
                    val dSession = getValidSession(cfg, "deezer") ?: continue
                    anyAttempted = true
                    val dTrack = findDeezerTrack(cfg, title, artist, expectedDurationSeconds) ?: continue
                    currentCoroutineContext()[AddonTrackMatched]?.matched = true
                    val durationSec = dTrack.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds
                    fetchDeezerStream(
                        cfg = cfg,
                        session = dSession,
                        deezerId = dTrack.id,
                        expectedDurationSec = durationSec,
                    )?.let { return@withContext it }
                }
            }
        }

        if (anyAttempted && lastHttpError != null) {
            debugToast(lastHttpError!!)
        }
        null
    }

    /**
     * Runs a verbose step-by-step diagnostic trace for a test track (default: "Starboy" by
     * "The Weeknd") across all configured Mornye providers, reporting toggle/session state,
     * search endpoints & HTTP codes, ticket minting, and `/dl/...` responses.
     */
    suspend fun resolveStreamDiagnostic(
        title: String = "Starboy",
        artist: String = "The Weeknd",
        expectedDurationSeconds: Int? = 230,
    ): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        val cfg = configSync.getConfig(forceRefresh = true)
        lines += "Track: \"$title\" - $artist (active=${hasAnyActiveProvider()})"
        lines += "Remote config: enabled=${cfg.enabled}, ext=v${cfg.integrationVersion} (${cfg.integrationVersionCode}), base=${cfg.zarzBase}, order=${cfg.providerOrder.joinToString(",")}"
        if (!cfg.enabled) {
            lines += "STOP: Remote config has enabled=false"
            return@withContext lines.joinToString("\n")
        }

        for (kind in MornyeConfig.ALL_PROVIDERS) {
            val enabled = MornyeConfigSync.isProviderEnabled(appContext, kind)
            val saved = getSavedSession(appContext, kind)
            val expMs = saved?.let { parseIsoMs(it.expiresAt) } ?: 0L
            val expired = saved != null && expMs > 0L && expMs <= System.currentTimeMillis()
            val sessionLabel = when {
                saved == null -> "none"
                expired -> "EXPIRED (${saved.expiresAt})"
                else -> "id=${saved.id.take(8)}… exp=${saved.expiresAt.ifBlank { "none" }}"
            }

            if (kind !in MornyeConfigSync.STREAM_SUPPORTED_PROVIDERS) {
                lines += "\n[mornye:$kind] toggle=${if (enabled) "ON" else "OFF"}, session=$sessionLabel"
                lines += "  Verify/auth config only (Qobuz, Tidal & Deezer stream protocols supported)."
                continue
            }

            lines += "\n[mornye:$kind] toggle=${if (enabled) "ON" else "OFF"}, session=$sessionLabel"
            val session = if (saved != null && !expired) getValidSession(cfg, kind) else null
            if (session == null) {
                lines += "  Skipped stream lookup: Verify & grant $kind first."
                continue
            }

            when (kind) {
                "qobuz" -> {
                    val track = findQobuzTrack(cfg, session, title, artist, expectedDurationSeconds, lines)
                    if (track == null) {
                        lines += "  Search returned no matching Qobuz track."
                    } else {
                        lines += "  Matched Qobuz id=${track.id} maxBits=${track.maxBits} dur=${track.durationSec}s"
                        val stream = fetchQobuzStream(
                            cfg = cfg,
                            session = session,
                            qobuzId = track.id,
                            qualities = listOf("hi-res-max", "cd"),
                            preferredQuality = LosslessMusicApi.QUALITY_MAX_HI_RES,
                            expectedDurationSec = track.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds,
                            diag = lines,
                        )
                        if (stream != null) {
                            lines += "  SUCCESS (${stream.sourceName}): ${stream.bitDepth}-bit/${stream.samplingRate}kHz -> ${stream.url.take(120)}"
                        } else {
                            lines += "  FAILED: ${lastHttpError ?: "No stream URL in /dl/qbz response"}"
                        }
                    }
                }

                "tidal" -> {
                    val track = findTidalTrack(cfg, title, artist, expectedDurationSeconds, lines)
                    if (track == null) {
                        lines += "  Search returned no matching Tidal track."
                    } else {
                        lines += "  Matched Tidal id=${track.id} hires=${track.hires} dur=${track.durationSec}s"
                        val tiers = if (track.hires != false) listOf("HI_RES_LOSSLESS", "LOSSLESS") else listOf("LOSSLESS")
                        val stream = fetchTidalStream(
                            cfg = cfg,
                            session = session,
                            tidalId = track.id,
                            qualities = tiers,
                            preferredQuality = LosslessMusicApi.QUALITY_MAX_HI_RES,
                            expectedDurationSec = track.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds,
                            diag = lines,
                        )
                        if (stream != null) {
                            val summaryUrl = if (stream.url.startsWith("data:")) {
                                "${stream.url.substringBefore(',')} (length=${stream.url.length})"
                            } else {
                                stream.url.take(120)
                            }
                            lines += "  SUCCESS (${stream.sourceName}): ${stream.bitDepth}-bit/${stream.samplingRate}kHz (${stream.mimeType}) -> $summaryUrl"
                        } else {
                            lines += "  FAILED: ${lastHttpError ?: "No stream URL/manifest in /dl/tid response"}"
                        }
                    }
                }

                "deezer" -> {
                    val track = findDeezerTrack(cfg, title, artist, expectedDurationSeconds, lines)
                    if (track == null) {
                        lines += "  Search returned no matching playable Deezer track."
                    } else {
                        lines += "  Matched Deezer id=${track.id} dur=${track.durationSec}s"
                        val stream = fetchDeezerStream(
                            cfg = cfg,
                            session = session,
                            deezerId = track.id,
                            expectedDurationSec = track.durationSec.takeIf { it > 0 } ?: expectedDurationSeconds,
                            diag = lines,
                        )
                        if (stream != null) {
                            lines += "  SUCCESS (${stream.sourceName}): ${stream.bitDepth}-bit/${stream.samplingRate}kHz -> ${stream.url.take(120)}"
                        } else {
                            lines += "  FAILED: ${lastHttpError ?: "No FLAC stream returned from /dl/dzr"}"
                        }
                    }
                }
            }
        }
        lines.joinToString("\n")
    }

    /** Pre-warms track ID lookups for queued tracks without spending single-use tickets. */
    suspend fun warmSearch(
        title: String,
        artist: String,
        expectedDurationSeconds: Int? = null,
        preferredQuality: Int = LosslessMusicApi.QUALITY_MAX_HI_RES,
    ) = withContext(Dispatchers.IO) {
        if (title.isBlank() || artist.isBlank()) return@withContext
        val cfg = configSync.getConfig(forceRefresh = false)
        if (!cfg.enabled) return@withContext
        coroutineScope {
            val qJob = async {
                runCatching {
                    if (MornyeConfigSync.isProviderEnabled(appContext, "qobuz")) {
                        val qSession = getSavedSession(appContext, "qobuz")
                        if (qSession != null) {
                            findQobuzTrack(cfg, qSession, title, artist, expectedDurationSeconds)
                        }
                    }
                }
            }
            val tJob = async {
                runCatching {
                    if (MornyeConfigSync.isProviderEnabled(appContext, "tidal") &&
                        getSavedSession(appContext, "tidal") != null
                    ) {
                        findTidalTrack(cfg, title, artist, expectedDurationSeconds)
                    }
                }
            }
            val dJob = async {
                runCatching {
                    if (MornyeConfigSync.isProviderEnabled(appContext, "deezer") &&
                        getSavedSession(appContext, "deezer") != null
                    ) {
                        findDeezerTrack(cfg, title, artist, expectedDurationSeconds)
                    }
                }
            }
            qJob.await()
            tJob.await()
            dJob.await()
        }
    }

    private fun debugToast(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastDebugToastMs < 8_000L) return
        lastDebugToastMs = now
        Log.w(TAG, message)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    // ── Session Management (no mid-song browser popups) ──────────────────────

    private fun getValidSession(cfg: MornyeConfig, kind: String): MornyeSession? {
        val existing = getSavedSession(appContext, kind) ?: return null
        val expMs = parseIsoMs(existing.expiresAt)
        val now = System.currentTimeMillis()
        if (expMs > 0L && expMs <= now) {
            clearSession(appContext, kind)
            return null
        }
        if (expMs > 0L && expMs - now < cfg.refreshAheadMs) {
            refreshSessionIfPossible(cfg, kind, existing)
        }
        return getSavedSession(appContext, kind) ?: existing
    }

    private fun refreshSessionIfPossible(cfg: MornyeConfig, kind: String, session: MornyeSession) {
        val retryAfterKey = "refresh_retry_$kind"
        if (System.currentTimeMillis() < prefs.getLong(retryAfterKey, 0L)) return
        val body = JSONObject().put("install_id", session.installId).toString()
        val headers = signHeaders(cfg, kind, session, "POST", "/session/refresh", body)
        val resp = executeHttp("POST", "${cfg.zarzBase}/session/refresh", body, headers)
        if (resp != null && resp.code in 200..299 && resp.json != null) {
            saveSessionFromJson(appContext, kind, resp.json, session.installId, keepMissing = true)
            prefs.edit().remove(retryAfterKey).apply()
        } else {
            prefs.edit().putLong(retryAfterKey, System.currentTimeMillis() + 60_000L).apply()
        }
    }

    // ── Signed Gateway Calls ─────────────────────────────────────────────────

    private suspend fun signedJson(
        cfg: MornyeConfig,
        kind: String,
        session: MornyeSession,
        method: String,
        path: String,
        payload: JSONObject?,
        extraHeaders: Map<String, String> = emptyMap(),
        diag: MutableList<String>? = null,
    ): JSONObject? {
        val body = payload?.toString()
        val cleanPath = path.substringBefore('?')
        var providerRetries = 0

        while (true) {
            val headers = signHeaders(cfg, kind, session, method, path, body).toMutableMap()
            headers.putAll(extraHeaders)
            val resp = executeHttp(method, "${cfg.zarzBase}$path", body, headers) ?: run {
                lastHttpError = "Mornye $kind network error on $cleanPath"
                diag?.add("  $method $cleanPath -> network error / timeout")
                return null
            }
            if (resp.code in 200..299) {
                diag?.add("  $method $cleanPath -> HTTP ${resp.code}")
                return resp.json ?: JSONObject()
            }

            val code = resp.json?.optStr("code").orEmpty().uppercase(Locale.ROOT)
            val origin = resp.json?.optStr("origin").orEmpty().lowercase(Locale.ROOT)

            if (resp.code == 503 && origin == "provider" && code == "PROVIDER_UNAVAILABLE" && providerRetries < 2) {
                providerRetries++
                diag?.add("  $method $cleanPath -> HTTP 503 PROVIDER_UNAVAILABLE (retry $providerRetries)")
                delay(1_500L)
                continue
            }

            lastHttpError = "Mornye $kind HTTP ${resp.code} $cleanPath${if (code.isNotBlank()) " ($code)" else ""}"
            diag?.add("  $method $cleanPath -> HTTP ${resp.code} ${code.ifBlank { resp.text.take(80) }}")

            if ((resp.code == 401 && code == "SESSION_INVALID") ||
                (resp.code == 428 && code == "VERIFY_REQUIRED")
            ) {
                Log.w(TAG, "Mornye $kind session rejected (${resp.code} $code); clearing session")
                clearSession(appContext, kind)
                configSync.getConfig(forceRefresh = true)
            } else {
                Log.w(TAG, "Mornye $kind HTTP ${resp.code} on $cleanPath: ${resp.json?.optStr("error") ?: resp.text.take(120)}")
            }
            return null
        }
    }

    private suspend fun mintTicket(
        cfg: MornyeConfig,
        kind: String,
        session: MornyeSession,
        provider: String,
        resourceId: String,
        diag: MutableList<String>? = null,
    ): String? {
        val resourceHash = sha256Hex("$provider:track:${resourceId.lowercase(Locale.ROOT)}")
        val payload = JSONObject()
            .put("capability", "download_ticket")
            .put("provider", provider)
            .put("resource_hash", resourceHash)
        val resp = signedJson(cfg, kind, session, "POST", "/tickets", payload, diag = diag) ?: return null
        return resp.optStr("ticket_id").ifBlank { resp.optStr("ticket") }.takeIf { it.isNotBlank() }
    }

    // ── Qobuz Search & Stream ────────────────────────────────────────────────

    private suspend fun findQobuzTrack(
        cfg: MornyeConfig,
        session: MornyeSession,
        title: String,
        artist: String,
        expectedDurationSeconds: Int?,
        diag: MutableList<String>? = null,
    ): TrackCandidate? {
        val cacheKey = "q|${matchingFold(title)}|${matchingFold(artist)}|${expectedDurationSeconds ?: 0}"
        if (diag == null) {
            synchronized(trackIdCache) { trackIdCache[cacheKey] }?.let { return it }
        }

        val queries = matchingQueries(title, artist)
        for (q in queries) {
            val params = "query=${enc(q)}&limit=20&offset=0"
            val signedResp = signedJson(
                cfg,
                "qobuz",
                session,
                "GET",
                "/qbz/track/search?$params&app_id=${cfg.qobuzMetadataId}",
                null,
                diag = diag,
            )
            var hit = pickQobuzHit(signedResp, title, artist, expectedDurationSeconds)

            if (hit == null) {
                val publicUrl = "${cfg.qobuzApi}/track/search?$params"
                val pubResp = executeHttp(
                    "GET",
                    publicUrl,
                    null,
                    mapOf("User-Agent" to cfg.userAgent, "X-App-Id" to QOBUZ_WIDGET_APP_ID),
                )
                diag?.add("  GET qobuz public search ($q) -> HTTP ${pubResp?.code ?: "err"}")
                hit = pickQobuzHit(pubResp?.json, title, artist, expectedDurationSeconds)
            }

            if (hit != null) {
                synchronized(trackIdCache) { trackIdCache[cacheKey] = hit }
                return hit
            }
        }
        return null
    }

    private fun pickQobuzHit(
        json: JSONObject?,
        title: String,
        artist: String,
        expectedDurationSec: Int?,
    ): TrackCandidate? {
        val tracksObj = json?.opt("tracks")
        val arr: JSONArray = when (tracksObj) {
            is JSONArray -> tracksObj
            is JSONObject -> tracksObj.optJSONArray("items") ?: return null
            else -> return null
        }
        var best: TrackCandidate? = null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.has("streamable") && !item.optBoolean("streamable", true)) continue
            val id = item.optStr("id")
            if (id.isBlank()) continue
            val rawTitle = item.optStr("title")
            val versionedTitle = buildVersionedTitle(rawTitle, item.optStr("version"))
            val performerObj = item.optJSONObject("performer")
            val albumArtistObj = item.optJSONObject("album")?.optJSONObject("artist")
            val performerName = performerObj?.optStr("name").orEmpty()
            val albumArtistName = albumArtistObj?.optStr("name").orEmpty()
            val itemArtist = performerName.ifBlank { albumArtistName }
            val performersText = item.optStr("performers").ifBlank { null }
            val durSec = item.optInt("duration", 0)
            if (!matchesTrack(
                    foundRawTitle = rawTitle,
                    foundVersionedTitle = versionedTitle,
                    foundArtist = itemArtist,
                    foundAlbumArtist = albumArtistName,
                    foundPerformers = performersText,
                    foundDurationSec = durSec,
                    expectedTitle = title,
                    expectedArtist = artist,
                    expectedDurationSec = expectedDurationSec,
                )
            ) continue
            val bits = item.optInt("maximum_bit_depth", 0)
            val hires = if (item.has("hires_streamable")) item.optBoolean("hires_streamable", true) else null
            if (best == null || bits > best.maxBits) {
                best = TrackCandidate(id = id, hires = hires, maxBits = bits, durationSec = durSec)
            }
        }
        return best
    }

    private suspend fun fetchQobuzStream(
        cfg: MornyeConfig,
        session: MornyeSession,
        qobuzId: String,
        qualities: List<String>,
        preferredQuality: Int,
        expectedDurationSec: Int?,
        diag: MutableList<String>? = null,
    ): LosslessAudioStream? {
        val expectedDurationMs = expectedDurationSec?.takeIf { it > 0 }?.times(1000L)
        val trackUrl = "https://open.qobuz.com/track/$qobuzId"
        for ((index, q) in qualities.withIndex()) {
            val ticketId = mintTicket(cfg, "qobuz", session, "qbz", trackUrl, diag = diag) ?: return null
            val payload = JSONObject()
                .put("quality", q)
                .put("upload_to_r2", false)
                .put("id", qobuzId)
                .put("type", "track")
                .put("url", trackUrl)
            val o = signedJson(
                cfg,
                "qobuz",
                session,
                "POST",
                "/dl/qbz",
                payload,
                mapOf("X-Zarz-Ticket" to ticketId),
                diag = diag,
            ) ?: continue
            if (!o.optBoolean("success", true) || o.optStr("error").isNotBlank()) {
                val err = o.optStr("error").ifBlank { "rejected" }
                lastHttpError = "Mornye qobuz error: $err"
                diag?.add("  /dl/qbz [$q] rejected: $err")
                continue
            }
            val data = o.optJSONObject("data") ?: JSONObject()
            if (isPreview(o, expectedDurationMs) || isPreview(data, expectedDurationMs)) {
                diag?.add("  /dl/qbz [$q] returned preview sample; skipping")
                continue
            }
            val url = sequenceOf(
                o.optStr("download_url"), o.optStr("url"), o.optStr("link"),
                data.optStr("download_url"), data.optStr("url"), data.optStr("link"),
            ).firstOrNull { it.startsWith("http") } ?: continue

            val rawBits = o.optInt("bit_depth", data.optInt("bit_depth", 0))
            val bits = if (rawBits in 8..32) rawBits else if (q == "cd") 16 else 24
            val rawRate = sequenceOf(
                o.optDouble("sampling_rate", 0.0),
                data.optDouble("sampling_rate", 0.0),
                o.optDouble("sample_rate", 0.0),
                data.optDouble("sample_rate", 0.0),
            ).firstOrNull { it > 0.0 } ?: 44.1
            val rateKhz = if (rawRate > 1000.0) rawRate / 1000.0 else rawRate
            val formatId = when {
                bits > 16 && rateKhz > 96.0 -> LosslessMusicApi.QUALITY_MAX_HI_RES
                bits > 16 || rateKhz > 48.0 -> LosslessMusicApi.QUALITY_HI_RES_96
                else -> LosslessMusicApi.QUALITY_CD_LOSSLESS
            }
            // If user capped playback at 24/96 and a lower tier remains, step down so StreamingQualityPolicy accepts it.
            if (preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96 &&
                formatId == LosslessMusicApi.QUALITY_MAX_HI_RES &&
                index < qualities.lastIndex
            ) {
                diag?.add("  /dl/qbz [$q] returned ${bits}bit/${rateKhz}kHz (>96kHz cap); stepping down")
                continue
            }
            val durationSec = o.optInt("duration", data.optInt("duration", expectedDurationSec ?: 0))
            Log.i(TAG, "Mornye Qobuz resolved id=$qobuzId ($bits-bit/${rateKhz}kHz)")
            return LosslessAudioStream(
                url = url,
                mimeType = "audio/flac",
                bitDepth = bits,
                samplingRate = rateKhz,
                formatId = formatId,
                trackId = qobuzId.toLongOrNull() ?: 0L,
                durationSeconds = durationSec,
                sourceName = "Mornye (Qobuz)",
            )
        }
        return null
    }

    // ── Tidal OAuth2 Search & Stream ─────────────────────────────────────────

    private suspend fun getTidalAccessToken(cfg: MornyeConfig, forceRefresh: Boolean = false): String? =
        tidalTokenMutex.withLock {
            val now = System.currentTimeMillis()
            if (!forceRefresh && tidalAccessToken.isNotBlank() && now < tidalTokenExpiresAtMs) {
                return@withLock tidalAccessToken
            }
            val formBody = "client_id=$TIDAL_CLIENT_ID&client_secret=${enc(TIDAL_CLIENT_KEY)}&grant_type=client_credentials"
            val resp = executeHttp(
                method = "POST",
                url = "https://auth.tidal.com/v1/oauth2/token",
                body = formBody,
                headers = mapOf("User-Agent" to cfg.userAgent),
                contentType = "application/x-www-form-urlencoded",
            )
            val tok = resp?.json?.optStr("access_token").orEmpty()
            if (tok.isBlank()) {
                lastHttpError = "Tidal OAuth failed (HTTP ${resp?.code ?: 0})"
                return@withLock null
            }
            val lifetimeSec = resp?.json?.optInt("expires_in", 3600) ?: 3600
            tidalAccessToken = tok
            tidalTokenExpiresAtMs = now + ((lifetimeSec - 60).coerceAtLeast(60) * 1000L)
            tok
        }

    private suspend fun findTidalTrack(
        cfg: MornyeConfig,
        title: String,
        artist: String,
        expectedDurationSeconds: Int?,
        diag: MutableList<String>? = null,
    ): TrackCandidate? {
        val cacheKey = "t|${matchingFold(title)}|${matchingFold(artist)}|${expectedDurationSeconds ?: 0}"
        if (diag == null) {
            synchronized(trackIdCache) { trackIdCache[cacheKey] }?.let { return it }
        }

        var token = getTidalAccessToken(cfg) ?: run {
            diag?.add("  Tidal OAuth token fetch failed")
            return null
        }
        val queries = matchingQueries(title, artist)
        for (q in queries) {
            val url = "${cfg.tidalApi}/search/tracks?query=${enc(q)}&limit=10&offset=0&countryCode=US&locale=en_US&deviceType=BROWSER"
            var resp = executeHttp(
                "GET",
                url,
                null,
                mapOf("User-Agent" to cfg.userAgent, "Authorization" to "Bearer $token"),
            )
            if (resp?.code == 401) {
                token = getTidalAccessToken(cfg, forceRefresh = true) ?: return null
                resp = executeHttp(
                    "GET",
                    url,
                    null,
                    mapOf("User-Agent" to cfg.userAgent, "Authorization" to "Bearer $token"),
                )
            }
            diag?.add("  GET tidal search ($q) -> HTTP ${resp?.code ?: "err"}")
            val items = resp?.json?.optJSONArray("items") ?: continue
            var best: TrackCandidate? = null
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.has("streamReady") && !item.optBoolean("streamReady", true)) continue
                val id = item.optStr("id")
                if (id.isBlank()) continue
                val rawTitle = item.optStr("title")
                val versionedTitle = buildVersionedTitle(rawTitle, item.optStr("version"))
                val itemArtist = extractTidalArtist(item)
                val albumArtist = item.optJSONObject("album")?.optJSONObject("artist")?.optStr("name").orEmpty()
                val durSec = item.optInt("duration", 0)
                if (!matchesTrack(
                        foundRawTitle = rawTitle,
                        foundVersionedTitle = versionedTitle,
                        foundArtist = itemArtist,
                        foundAlbumArtist = albumArtist,
                        foundPerformers = null,
                        foundDurationSec = durSec,
                        expectedTitle = title,
                        expectedArtist = artist,
                        expectedDurationSec = expectedDurationSeconds,
                    )
                ) continue
                val quality = item.optStr("audioQuality")
                val tags = item.optJSONObject("mediaMetadata")?.optJSONArray("tags")
                var hasHiResTag = false
                if (tags != null) {
                    for (t in 0 until tags.length()) {
                        if (tags.optString(t).equals("HIRES_LOSSLESS", ignoreCase = true)) hasHiResTag = true
                    }
                }
                val isHiRes = quality.equals("HI_RES_LOSSLESS", ignoreCase = true) || hasHiResTag
                val cand = TrackCandidate(
                    id = id,
                    hires = if (isHiRes) true else if (quality.isNotBlank()) false else null,
                    maxBits = if (isHiRes) 24 else 16,
                    durationSec = durSec,
                )
                if (best == null || (cand.hires == true && best.hires != true)) best = cand
            }
            if (best != null) {
                synchronized(trackIdCache) { trackIdCache[cacheKey] = best }
                return best
            }
        }
        return null
    }

    private suspend fun fetchTidalStream(
        cfg: MornyeConfig,
        session: MornyeSession,
        tidalId: String,
        qualities: List<String>,
        preferredQuality: Int,
        expectedDurationSec: Int?,
        diag: MutableList<String>? = null,
    ): LosslessAudioStream? {
        val expectedMs = expectedDurationSec?.takeIf { it > 0 }?.times(1000L)
        for ((index, q) in qualities.withIndex()) {
            val ticketId = mintTicket(cfg, "tidal", session, "tid", tidalId, diag = diag) ?: return null
            val payload = JSONObject().put("id", tidalId).put("quality", q)
            val o = signedJson(
                cfg,
                "tidal",
                session,
                "POST",
                "/dl/tid",
                payload,
                mapOf("X-Zarz-Ticket" to ticketId),
                diag = diag,
            ) ?: continue
            if (!o.optBoolean("success", true) || o.optStr("error").isNotBlank()) {
                val err = o.optStr("error").ifBlank { "rejected" }
                lastHttpError = "Mornye tidal error: $err"
                diag?.add("  /dl/tid [$q] rejected: $err")
                continue
            }
            val data = o.optJSONObject("data") ?: o
            if (isPreview(data, expectedMs)) {
                diag?.add("  /dl/tid [$q] returned preview sample; skipping")
                continue
            }

            val rawRate = data.optDouble("sampleRate", o.optDouble("sampleRate", 0.0))
            val rateKhz = when {
                rawRate > 1000.0 -> rawRate / 1000.0
                rawRate > 0.0 -> rawRate
                else -> 44.1
            }
            val rawBits = data.optInt("bitDepth", o.optInt("bitDepth", 0))
            val audioQuality = data.optStr("audioQuality").ifBlank { o.optStr("audioQuality") }.uppercase(Locale.ROOT)
            val isLossy = q == "HIGH" || q == "LOW" || audioQuality == "HIGH" || audioQuality == "LOW"
            val bits = when {
                isLossy -> 0
                rawBits in 8..32 -> rawBits
                audioQuality == "HI_RES_LOSSLESS" -> 24
                else -> 16
            }
            val formatId = when {
                q == "LOW" -> LosslessMusicApi.QUALITY_DATA_SAVER
                isLossy -> LosslessMusicApi.QUALITY_MP3_320
                bits > 16 && rateKhz > 96.0 -> LosslessMusicApi.QUALITY_MAX_HI_RES
                bits > 16 || rateKhz > 48.0 -> LosslessMusicApi.QUALITY_HI_RES_96
                else -> LosslessMusicApi.QUALITY_CD_LOSSLESS
            }
            val durationSec = data.optInt("duration", expectedDurationSec ?: 0)

            val manifestB64 = data.optStr("manifest")
            if (manifestB64.isNotBlank()) {
                val decoded = runCatching {
                    String(Base64.decode(manifestB64, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrDefault("")
                if (Regex("""<(?:[\w.-]+:)?MPD(?:\s|>)""", RegexOption.IGNORE_CASE).containsMatchIn(decoded)) {
                    if (Regex("""ContentProtection""", RegexOption.IGNORE_CASE).containsMatchIn(decoded)) {
                        diag?.add("  /dl/tid [$q] MPD has ContentProtection; skipping")
                        continue
                    }
                    val dataUrl = "data:application/dash+xml;base64,${manifestB64.replace("\n", "").replace("\r", "")}"
                    val mRate = LosslessMusicApi.manifestSampleRateOf(dataUrl)?.let { it / 1000.0 } ?: rateKhz
                    val mBits = LosslessMusicApi.manifestBitDepthOf(dataUrl) ?: bits
                    val mFormatId = when {
                        isLossy -> formatId
                        mBits > 16 && mRate > 96.0 -> LosslessMusicApi.QUALITY_MAX_HI_RES
                        mBits > 16 || mRate > 48.0 -> LosslessMusicApi.QUALITY_HI_RES_96
                        else -> LosslessMusicApi.QUALITY_CD_LOSSLESS
                    }
                    if (preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96 &&
                        mFormatId == LosslessMusicApi.QUALITY_MAX_HI_RES &&
                        index < qualities.lastIndex
                    ) {
                        diag?.add("  /dl/tid [$q] DASH ${mBits}bit/${mRate}kHz (>96kHz cap); stepping down")
                        continue
                    }
                    Log.i(TAG, "Mornye Tidal DASH resolved id=$tidalId ($mBits-bit/${mRate}kHz)")
                    return LosslessAudioStream(
                        url = dataUrl,
                        mimeType = "application/dash+xml",
                        bitDepth = mBits,
                        samplingRate = mRate,
                        formatId = mFormatId,
                        trackId = tidalId.toLongOrNull() ?: 0L,
                        durationSeconds = durationSec,
                        sourceName = "Mornye (Tidal)",
                    )
                }
                val bts = runCatching { JSONObject(decoded) }.getOrNull()
                val urls = bts?.optJSONArray("urls")
                val directUrl = urls?.optString(0)?.takeIf { it.startsWith("http") }
                if (directUrl != null && urls.length() == 1) {
                    if (preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96 &&
                        formatId == LosslessMusicApi.QUALITY_MAX_HI_RES &&
                        index < qualities.lastIndex
                    ) {
                        diag?.add("  /dl/tid [$q] BTS ${bits}bit/${rateKhz}kHz (>96kHz cap); stepping down")
                        continue
                    }
                    val mime = bts.optStr("mimeType").lowercase(Locale.ROOT)
                        .ifBlank { if (isLossy) "audio/mp4" else "audio/flac" }
                    Log.i(TAG, "Mornye Tidal BTS resolved id=$tidalId ($bits-bit/${rateKhz}kHz)")
                    return LosslessAudioStream(
                        url = directUrl,
                        mimeType = mime,
                        bitDepth = bits,
                        samplingRate = rateKhz,
                        formatId = formatId,
                        trackId = tidalId.toLongOrNull() ?: 0L,
                        durationSeconds = durationSec,
                        sourceName = "Mornye (Tidal)",
                    )
                }
            }

            val directUrl = data.optStr("url").takeIf { it.startsWith("http") }
            if (directUrl != null) {
                if (preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96 &&
                    formatId == LosslessMusicApi.QUALITY_MAX_HI_RES &&
                    index < qualities.lastIndex
                ) {
                    diag?.add("  /dl/tid [$q] direct ${bits}bit/${rateKhz}kHz (>96kHz cap); stepping down")
                    continue
                }
                return LosslessAudioStream(
                    url = directUrl,
                    mimeType = if (isLossy) "audio/mp4" else "audio/flac",
                    bitDepth = bits,
                    samplingRate = rateKhz,
                    formatId = formatId,
                    trackId = tidalId.toLongOrNull() ?: 0L,
                    durationSeconds = durationSec,
                    sourceName = "Mornye (Tidal)",
                )
            }
        }
        return null
    }

    // ── Deezer Search & Stream (via mornye-download-integration /dl/dzr) ────

    private suspend fun findDeezerTrack(
        cfg: MornyeConfig,
        title: String,
        artist: String,
        expectedDurationSeconds: Int?,
        diag: MutableList<String>? = null,
    ): TrackCandidate? {
        val cacheKey = "d|${matchingFold(title)}|${matchingFold(artist)}|${expectedDurationSeconds ?: 0}"
        if (diag == null) {
            synchronized(trackIdCache) { trackIdCache[cacheKey] }?.let { return it }
        }

        val queries = matchingQueries(title, artist)
        for (q in queries) {
            val url = "${cfg.deezerApi.trimEnd('/')}/search/track?q=${enc(q)}&limit=15"
            val resp = executeHttp("GET", url, null, mapOf("User-Agent" to cfg.userAgent))
            diag?.add("  GET deezer search ($q) -> HTTP ${resp?.code ?: "err"}")
            val items = resp?.json?.optJSONArray("data") ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (!item.optBoolean("readable", true)) continue
                val id = item.optStr("id")
                if (id.isBlank()) continue
                val rawTitle = item.optStr("title")
                val itemArtist = item.optJSONObject("artist")?.optStr("name").orEmpty()
                val durSec = item.optInt("duration", 0)
                if (!matchesTrack(
                        foundRawTitle = rawTitle,
                        foundVersionedTitle = rawTitle,
                        foundArtist = itemArtist,
                        foundAlbumArtist = itemArtist,
                        foundPerformers = null,
                        foundDurationSec = durSec,
                        expectedTitle = title,
                        expectedArtist = artist,
                        expectedDurationSec = expectedDurationSeconds,
                    )
                ) continue
                val cand = TrackCandidate(id = id, hires = false, maxBits = 16, durationSec = durSec)
                synchronized(trackIdCache) { trackIdCache[cacheKey] = cand }
                return cand
            }
        }
        return null
    }

    private suspend fun fetchDeezerStream(
        cfg: MornyeConfig,
        session: MornyeSession,
        deezerId: String,
        expectedDurationSec: Int?,
        diag: MutableList<String>? = null,
    ): LosslessAudioStream? {
        val trackUrl = "https://www.deezer.com/track/$deezerId"
        val ticketId = mintTicket(cfg, "deezer", session, "dzr", trackUrl, diag = diag) ?: return null
        val payload = JSONObject()
            .put("id", deezerId)
            .put("type", "track")
            .put("platform", "deezer")
            .put("url", trackUrl)
        val o = signedJson(
            cfg = cfg,
            kind = "deezer",
            session = session,
            method = "POST",
            path = "/dl/dzr",
            payload = payload,
            extraHeaders = mapOf("X-Zarz-Ticket" to ticketId),
            diag = diag,
        ) ?: return null

        if (!o.optBoolean("success", false)) {
            val err = o.optStr("error").ifBlank { "rejected" }
            lastHttpError = "Mornye deezer error: $err"
            diag?.add("  /dl/dzr rejected: $err")
            return null
        }

        val expectedMs = expectedDurationSec?.takeIf { it > 0 }?.times(1000L)
        if (isPreview(o, expectedMs)) {
            diag?.add("  /dl/dzr returned preview sample; skipping")
            return null
        }

        val format = o.optStr("deezer_format").lowercase(Locale.ROOT)
        if (format.isNotBlank() && format != "flac") {
            diag?.add("  /dl/dzr returned non-FLAC format ($format); skipping")
            return null
        }

        fun isTruthy(key: String): Boolean {
            val raw = o.opt(key)?.toString()?.trim()?.lowercase(Locale.ROOT) ?: return false
            return raw == "true" || raw == "1"
        }
        fun isFalsy(key: String): Boolean {
            val raw = o.opt(key)?.toString()?.trim()?.lowercase(Locale.ROOT) ?: return false
            return raw == "false" || raw == "0"
        }

        val encrypted = isTruthy("requires_client_decryption") ||
            isTruthy("deezer_encrypted") ||
            isFalsy("direct_downloadable")
        if (!encrypted && !isTruthy("direct_downloadable") && !isFalsy("requires_client_decryption")) {
            diag?.add("  /dl/dzr returned ambiguous encryption flags; skipping")
            return null
        }

        val cdnUrl = if (!encrypted && isTruthy("direct_downloadable")) {
            o.optStr("direct_download_url").ifBlank { o.optStr("download_url") }
        } else {
            o.optStr("download_url").ifBlank { o.optStr("direct_download_url") }
        }
        if (!cdnUrl.startsWith("https://", ignoreCase = true)) {
            diag?.add("  /dl/dzr missing https URL; skipping")
            return null
        }

        val finalUrl = if (encrypted) {
            val mediaId = deezerMediaId(o, cdnUrl, deezerId)
            val key = deriveDeezerBlowfishKey(mediaId)
            hybridMediaServer.deezerUrlFor(cdnUrl, key, "dzr_$deezerId") ?: run {
                diag?.add("  /dl/dzr loopback decryption proxy failed")
                return null
            }
        } else {
            cdnUrl
        }

        val durationSec = o.optInt("duration", expectedDurationSec ?: 0)
        Log.i(TAG, "Mornye Deezer resolved id=$deezerId (encrypted=$encrypted)")
        return LosslessAudioStream(
            url = finalUrl,
            mimeType = "audio/flac",
            bitDepth = 16,
            samplingRate = 44.1,
            formatId = LosslessMusicApi.QUALITY_CD_LOSSLESS,
            trackId = deezerId.toLongOrNull() ?: 0L,
            durationSeconds = durationSec,
            sourceName = "Mornye (Deezer)",
        )
    }

    private fun deezerMediaId(descriptor: JSONObject, url: String, fallback: String): String {
        val stated = descriptor.optStr("deezer_track_id")
        if (stated.matches(Regex("""^[1-9]\d*$"""))) return stated
        val match = Regex("""/media/(?:\d+/){1,6}(\d{3,})/[0-9a-f]{16,}\.[a-z0-9]+(?:[?#]|$)""", RegexOption.IGNORE_CASE)
            .find(url)
        return match?.groupValues?.get(1) ?: fallback
    }

    private fun deriveDeezerBlowfishKey(mediaId: String): ByteArray {
        val digest = md5Hex(mediaId)
        val secret = "g4el58wc0zvf9na1"
        return ByteArray(16) { i ->
            (digest[i].code xor digest[i + 16].code xor secret[i].code).toByte()
        }
    }

    // ── Matching & HTTP Helpers ──────────────────────────────────────────────

    private fun extractTidalArtist(item: JSONObject): String {
        val artists = item.optJSONArray("artists")
        if (artists != null && artists.length() > 0) {
            return (0 until artists.length())
                .mapNotNull { artists.optJSONObject(it)?.optStr("name")?.takeIf { n -> n.isNotBlank() } }
                .joinToString(", ")
        }
        return item.optJSONObject("artist")?.optStr("name").orEmpty()
    }

    private fun buildVersionedTitle(title: String, version: String): String {
        if (version.isBlank()) return title
        val suffix = Regex("""(?:\(([^()]*)\)|\[([^\[\]]*)]|\s[-–—]\s(.+))\s*$""").find(title)
        val existing = suffix?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        return if (existing != null && matchingFold(existing) == matchingFold(version)) {
            title
        } else {
            "$title ($version)"
        }
    }

    private fun matchesTrack(
        foundRawTitle: String,
        foundVersionedTitle: String,
        foundArtist: String,
        foundAlbumArtist: String,
        foundPerformers: String?,
        foundDurationSec: Int,
        expectedTitle: String,
        expectedArtist: String,
        expectedDurationSec: Int?,
    ): Boolean {
        val expectedParsed = LosslessMusicApi.parseTitle(expectedTitle, expectedArtist)
        val wantBase = LosslessMusicApi.normalizeText(
            LosslessMusicApi.cleanForSearch(expectedParsed.core.ifBlank { expectedTitle }),
        )
        val wantStripped = matchingTitle(expectedTitle)
        if (wantBase.isBlank() && wantStripped.isBlank()) return false

        val rawParsed = LosslessMusicApi.parseTitle(foundRawTitle, foundArtist)
        val verParsed = LosslessMusicApi.parseTitle(foundVersionedTitle, foundArtist)
        val candTitles = setOf(
            LosslessMusicApi.normalizeText(LosslessMusicApi.cleanForSearch(rawParsed.core.ifBlank { foundRawTitle })),
            LosslessMusicApi.normalizeText(LosslessMusicApi.cleanForSearch(verParsed.core.ifBlank { foundVersionedTitle })),
            matchingTitle(foundRawTitle),
            matchingTitle(foundVersionedTitle),
        ).filter { it.isNotBlank() }

        val titleMatches = (wantBase.isNotBlank() && wantBase in candTitles) ||
            (wantStripped.isNotBlank() && wantStripped in candTitles)
        if (!titleMatches) return false

        val blockedVariant = listOf("karaoke", "instrumental", "live", "remix", "acoustic", "slowed", "sped up", "tribute")
        val wantFoldFull = matchingFold(expectedTitle)
        val foundFoldFull = matchingFold(foundVersionedTitle)
        for (kw in blockedVariant) {
            val foundHas = Regex("""\b${Regex.escape(kw)}\b""").containsMatchIn(foundFoldFull)
            val wantHas = Regex("""\b${Regex.escape(kw)}\b""").containsMatchIn(wantFoldFull)
            if (foundHas && !wantHas) return false
        }

        val artistMatches = (expectedArtist.isNotBlank() &&
            LosslessMusicApi.isVerifiedArtistMatch(expectedArtist, foundArtist, foundAlbumArtist, foundPerformers)) ||
            matchingArtists(expectedArtist, foundArtist)
        if (!artistMatches) return false

        if (expectedDurationSec != null && expectedDurationSec > 0 && foundDurationSec > 0) {
            if (expectedDurationSec > 45 && foundDurationSec <= 35) return false
            if (abs(expectedDurationSec - foundDurationSec) > 45) return false
        }
        return true
    }

    private fun stripAnnotations(value: String): String = LosslessMusicApi.cleanForSearch(value)

    private fun matchingFold(value: String): String {
        val nfd = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("""[\u0300-\u036f]"""), "")
        return nfd.lowercase(Locale.ROOT)
            .replace("æ", "ae").replace("œ", "oe").replace("ø", "o")
            .replace("ß", "ss").replace("ł", "l").replace("đ", "d")
            .replace("ð", "d").replace("þ", "th").replace("ı", "i")
            .replace(Regex("""[’'`´]"""), "")
            .replace(Regex("""[^a-z0-9\u00c0-\uffff]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun matchingTitle(value: String): String = matchingFold(stripAnnotations(value))

    private fun cleanArtist(value: String): String =
        value.replace(Regex("""\s*-\s*topic\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\bvevo\b""", RegexOption.IGNORE_CASE), "")
            .trim()

    private fun matchingArtistParts(value: String): List<String> =
        cleanArtist(value)
            .split(Regex("""\s*(?:[,;&•·]|\s+(?:feat\.?|ft\.?|featuring|with|and|x)\s+)\s*""", RegexOption.IGNORE_CASE))
            .map(::matchingFold)
            .filter { it.isNotBlank() }

    private fun matchingArtists(expected: String, found: String): Boolean {
        val a = matchingFold(cleanArtist(expected))
        val b = matchingFold(cleanArtist(found))
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        val req = matchingArtistParts(expected)
        val act = matchingArtistParts(found)
        if (req.any { it in act }) return true
        val primary = req.firstOrNull() ?: return false
        return primary.length >= 3 && act.any { it.contains(primary) || primary.contains(it) }
    }

    private fun matchingQueries(title: String, artist: String): List<String> {
        val raw = title.trim()
        if (raw.isBlank()) return emptyList()
        val parsed = LosslessMusicApi.parseTitle(raw, artist)
        val cleanBase = LosslessMusicApi.cleanForSearch(parsed.core.ifBlank { raw }).ifBlank { raw }
        val cleanFull = LosslessMusicApi.cleanForSearch(raw).ifBlank { raw }
        val main = cleanArtist(
            artist.split(Regex("""\s*(?:[,;&]|\s+(?:feat\.?|ft\.?|featuring)\s+)\s*""", RegexOption.IGNORE_CASE))
                .firstOrNull().orEmpty(),
        )
        return buildList {
            if (main.isNotBlank()) add("$cleanBase $main")
            if (cleanFull != cleanBase && main.isNotBlank()) add("$cleanFull $main")
            add(cleanBase)
            if (cleanFull != cleanBase) add(cleanFull)
            if (raw != cleanFull && raw != cleanBase) add(raw)
        }.map { it.replace(Regex("""\s+"""), " ").trim() }.filter { it.isNotBlank() }.distinct()
    }

    private fun isPreview(data: JSONObject, wantMs: Long?): Boolean {
        if (data.optStr("assetPresentation").equals("PREVIEW", ignoreCase = true)) return true
        if (data.optBoolean("sample", false)) return true
        val sec = data.optInt("duration", 0)
        return sec in 1..31 && (wantMs ?: 0L) > 60_000L
    }

    private data class HttpResp(val code: Int, val text: String, val json: JSONObject?)

    private fun executeHttp(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
        contentType: String = "application/json; charset=utf-8",
    ): HttpResp? = runCatching {
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
        if (url.contains("zarz.moe", ignoreCase = true)) {
            builder.cacheControl(CacheControl.FORCE_NETWORK)
        }
        headers.forEach { (k, v) -> builder.header(k, v) }
        val reqBody = body?.toRequestBody(contentType.toMediaType())
        when (method.uppercase(Locale.ROOT)) {
            "POST" -> builder.post(reqBody ?: "".toRequestBody(contentType.toMediaType()))
            else -> builder.get()
        }
        httpClient.newCall(builder.build()).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            val json = runCatching { if (txt.isNotBlank()) JSONObject(txt) else null }.getOrNull()
            HttpResp(resp.code, txt, json)
        }
    }.onFailure {
        Log.w(TAG, "HTTP $method $url failed: ${it.message}")
    }.getOrNull()

    companion object {
        private const val TAG = "MornyeProvider"
        private const val QOBUZ_WIDGET_APP_ID = "735532640"
        private const val TIDAL_CLIENT_ID = "txNoH4kkV41MfH25"
        private const val TIDAL_CLIENT_KEY = "dQjy0MinCEvxi1O4UmxvxWnDjt4cgHBPw8ll6nYBk98="
        private val secureRandom = SecureRandom()

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        fun randomHex(bytes: Int): String {
            val buf = ByteArray(bytes)
            secureRandom.nextBytes(buf)
            return buf.joinToString("") { "%02x".format(it) }
        }

        fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun md5Hex(input: String): String =
            MessageDigest.getInstance("MD5")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun hmacSha256Raw(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        fun b64UrlNoPad(bytes: ByteArray): String =
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        fun formatUtcIso(epochMs: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(epochMs))

        fun parseIsoMs(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            val normalized = raw.trim()
                .replace(Regex("""(\.\d{3})\d+(Z|[+-]\d{2}:?\d{2})$"""), "$1$2")
                .replace(Regex("""[+-]00:?00$"""), "Z")
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXX",
                "yyyy-MM-dd'T'HH:mm:ssXX",
            )
            for (pattern in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(normalized)?.time
                }.getOrNull()
                if (parsed != null) return parsed
            }
            return 0L
        }

        fun signHeaders(
            cfg: MornyeConfig,
            kind: String,
            session: MornyeSession,
            method: String,
            path: String,
            body: String?,
        ): Map<String, String> {
            val now = System.currentTimeMillis()
            val ts = formatUtcIso(now)
            val nonce = randomHex(12)
            val hash = sha256Hex(body ?: "")
            val win = (now / 1000L) / cfg.windowSeconds
            val rolling = b64UrlNoPad(
                hmacSha256Raw(
                    session.secret.toByteArray(Charsets.UTF_8),
                    "$win:${session.id}".toByteArray(Charsets.UTF_8),
                )
            )
            val basePath = cfg.zarzBase.replace(Regex("""^https?://[^/]+"""), "").trimEnd('/')
            val cleanPath = path.substringBefore('?').substringBefore('#')
            val signedPath = "$basePath$cleanPath"
            val appVer = cfg.appVersionOf(kind)
            val signing = listOf(
                cfg.scheme,
                method.uppercase(Locale.ROOT),
                signedPath,
                "",
                hash,
                ts,
                nonce,
                session.id,
                appVer,
                cfg.platform,
            ).joinToString("\n")
            val signature = b64UrlNoPad(
                hmacSha256Raw(
                    rolling.toByteArray(Charsets.UTF_8),
                    signing.toByteArray(Charsets.UTF_8),
                )
            )
            return buildMap {
                put("${cfg.prefix}Session", session.id)
                put("${cfg.prefix}Timestamp", ts)
                put("${cfg.prefix}Nonce", nonce)
                put("${cfg.prefix}Body-SHA256", hash)
                put("${cfg.prefix}Signature", signature)
                put("${cfg.prefix}App-Version", appVer)
                put("${cfg.prefix}Platform", cfg.platform)
                put("User-Agent", cfg.userAgent)
                if (body != null) put("Content-Type", "application/json")
            }
        }

        fun getOrCreateInstallId(context: Context, kind: String): String {
            val prefs = context.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE)
            val key = "install_id_$kind"
            return prefs.getString(key, null)?.takeIf { it.isNotBlank() }
                ?: randomHex(16).also { prefs.edit().putString(key, it).apply() }
        }

        fun getSavedSession(context: Context, kind: String): MornyeSession? {
            val prefs = context.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE)
            val id = prefs.getString("sess_id_$kind", null)?.takeIf { it.isNotBlank() } ?: return null
            val secret = prefs.getString("sess_secret_$kind", null)?.takeIf { it.isNotBlank() } ?: return null
            val exp = prefs.getString("sess_exp_$kind", "").orEmpty()
            val installId = prefs.getString("sess_install_$kind", null) ?: getOrCreateInstallId(context, kind)
            return MornyeSession(id = id, secret = secret, expiresAt = exp, installId = installId)
        }

        fun saveSessionFromJson(
            context: Context,
            kind: String,
            o: JSONObject,
            installId: String,
            keepMissing: Boolean,
        ): Boolean {
            val prefs = context.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE)
            val id = o.optStr("session_id").ifBlank { o.optStr("sessionId") }
            val secret = o.optStr("session_secret").ifBlank { o.optStr("sessionSecret") }
            val exp = o.optStr("expires_at").ifBlank { o.optStr("expiresAt") }
            if (id.isBlank() || secret.isBlank()) {
                if (keepMissing && exp.isNotBlank() && getSavedSession(context, kind) != null) {
                    prefs.edit().putString("sess_exp_$kind", exp).apply()
                    return true
                }
                return false
            }
            prefs.edit()
                .putString("sess_id_$kind", id)
                .putString("sess_secret_$kind", secret)
                .putString("sess_exp_$kind", exp)
                .putString("sess_install_$kind", installId)
                .remove("pending_state_$kind")
                .remove("challenge_opened_at_$kind")
                .apply()
            return true
        }

        fun clearSession(context: Context, kind: String) {
            context.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove("sess_id_$kind")
                .remove("sess_secret_$kind")
                .remove("sess_exp_$kind")
                .apply()
        }

        fun JSONObject.optStr(key: String): String =
            if (isNull(key)) "" else optString(key, "").trim()
    }
}
