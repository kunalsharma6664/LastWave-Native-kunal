package com.lastwave.app.data.lossless.mornye

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class MornyeConfig(
    val zarzBase: String = "https://api.zarz.moe/v2",
    val healthUrl: String = "https://api.zarz.moe/v1/health",
    val tidalApp: String = "tidal-web@1.2.5",
    val qobuzApp: String = "qobuz-web@1.2.21",
    val deezerApp: String = "deezer@1.3.5",
    val platform: String = "extension",
    val scheme: String = "ZARZ-HMAC-V1",
    val prefix: String = "X-Zarz-",
    val windowSeconds: Long = 300L,
    val refreshAheadMs: Long = 3_600_000L,
    val callback: String = "spotiflac://session-grant",
    val tidalToken: String = "49YxDN9a2aFV6RTG",
    val tidalApi: String = "https://tidal.com/v1",
    val qobuzId: String = "735532640",
    val qobuzMetadataId: String = "798273057",
    val qobuzSecret: String = "589be88e4538daea11f509d29e4a23b1",
    val qobuzApi: String = "https://www.qobuz.com/api.json/0.2",
    val userAgent: String = DEFAULT_USER_AGENT,
    val enabled: Boolean = true,
    val providerOrder: List<String> = listOf("qobuz", "tidal"),
) {
    fun appVersionOf(kind: String): String = when (kind) {
        "deezer" -> deezerApp
        "qobuz" -> qobuzApp
        else -> tidalApp
    }

    fun toJson(): String = JSONObject()
        .put("zarzBase", zarzBase)
        .put("healthUrl", healthUrl)
        .put("tidalApp", tidalApp)
        .put("qobuzApp", qobuzApp)
        .put("deezerApp", deezerApp)
        .put("platform", platform)
        .put("scheme", scheme)
        .put("prefix", prefix)
        .put("windowSeconds", windowSeconds)
        .put("refreshAheadMs", refreshAheadMs)
        .put("callback", callback)
        .put("tidalToken", tidalToken)
        .put("tidalApi", tidalApi)
        .put("qobuzId", qobuzId)
        .put("qobuzMetadataId", qobuzMetadataId)
        .put("qobuzSecret", qobuzSecret)
        .put("qobuzApi", qobuzApi)
        .put("userAgent", userAgent)
        .put("enabled", enabled)
        .put("providerOrder", JSONArray(providerOrder))
        .toString()

    companion object {
        const val DEFAULT_USER_AGENT = "Mornye/5.5.1"

        fun fromJson(raw: String?): MornyeConfig {
            if (raw.isNullOrBlank()) return MornyeConfig()
            val d = MornyeConfig()
            return runCatching {
                val o = JSONObject(raw)
                val orderArr = o.optJSONArray("providerOrder")
                val order = if (orderArr != null && orderArr.length() > 0) {
                    (0 until orderArr.length()).mapNotNull { i ->
                        orderArr.optString(i).trim().lowercase().takeIf { it.isNotBlank() }
                    }.ifEmpty { d.providerOrder }
                } else d.providerOrder

                // Migrate cached Mozilla/SpotiFLAC user agents from earlier builds to Mornye/{ver}
                val savedUa = o.optString("userAgent", d.userAgent).trim()
                val validUa = if (savedUa.startsWith("Mornye/")) savedUa else d.userAgent

                MornyeConfig(
                    zarzBase = o.optString("zarzBase", d.zarzBase).ifBlank { d.zarzBase },
                    healthUrl = o.optString("healthUrl", d.healthUrl).ifBlank { d.healthUrl },
                    tidalApp = o.optString("tidalApp", d.tidalApp).ifBlank { d.tidalApp },
                    qobuzApp = o.optString("qobuzApp", d.qobuzApp).ifBlank { d.qobuzApp },
                    deezerApp = o.optString("deezerApp", d.deezerApp).ifBlank { d.deezerApp },
                    platform = o.optString("platform", d.platform).ifBlank { d.platform },
                    scheme = o.optString("scheme", d.scheme).ifBlank { d.scheme },
                    prefix = o.optString("prefix", d.prefix).ifBlank { d.prefix },
                    windowSeconds = o.optLong("windowSeconds", d.windowSeconds).coerceAtLeast(30L),
                    refreshAheadMs = o.optLong("refreshAheadMs", d.refreshAheadMs).coerceAtLeast(60_000L),
                    callback = o.optString("callback", d.callback).ifBlank { d.callback },
                    tidalToken = o.optString("tidalToken", d.tidalToken).ifBlank { d.tidalToken },
                    tidalApi = o.optString("tidalApi", d.tidalApi).ifBlank { d.tidalApi },
                    qobuzId = o.optString("qobuzId", d.qobuzId).ifBlank { d.qobuzId },
                    qobuzMetadataId = o.optString("qobuzMetadataId", d.qobuzMetadataId).ifBlank { d.qobuzMetadataId },
                    qobuzSecret = o.optString("qobuzSecret", d.qobuzSecret).ifBlank { d.qobuzSecret },
                    qobuzApi = o.optString("qobuzApi", d.qobuzApi).ifBlank { d.qobuzApi },
                    userAgent = validUa,
                    enabled = o.optBoolean("enabled", d.enabled),
                    providerOrder = order,
                )
            }.getOrDefault(d)
        }
    }
}

@Singleton
class MornyeConfigSync @Inject constructor(
    @ApplicationContext private val appContext: Context,
    okHttpClient: OkHttpClient,
) {
    private val syncClient = okHttpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var memoryConfig: MornyeConfig? = null

    suspend fun getConfig(forceRefresh: Boolean = false): MornyeConfig = withContext(Dispatchers.IO) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = memoryConfig ?: MornyeConfig.fromJson(prefs.getString(KEY_CONFIG_JSON, null)).also {
            memoryConfig = it
        }
        val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        val now = System.currentTimeMillis()
        val due = forceRefresh || (now - lastSync >= SYNC_TTL_MS)
        if (!due) return@withContext cached
        if (forceRefresh && now - lastSync < MIN_FORCE_INTERVAL_MS) return@withContext cached

        var updated = cached
        var syncedAny = false

        // 1. Pull latest extension versions & endpoints from Codeberg main.js
        fetchText(CODEBERG_MAIN_JS)?.let { js ->
            updated = parseCodebergMainJs(js, updated)
            syncedAny = true
            Log.i(TAG, "Synced Mornye config from Codeberg: tidal=${updated.tidalApp}, qobuz=${updated.qobuzApp}")
        }

        // 2. Auto-sync latest Mornye/{version} User-Agent from official GitHub releases
        fetchLatestMornyeUserAgent()?.let { ua ->
            updated = updated.copy(userAgent = ua)
            syncedAny = true
            Log.i(TAG, "Synced Mornye User-Agent: $ua")
        }

        // 3. Apply optional personal override file from your fork (no APK rebuild needed)
        fetchText(PERSONAL_OVERRIDE_JSON)?.let { json ->
            updated = applyOverrideJson(json, updated)
            syncedAny = true
            Log.i(TAG, "Applied personal mornye-config.json override")
        }

        if (syncedAny) {
            memoryConfig = updated
            prefs.edit()
                .putString(KEY_CONFIG_JSON, updated.toJson())
                .putLong(KEY_LAST_SYNC_MS, now)
                .apply()
        } else {
            prefs.edit().putLong(KEY_LAST_SYNC_MS, now - SYNC_TTL_MS + 600_000L).apply()
        }
        updated
    }

    private fun fetchLatestMornyeUserAgent(): String? = runCatching {
        val req = Request.Builder()
            .url(MORNYE_LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", MornyeConfig.DEFAULT_USER_AGENT)
            .get()
            .build()
        syncClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val tag = JSONObject(resp.body?.string().orEmpty()).optString("tag_name", "").trim()
            val clean = tag.removePrefix("v").removePrefix("V").trim()
            if (clean.matches(Regex("""\d+\.\d+(\.\d+)?"""))) "Mornye/$clean" else null
        }
    }.getOrNull()

    private fun fetchText(url: String): String? = runCatching {
        val req = Request.Builder().url(url).get().build()
        syncClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun parseCodebergMainJs(js: String, base: MornyeConfig): MornyeConfig {
        fun jsStr(key: String): String? =
            Regex("""\b$key\s*:\s*['"]([^'"]+)['"]""").find(js)?.groupValues?.getOrNull(1)?.trim()

        fun jsLong(key: String): Long? =
            Regex("""\b$key\s*:\s*(\d+)""").find(js)?.groupValues?.getOrNull(1)?.toLongOrNull()

        val deezer = Regex("""deezer@[\d.]+""").find(js)?.value
        val health = Regex("""MORNYE_HEALTH_URL\s*=\s*['"]([^'"]+)['"]""").find(js)?.groupValues?.getOrNull(1)

        return base.copy(
            zarzBase = jsStr("zarz")?.trimEnd('/') ?: base.zarzBase,
            healthUrl = health ?: base.healthUrl,
            tidalApp = jsStr("tidalApp") ?: base.tidalApp,
            qobuzApp = jsStr("qobuzApp") ?: base.qobuzApp,
            deezerApp = deezer ?: base.deezerApp,
            platform = jsStr("platform") ?: base.platform,
            scheme = jsStr("scheme") ?: base.scheme,
            prefix = jsStr("prefix") ?: base.prefix,
            windowSeconds = jsLong("windowSeconds") ?: base.windowSeconds,
            tidalToken = jsStr("tidalToken") ?: base.tidalToken,
            tidalApi = jsStr("tidalApi")?.trimEnd('/') ?: base.tidalApi,
            qobuzMetadataId = jsStr("qobuzMetadataId") ?: base.qobuzMetadataId,
            qobuzSecret = jsStr("qobuzSecret") ?: base.qobuzSecret,
            qobuzApi = jsStr("qobuzApi")?.trimEnd('/') ?: base.qobuzApi,
        )
    }

    private fun applyOverrideJson(raw: String, base: MornyeConfig): MornyeConfig = runCatching {
        val o = JSONObject(raw)
        val orderArr = o.optJSONArray("providerOrder")
        val order = if (orderArr != null && orderArr.length() > 0) {
            (0 until orderArr.length()).mapNotNull { i ->
                orderArr.optString(i).trim().lowercase().takeIf { it.isNotBlank() }
            }.ifEmpty { base.providerOrder }
        } else base.providerOrder
        base.copy(
            enabled = o.optBoolean("enabled", base.enabled),
            zarzBase = o.optString("zarzBase", base.zarzBase).ifBlank { base.zarzBase }.trimEnd('/'),
            tidalApp = o.optString("tidalApp", base.tidalApp).ifBlank { base.tidalApp },
            qobuzApp = o.optString("qobuzApp", base.qobuzApp).ifBlank { base.qobuzApp },
            userAgent = o.optString("userAgent", base.userAgent).ifBlank { base.userAgent },
            providerOrder = order,
        )
    }.getOrDefault(base)

    companion object {
        private const val TAG = "MornyeConfigSync"
        const val PREFS_NAME = "mornye_sync_prefs"
        private const val KEY_CONFIG_JSON = "cached_config_json"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val SYNC_TTL_MS = 24L * 60L * 60L * 1000L
        private const val MIN_FORCE_INTERVAL_MS = 60_000L

        const val CODEBERG_MAIN_JS =
            "https://codeberg.org/kotazi-dev/mornye-download-integration/raw/branch/main/main.js"
        const val MORNYE_LATEST_RELEASE_API =
            "https://api.github.com/repos/mornyeapp/Mornye/releases/latest"
        const val PERSONAL_OVERRIDE_JSON =
            "https://raw.githubusercontent.com/kunalsharma6664/LastWave-Native-kunal/main/mornye-config.json"

        fun loadCached(context: Context): MornyeConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return MornyeConfig.fromJson(prefs.getString(KEY_CONFIG_JSON, null))
        }
    }
}
