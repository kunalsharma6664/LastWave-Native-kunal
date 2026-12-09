package com.lastwave.app.data.lossless.mornye

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import com.lastwave.app.data.lossless.LosslessAudioStream
import com.lastwave.app.data.lossless.LosslessMusicApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
)

private data class SessionAttempt(
    val session: MornyeSession?,
    val openedBrowser: Boolean,
)

@Singleton
class MornyeProvider @Inject constructor(
    @ApplicationContext private val appContext: Context,
    okHttpClient: OkHttpClient,
    private val configSync: MornyeConfigSync,
) {
    // Matches Laya's 30s broker timeout so slow ticket + download calls don't abort early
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
    private var healthFetchedAtMs = 0L
    @Volatile
    private var healthMap: Map<String, Boolean> = emptyMap()
    @Volatile
    private var healthReached = false
    @Volatile
    private var lastHttpError: String? = null
    @Volatile
    private var lastDebugToastMs = 0L

    private val prefs get() = appContext.getSharedPreferences(MornyeConfigSync.PREFS_NAME, Context.MODE_PRIVATE)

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
        var authAllowed = allowInteractiveAuth
        var anyConnected = false

        val wantsHiRes = preferredQuality == LosslessMusicApi.QUALITY_MAX_HI_RES ||
            preferredQuality == LosslessMusicApi.QUALITY_HI_RES_96
        val wantsLossy = preferredQuality == LosslessMusicApi.QUALITY_MP3_320 ||
            preferredQuality == LosslessMusicApi.QUALITY_DATA_SAVER

        if (wantsLossy) {
            val tAttempt = ensureSession(cfg, "tidal", authAllowed)
            val tidalSession = tAttempt.session ?: return@withContext null
            val ti = findTidalTrack(cfg, title, artist, expectedDurationSeconds) ?: return@withContext null
            val q = if (preferredQuality == LosslessMusicApi.QUALITY_DATA_SAVER) "LOW" else "HIGH"
            return@withContext fetchTidalStream(cfg, tidalSession, ti.id, listOf(q), expectedDurationSeconds)
        }

        val durationMs = expectedDurationSeconds?.takeIf { it > 0 }?.times(1000L)

        // 1. Qobuz (Laya-style: signed catalogue first, hi-res-max automatically returns 24-bit or 16-bit FLAC)
        if (isServiceUp(cfg, "qobuz")) {
            val qAttempt = ensureSession(cfg, "qobuz", authAllowed)
            if (qAttempt.openedBrowser) authAllowed = false
            val qSession = qAttempt.session
            if (qSession != null) {
                anyConnected = true
                val qTrack = findQobuzTrack(cfg, qSession, title, artist, expectedDurationSeconds)
                if (qTrack != null) {
                    val qualities = if (wantsHiRes) listOf("hi-res-max", "cd") else listOf("cd")
                    fetchQobuzStream(cfg, qSession, qTrack.id, qualities, durationMs)?.let {
                        return@withContext it
                    }
                }
            }
        }

        // 2. Tidal fallback (OAuth2 client_credentials search + Zarz /dl/tid)
        if (isServiceUp(cfg, "tidal")) {
            val tAttempt = ensureSession(cfg, "tidal", authAllowed)
            if (tAttempt.openedBrowser) authAllowed = false
            val tSession = tAttempt.session
            if (tSession != null) {
                anyConnected = true
                val tTrack = findTidalTrack(cfg, title, artist, expectedDurationSeconds)
                if (tTrack != null) {
                    val tiers = if (wantsHiRes && tTrack.hires != false) {
                        listOf("HI_RES_LOSSLESS", "LOSSLESS")
                    } else {
                        listOf("LOSSLESS")
                    }
                    fetchTidalStream(cfg, tSession, tTrack.id, tiers, expectedDurationSeconds)?.let {
                        return@withContext it
                    }
                }
            }
        }

        if (anyConnected) {
            debugToast(lastHttpError ?: "Mornye: no match for '$title'")
        }
        null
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
                    val qSession = getSavedSession(appContext, "qobuz")
                    if (qSession != null && isServiceUp(cfg, "qobuz")) {
                        findQobuzTrack(cfg, qSession, title, artist, expectedDurationSeconds)
                    }
                }
            }
            val tJob = async {
                runCatching {
                    if (getSavedSession(appContext, "tidal") != null && isServiceUp(cfg, "tidal")) {
                        findTidalTrack(cfg, title, artist, expectedDurationSeconds)
                    }
                }
            }
            qJob.await()
            tJob.await()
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

    // ── Session Management & Bootstrap ───────────────────────────────────────

    private suspend fun ensureSession(
        cfg: MornyeConfig,
        kind: String,
        allowInteractiveAuth: Boolean,
    ): SessionAttempt {
        val existing = getSavedSession(appContext, kind)
        if (existing != null) {
            val expMs = parseIsoMs(existing.expiresAt)
            if (expMs == 0L || expMs > System.currentTimeMillis()) {
                if (expMs > 0L && expMs - System.currentTimeMillis() < cfg.refreshAheadMs) {
                    refreshSessionIfPossible(cfg, kind, existing)
                }
                return SessionAttempt(getSavedSession(appContext, kind) ?: existing, openedBrowser = false)
            }
        }
        return tryBootstrap(cfg, kind, allowInteractiveAuth)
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

    private suspend fun tryBootstrap(
        cfg: MornyeConfig,
        kind: String,
        allowInteractiveAuth: Boolean,
    ): SessionAttempt {
        val id = getOrCreateInstallId(appContext, kind)
        val appVer = cfg.appVersionOf(kind)
        val url = "${cfg.zarzBase}/bootstrap?app_version=${enc(appVer)}&install_id=${enc(id)}"
        val resp = executeHttp("GET", url, null, mapOf("User-Agent" to cfg.userAgent))
        val json = resp?.json ?: return SessionAttempt(null, openedBrowser = false)
        if (resp.code !in 200..299) {
            lastHttpError = "Mornye $kind bootstrap HTTP ${resp.code}"
            configSync.getConfig(forceRefresh = true)
            return SessionAttempt(null, openedBrowser = false)
        }

        if (saveSessionFromJson(appContext, kind, json, id, keepMissing = false)) {
            return SessionAttempt(getSavedSession(appContext, kind), openedBrowser = false)
        }

        if (!allowInteractiveAuth) return SessionAttempt(null, openedBrowser = false)

        val lastOpened = prefs.getLong("challenge_opened_at_$kind", 0L)
        if (System.currentTimeMillis() - lastOpened < 90_000L) {
            return SessionAttempt(null, openedBrowser = false)
        }

        var state = randomHex(16)
        val given = json.optStr("auth_url").ifBlank { json.optStr("challenge_url") }
        val ownState = Regex("""[?&]state=([^&#]+)""").find(given)?.groupValues?.getOrNull(1)
        if (!ownState.isNullOrBlank() && given.startsWith("https://")) {
            state = runCatching { java.net.URLDecoder.decode(ownState, "UTF-8") }.getOrDefault(ownState)
        }
        val callback = "${cfg.callback}?cb_version=v2grant&state=$state"
        val challengeUrl = when {
            given.startsWith("https://") -> {
                if ("state=" in given) given else given + (if ('?' in given) "&" else "?") + "state=$state"
            }
            json.optStr("challenge_id").isNotBlank() -> {
                "${cfg.zarzBase}/challenge?id=${enc(json.optStr("challenge_id"))}&cb=${enc(callback)}"
            }
            else -> return SessionAttempt(null, openedBrowser = false)
        }

        prefs.edit()
            .putString("pending_state_$kind", state)
            .putLong("pending_at_$kind", System.currentTimeMillis())
            .putLong("challenge_opened_at_$kind", System.currentTimeMillis())
            .apply()

        Log.i(TAG, "Opening one-time Mornye verification for $kind")
        val launched = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(challengeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        }.onFailure {
            Log.w(TAG, "Unable to launch Mornye challenge browser: ${it.message}")
        }.getOrDefault(false)
        return SessionAttempt(null, openedBrowser = launched)
    }

    // ── Health & Signed Gateway Calls ────────────────────────────────────────

    private fun isServiceUp(cfg: MornyeConfig, kind: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - healthFetchedAtMs > 60_000L) {
            val resp = executeHttp("GET", cfg.healthUrl, null, mapOf("User-Agent" to cfg.userAgent))
            val services = resp?.json?.optJSONObject("services")
            if (resp != null && resp.code in 200..299 && services != null) {
                val map = mutableMapOf<String, Boolean>()
                val keys = services.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = services.optJSONObject(k)?.optBoolean("ok", false) == true
                }
                healthMap = map
                healthReached = true
            } else {
                healthReached = false
            }
            healthFetchedAtMs = now
        }
        if (!healthReached) return true
        return healthMap[kind] ?: true
    }

    private suspend fun signedJson(
        cfg: MornyeConfig,
        kind: String,
        session: MornyeSession,
        method: String,
        path: String,
        payload: JSONObject?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JSONObject? {
        val body = payload?.toString()
        val cleanPath = path.substringBefore('?')
        var providerRetries = 0

        while (true) {
            val headers = signHeaders(cfg, kind, session, method, path, body).toMutableMap()
            headers.putAll(extraHeaders)
            val resp = executeHttp(method, "${cfg.zarzBase}$path", body, headers) ?: run {
                lastHttpError = "Mornye $kind network error on $cleanPath"
                return null
            }
            if (resp.code in 200..299) return resp.json ?: JSONObject()

            val code = resp.json?.optStr("code").orEmpty().uppercase(Locale.ROOT)
            val origin = resp.json?.optStr("origin").orEmpty().lowercase(Locale.ROOT)

            if (resp.code == 503 && origin == "provider" && code == "PROVIDER_UNAVAILABLE" && providerRetries < 2) {
                providerRetries++
                delay(1_500L)
                continue
            }

            lastHttpError = "Mornye $kind HTTP ${resp.code} $cleanPath${if (code.isNotBlank()) " ($code)" else ""}"

            if ((resp.code == 401 && code == "SESSION_INVALID") ||
                (resp.code == 428 && code == "VERIFY_REQUIRED")
            ) {
                Log.w(TAG, "Mornye $kind session rejected (${resp.code} $code); syncing config and clearing session")
                clearSession(appContext, kind)
                val refreshedCfg = configSync.getConfig(forceRefresh = true)
                tryBootstrap(refreshedCfg, kind, allowInteractiveAuth = true)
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
    ): String? {
        val resourceHash = sha256Hex("$provider:track:${resourceId.lowercase(Locale.ROOT)}")
        val payload = JSONObject()
            .put("capability", "download_ticket")
            .put("provider", provider)
            .put("resource_hash", resourceHash)
        val resp = signedJson(cfg, kind, session, "POST", "/tickets", payload) ?: return null
        return resp.optStr("ticket_id").ifBlank { resp.optStr("ticket") }.takeIf { it.isNotBlank() }
    }

    // ── Qobuz Search & Stream (matches Laya's LosslessProvider.Qobuz) ────────

    private suspend fun findQobuzTrack(
        cfg: MornyeConfig,
        session: MornyeSession,
        title: String,
        artist: String,
        expectedDurationSeconds: Int?,
    ): TrackCandidate? {
        val cacheKey = "q|${matchingFold(title)}|${matchingFold(artist)}|${expectedDurationSeconds ?: 0}"
        synchronized(trackIdCache) { trackIdCache[cacheKey] }?.let { return it }

        val queries = matchingQueries(title, artist)
        for (q in queries) {
            val params = "query=${enc(q)}&limit=20&offset=0"

            // 1. Signed Zarz Qobuz catalogue first (as Laya & qobuz-web do)
            val signedResp = signedJson(cfg, "qobuz", session, "GET", "/qbz/track/search?$params&app_id=${cfg.qobuzMetadataId}", null)
            var hit = pickQobuzHit(signedResp, title, artist, expectedDurationSeconds)

            // 2. Fallback to Qobuz's public web widget API only if signed search returns nothing
            if (hit == null) {
                val publicUrl = "${cfg.qobuzApi}/track/search?$params"
                val pubResp = executeHttp(
                    "GET",
                    publicUrl,
                    null,
                    mapOf("User-Agent" to cfg.userAgent, "X-App-Id" to QOBUZ_WIDGET_APP_ID),
                )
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
            val itemArtist = item.optJSONObject("performer")?.optStr("name")
                ?.ifBlank { item.optJSONObject("album")?.optJSONObject("artist")?.optStr("name").orEmpty() }
                .orEmpty()
            val durSec = item.optInt("duration", 0)
            if (!matchesTrack(rawTitle, versionedTitle, itemArtist, durSec, title, artist, expectedDurationSec)) continue
            val bits = item.optInt("maximum_bit_depth", 0)
            val hires = if (item.has("hires_streamable")) item.optBoolean("hires_streamable", true) else null
            if (best == null || bits > best.maxBits) {
                best = TrackCandidate(id = id, hires = hires, maxBits = bits)
            }
        }
        return best
    }

    private suspend fun fetchQobuzStream(
        cfg: MornyeConfig,
        session: MornyeSession,
        qobuzId: String,
        qualities: List<String>,
        expectedDurationMs: Long?,
    ): LosslessAudioStream? {
        val trackUrl = "https://open.qobuz.com/track/$qobuzId"
        for (q in qualities) {
            val ticketId = mintTicket(cfg, "qobuz", session, "qbz", trackUrl) ?: return null
            val payload = JSONObject()
                .put("quality", q)
                .put("upload_to_r2", false)
                .put("id", qobuzId)
                .put("type", "track")
                .put("url", trackUrl)
            val o = signedJson(cfg, "qobuz", session, "POST", "/dl/qbz", payload, mapOf("X-Zarz-Ticket" to ticketId))
                ?: continue
            if (o.optBoolean("success", true) == false || o.optStr("error").isNotBlank()) {
                lastHttpError = "Mornye qobuz error: ${o.optStr("error").ifBlank { "rejected" }}"
                continue
            }
            val data = o.optJSONObject("data") ?: JSONObject()
            if (isPreview(o, expectedDurationMs) || isPreview(data, expectedDurationMs)) continue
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
            Log.i(TAG, "Mornye Qobuz resolved id=$qobuzId ($bits-bit/${rateKhz}kHz)")
            return LosslessAudioStream(
                url = url,
                mimeType = "audio/flac",
                bitDepth = bits,
                samplingRate = rateKhz,
                formatId = formatId,
                trackId = qobuzId.toLongOrNull() ?: 0L,
                sourceName = "Mornye Qobuz",
            )
        }
        return null
    }

    // ── Tidal OAuth2 Search & Stream (matches Laya's LosslessProvider.Tidal) ─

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
    ): TrackCandidate? {
        val cacheKey = "t|${matchingFold(title)}|${matchingFold(artist)}|${expectedDurationSeconds ?: 0}"
        synchronized(trackIdCache) { trackIdCache[cacheKey] }?.let { return it }

        var token = getTidalAccessToken(cfg) ?: return null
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
                val durSec = item.optInt("duration", 0)
                if (!matchesTrack(rawTitle, versionedTitle, itemArtist, durSec, title, artist, expectedDurationSeconds)) continue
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
        expectedDurationSec: Int?,
    ): LosslessAudioStream? {
        val expectedMs = expectedDurationSec?.takeIf { it > 0 }?.times(1000L)
        for (q in qualities) {
            val ticketId = mintTicket(cfg, "tidal", session, "tid", tidalId) ?: return null
            val payload = JSONObject().put("id", tidalId).put("quality", q)
            val o = signedJson(cfg, "tidal", session, "POST", "/dl/tid", payload, mapOf("X-Zarz-Ticket" to ticketId))
                ?: continue
            val data = o.optJSONObject("data") ?: continue
            if (isPreview(data, expectedMs)) continue

            val rawRate = data.optDouble("sampleRate", 0.0)
            val rateKhz = when {
                rawRate > 1000.0 -> rawRate / 1000.0
                rawRate > 0.0 -> rawRate
                else -> 44.1
            }
            val rawBits = data.optInt("bitDepth", 0)
            val audioQuality = data.optStr("audioQuality").uppercase(Locale.ROOT)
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

            val manifestB64 = data.optStr("manifest")
            if (manifestB64.isNotBlank()) {
                val decoded = runCatching {
                    String(Base64.decode(manifestB64, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrDefault("")
                if (Regex("""<(?:[\w.-]+:)?MPD(?:\s|>)""", RegexOption.IGNORE_CASE).containsMatchIn(decoded)) {
                    if (Regex("""ContentProtection""", RegexOption.IGNORE_CASE).containsMatchIn(decoded)) continue
                    val dataUrl = "data:application/dash+xml;base64,${manifestB64.replace("\n", "").replace("\r", "")}"
                    val mRate = LosslessMusicApi.manifestSampleRateOf(dataUrl)?.let { it / 1000.0 } ?: rateKhz
                    val mBits = LosslessMusicApi.manifestBitDepthOf(dataUrl) ?: bits
                    Log.i(TAG, "Mornye Tidal DASH resolved id=$tidalId ($mBits-bit/${mRate}kHz)")
                    return LosslessAudioStream(
                        url = dataUrl,
                        mimeType = "application/dash+xml",
                        bitDepth = mBits,
                        samplingRate = mRate,
                        formatId = formatId,
                        trackId = tidalId.toLongOrNull() ?: 0L,
                        sourceName = "Mornye Tidal",
                    )
                }
                val bts = runCatching { JSONObject(decoded) }.getOrNull()
                val urls = bts?.optJSONArray("urls")
                val directUrl = urls?.optString(0)?.takeIf { it.startsWith("http") }
                if (directUrl != null && urls.length() == 1) {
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
                        sourceName = "Mornye Tidal",
                    )
                }
            }

            val directUrl = data.optStr("url").takeIf { it.startsWith("http") }
            if (directUrl != null) {
                return LosslessAudioStream(
                    url = directUrl,
                    mimeType = if (isLossy) "audio/mp4" else "audio/flac",
                    bitDepth = bits,
                    samplingRate = rateKhz,
                    formatId = formatId,
                    trackId = tidalId.toLongOrNull() ?: 0L,
                    sourceName = "Mornye Tidal",
                )
            }
        }
        return null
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
        foundDurationSec: Int,
        expectedTitle: String,
        expectedArtist: String,
        expectedDurationSec: Int?,
    ): Boolean {
        val wantTitle = matchingTitle(expectedTitle)
        if (wantTitle.isBlank()) return false

        val rawFold = matchingTitle(foundRawTitle)
        val verFold = matchingTitle(foundVersionedTitle)

        val blockedVariant = listOf("karaoke", "instrumental", "live", "remix", "acoustic", "slowed", "sped up")
        val wantFoldFull = matchingFold(expectedTitle)
        val foundFoldFull = matchingFold(foundVersionedTitle)
        for (kw in blockedVariant) {
            val foundHas = Regex("""\b${Regex.escape(kw)}\b""").containsMatchIn(foundFoldFull)
            val wantHas = Regex("""\b${Regex.escape(kw)}\b""").containsMatchIn(wantFoldFull)
            if (foundHas && !wantHas) return false
        }

        if (rawFold != wantTitle && verFold != wantTitle) return false
        if (!matchingArtists(expectedArtist, foundArtist)) return false
        if (expectedDurationSec != null && expectedDurationSec > 0 && foundDurationSec > 0) {
            if (expectedDurationSec > 45 && foundDurationSec <= 35) return false
            if (abs(expectedDurationSec - foundDurationSec) > 12) return false
        }
        return true
    }

    private fun stripAnnotations(value: String): String {
        return value
            .substringBefore(" | ")
            .replace(
                Regex(
                    """[([]\s*(?:(?:feat\.?|ft\.?|featuring|with)\s+[^)\]]+|from\s+["“][^)\]]+["”]\s*|official\s+(?:audio|video|music\s+video|lyric\s+video|visualizer)|lyrics?|lyric\s+video|audio|visualizer|hd|hq|explicit|clean|album\s+version|radio\s+edit|single\s+version|(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?)\s*[)\]]""",
                    RegexOption.IGNORE_CASE,
                ),
                " ",
            )
            .replace(
                Regex(
                    """\s+[-–—]\s+(?:(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?|radio\s+edit|album\s+version|single\s+version|official\s+(?:audio|video))$""",
                    RegexOption.IGNORE_CASE,
                ),
                "",
            )
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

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
        val full = title.trim()
        if (full.isBlank()) return emptyList()
        val main = cleanArtist(artist.split(',').firstOrNull().orEmpty())
        val stripped = stripAnnotations(full)
        return buildList {
            if (stripped != full && main.isNotBlank()) add("$stripped $main")
            if (main.isNotBlank()) add("$full $main")
            if (stripped != full) add(stripped)
            add(full)
        }.map { it.replace(Regex("""\s+"""), " ").trim() }.distinct()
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
            val trimmed = raw.replace(Regex("""(\.\d{3})\d+(Z|[+-]\d{2}:?\d{2})$"""), "$1$2")
            for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(trimmed)?.time
                }.getOrNull()
                if (parsed != null) return parsed
            }
            return 0L
        }

        /** Matches Laya's ZarzSession.signedHeaders byte-for-byte (query string omitted in signing). */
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
