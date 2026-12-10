package com.lastwave.app.data.lossless.mornye

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

data class MornyeAddonUpdateResult(
    val success: Boolean,
    val version: String,
    val versionCode: Int,
    val updatedAtMs: Long,
    val summary: String,
)

data class MornyeConfig(
    val zarzBase: String = "https://api.zarz.moe/v2",
    val healthUrl: String = "https://api.zarz.moe/v1/health",
    // Signed-session protocol identities from mornye-download-integration UPSTREAM.md / core.js.
    val qobuzApp: String = "qobuz-web@1.2.21",
    val tidalApp: String = "tidal-web@1.2.5",
    val appleApp: String = "apple-music@1.5.8",
    val amazonApp: String = "amazon@2.3.21",
    val deezerApp: String = "deezer@1.3.5",
    val resonanceApp: String = "resonance@1.0.0",
    val platform: String = "extension",
    val scheme: String = "ZARZ-HMAC-V1",
    val prefix: String = "X-Zarz-",
    val windowSeconds: Long = 300L,
    val refreshAheadMs: Long = 3_600_000L,
    val callback: String = "mornye://session-grant",
    val tidalToken: String = "49YxDN9a2aFV6RTG",
    val tidalApi: String = "https://tidal.com/v1",
    val qobuzId: String = "712109809",
    val qobuzMetadataId: String = "798273057",
    val qobuzSecret: String = "589be88e4538daea11f509d29e4a23b1",
    val qobuzApi: String = "https://www.qobuz.com/api.json/0.2",
    val deezerApi: String = "https://api.deezer.com",
    val userAgent: String = DEFAULT_USER_AGENT,
    val enabled: Boolean = true,
    val providerOrder: List<String> = ALL_PROVIDERS,
    val integrationVersion: String = "2.0.6",
    val integrationVersionCode: Int = 30,
    val lastUpdatedMs: Long = 0L,
) {
    fun appVersionOf(kind: String): String = when (kind.lowercase()) {
        "qobuz" -> qobuzApp
        "tidal" -> tidalApp
        "apple" -> appleApp
        "amazon" -> amazonApp
        "deezer" -> deezerApp
        "resonance" -> resonanceApp
        else -> tidalApp
    }

    fun toJson(): String = JSONObject()
        .put("zarzBase", zarzBase)
        .put("healthUrl", healthUrl)
        .put("qobuzApp", qobuzApp)
        .put("tidalApp", tidalApp)
        .put("appleApp", appleApp)
        .put("amazonApp", amazonApp)
        .put("deezerApp", deezerApp)
        .put("resonanceApp", resonanceApp)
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
        .put("deezerApi", deezerApi)
        .put("userAgent", userAgent)
        .put("enabled", enabled)
        .put("providerOrder", JSONArray(providerOrder))
        .put("integrationVersion", integrationVersion)
        .put("integrationVersionCode", integrationVersionCode)
        .put("lastUpdatedMs", lastUpdatedMs)
        .toString()

    companion object {
        const val DEFAULT_USER_AGENT = "Mornye/5.5.1"
        val ALL_PROVIDERS = listOf("qobuz", "tidal", "deezer", "apple", "amazon", "resonance")

        fun fromJson(raw: String?): MornyeConfig {
            if (raw.isNullOrBlank()) return MornyeConfig()
            val d = MornyeConfig()
            return runCatching {
                val o = JSONObject(raw)
                val savedUa = o.optString("userAgent", d.userAgent).trim()
                val validUa = if (savedUa.startsWith("Mornye/")) savedUa else d.userAgent

                MornyeConfig(
                    zarzBase = o.optString("zarzBase", d.zarzBase).ifBlank { d.zarzBase },
                    healthUrl = o.optString("healthUrl", d.healthUrl).ifBlank { d.healthUrl },
                    qobuzApp = o.optString("qobuzApp", d.qobuzApp).ifBlank { d.qobuzApp },
                    tidalApp = o.optString("tidalApp", d.tidalApp).ifBlank { d.tidalApp },
                    appleApp = o.optString("appleApp", d.appleApp).ifBlank { d.appleApp },
                    amazonApp = o.optString("amazonApp", d.amazonApp).ifBlank { d.amazonApp },
                    deezerApp = o.optString("deezerApp", d.deezerApp).ifBlank { d.deezerApp },
                    resonanceApp = o.optString("resonanceApp", d.resonanceApp).ifBlank { d.resonanceApp },
                    platform = o.optString("platform", d.platform).ifBlank { d.platform },
                    scheme = o.optString("scheme", d.scheme).ifBlank { d.scheme },
                    prefix = o.optString("prefix", d.prefix).ifBlank { d.prefix },
                    windowSeconds = o.optLong("windowSeconds", d.windowSeconds).coerceAtLeast(30L),
                    refreshAheadMs = o.optLong("refreshAheadMs", d.refreshAheadMs).coerceAtLeast(60_000L),
                    callback = d.callback,
                    tidalToken = o.optString("tidalToken", d.tidalToken).ifBlank { d.tidalToken },
                    tidalApi = o.optString("tidalApi", d.tidalApi).ifBlank { d.tidalApi },
                    qobuzId = o.optString("qobuzId", d.qobuzId).ifBlank { d.qobuzId },
                    qobuzMetadataId = o.optString("qobuzMetadataId", d.qobuzMetadataId).ifBlank { d.qobuzMetadataId },
                    qobuzSecret = o.optString("qobuzSecret", d.qobuzSecret).ifBlank { d.qobuzSecret },
                    qobuzApi = o.optString("qobuzApi", d.qobuzApi).ifBlank { d.qobuzApi },
                    deezerApi = o.optString("deezerApi", d.deezerApi).ifBlank { d.deezerApi },
                    userAgent = validUa,
                    enabled = o.optBoolean("enabled", d.enabled),
                    providerOrder = ALL_PROVIDERS,
                    integrationVersion = o.optString("integrationVersion", d.integrationVersion).ifBlank { d.integrationVersion },
                    integrationVersionCode = o.optInt("integrationVersionCode", d.integrationVersionCode),
                    lastUpdatedMs = o.optLong("lastUpdatedMs", d.lastUpdatedMs),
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
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncing = AtomicBoolean(false)

    private val syncClient = okHttpClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var memoryConfig: MornyeConfig? = null

    /** Zero-wait: always returns cached defaults immediately and refreshes in the background if due. */
    fun getConfig(forceRefresh: Boolean = false): MornyeConfig {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = memoryConfig ?: MornyeConfig.fromJson(prefs.getString(KEY_CONFIG_JSON, null)).also {
            memoryConfig = it
        }
        val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        val now = System.currentTimeMillis()
        val due = forceRefresh || (now - lastSync >= SYNC_TTL_MS)
        if (due && (!forceRefresh || now - lastSync >= MIN_FORCE_INTERVAL_MS)) {
            if (syncing.compareAndSet(false, true)) {
                bgScope.launch {
                    try {
                        performSync(cached)
                    } finally {
                        syncing.set(false)
                    }
                }
            }
        }
        return cached
    }

    /** Explicitly fetches latest manifest, endpoints & versions from mornye-download-integration & Mornye registry. */
    suspend fun updateAddonsNow(): MornyeAddonUpdateResult = withContext(Dispatchers.IO) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val base = memoryConfig ?: MornyeConfig.fromJson(prefs.getString(KEY_CONFIG_JSON, null))
        performSync(base)
    }

    private fun performSync(base: MornyeConfig): MornyeAddonUpdateResult {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var updated = base
        var syncedCount = 0
        val notes = mutableListOf<String>()

        // 1. Codeberg mornye-download-integration manifest.json (version + versionCode)
        fetchFirstText(CODEBERG_MANIFEST_URLS)?.let { raw ->
            parseIntegrationManifest(raw, updated)?.let { next ->
                updated = next
                syncedCount++
                notes += "manifest v${next.integrationVersion} (${next.integrationVersionCode})"
            }
        }

        // 2. Codeberg mornye-download-integration src/core.js (live CFG endpoints & signed identities)
        fetchFirstText(CODEBERG_CORE_JS_URLS)?.let { js ->
            parseCoreJsConfig(js, updated)?.let { next ->
                updated = next
                syncedCount++
                notes += "core.js endpoints"
            }
        }

        // 3. Official Mornye-Extension registry (non-overwriting for protocol-pinned identities)
        fetchText(MORNYE_REGISTRY_JSON)?.let { raw ->
            updated = parseRegistryJson(raw, updated)
            syncedCount++
            notes += "registry"
        }

        // 4. Latest Mornye release User-Agent
        fetchLatestMornyeUserAgent()?.let { ua ->
            updated = updated.copy(userAgent = ua)
            syncedCount++
            notes += ua
        }

        val now = System.currentTimeMillis()
        return if (syncedCount > 0) {
            updated = updated.copy(lastUpdatedMs = now)
            memoryConfig = updated
            prefs.edit()
                .putString(KEY_CONFIG_JSON, updated.toJson())
                .putLong(KEY_LAST_SYNC_MS, now)
                .apply()
            Log.i(TAG, "Mornye add-on sync OK: ${notes.joinToString(", ")}")
            MornyeAddonUpdateResult(
                success = true,
                version = updated.integrationVersion,
                versionCode = updated.integrationVersionCode,
                updatedAtMs = now,
                summary = "Updated (${notes.joinToString(", ")})",
            )
        } else {
            prefs.edit().putLong(KEY_LAST_SYNC_MS, now - SYNC_TTL_MS + 600_000L).apply()
            MornyeAddonUpdateResult(
                success = false,
                version = updated.integrationVersion,
                versionCode = updated.integrationVersionCode,
                updatedAtMs = updated.lastUpdatedMs,
                summary = "Could not reach Codeberg / GitHub manifests; using v${updated.integrationVersion}",
            )
        }
    }

    private fun parseIntegrationManifest(raw: String, base: MornyeConfig): MornyeConfig? = runCatching {
        val o = JSONObject(raw.trim())
        val ver = o.optString("version", "").trim().ifBlank { base.integrationVersion }
        val code = o.optInt("versionCode", base.integrationVersionCode)
        base.copy(integrationVersion = ver, integrationVersionCode = code)
    }.getOrNull()

    private fun parseCoreJsConfig(js: String, base: MornyeConfig): MornyeConfig? = runCatching {
        val cfgMatch = Regex("""var\s+CFG\s*=\s*\{([\s\S]*?)\};""").find(js)?.groupValues?.get(1) ?: return null
        fun pick(field: String): String? = Regex("""\b${Regex.escape(field)}\s*:\s*['"]([^'"]+)['"]""")
            .find(cfgMatch)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }

        base.copy(
            zarzBase = pick("zarz") ?: base.zarzBase,
            tidalApp = pick("tidalApp") ?: base.tidalApp,
            qobuzApp = pick("qobuzApp") ?: base.qobuzApp,
            deezerApp = pick("deezerApp") ?: base.deezerApp,
            platform = pick("platform") ?: base.platform,
            scheme = pick("scheme") ?: base.scheme,
            prefix = pick("prefix") ?: base.prefix,
            tidalToken = pick("tidalToken") ?: base.tidalToken,
            tidalApi = pick("tidalApi") ?: base.tidalApi,
            qobuzId = pick("qobuzId") ?: base.qobuzId,
            qobuzMetadataId = pick("qobuzMetadataId") ?: base.qobuzMetadataId,
            qobuzSecret = pick("qobuzSecret") ?: base.qobuzSecret,
            qobuzApi = pick("qobuzApi") ?: base.qobuzApi,
        )
    }.getOrNull()

    private fun parseRegistryJson(raw: String, base: MornyeConfig): MornyeConfig {
        val arr = runCatching {
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).optJSONArray("extensions")
        }.getOrNull() ?: return base
        var ap = base.appleApp
        var am = base.amazonApp
        var rs = base.resonanceApp
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim()
            val ver = item.optString("version", "").trim()
            if (id.isBlank() || ver.isBlank()) continue
            when (id) {
                // Keep qobuz-web/tidal-web/deezer signed protocol identities intact (UPSTREAM.md); update unpinned ids.
                "apple-music" -> ap = "$id@$ver"
                "amazon" -> am = "$id@$ver"
                "resonance" -> rs = "$id@$ver"
            }
        }
        return base.copy(appleApp = ap, amazonApp = am, resonanceApp = rs)
    }

    private fun fetchLatestMornyeUserAgent(): String? = runCatching {
        val req = Request.Builder()
            .url(MORNYE_LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", MornyeConfig.DEFAULT_USER_AGENT)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .get()
            .build()
        syncClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val tag = JSONObject(resp.body?.string().orEmpty()).optString("tag_name", "").trim()
            val clean = tag.removePrefix("v").removePrefix("V").trim()
            if (clean.matches(Regex("""\d+\.\d+(\.\d+)?"""))) "Mornye/$clean" else null
        }
    }.getOrNull()

    private fun fetchFirstText(urls: List<String>): String? {
        for (url in urls) {
            fetchText(url)?.let { return it }
        }
        return null
    }

    private fun fetchText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", MornyeConfig.DEFAULT_USER_AGENT)
            .get()
            .build()
        syncClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    companion object {
        private const val TAG = "MornyeConfigSync"
        const val PREFS_NAME = "mornye_sync_prefs"
        private const val KEY_CONFIG_JSON = "cached_config_json"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val SYNC_TTL_MS = 12L * 60L * 60L * 1000L
        private const val MIN_FORCE_INTERVAL_MS = 60_000L

        val CODEBERG_MANIFEST_URLS = listOf(
            "https://codeberg.org/kotazi-dev/mornye-download-integration/raw/branch/main/manifest.json",
            "https://codeberg.org/kotazi-dev/mornye-download-integration/raw/main/manifest.json",
        )
        val CODEBERG_CORE_JS_URLS = listOf(
            "https://codeberg.org/kotazi-dev/mornye-download-integration/raw/branch/main/src/core.js",
            "https://codeberg.org/kotazi-dev/mornye-download-integration/raw/main/src/core.js",
        )
        const val MORNYE_REGISTRY_JSON =
            "https://raw.githubusercontent.com/mornyeapp/Mornye-Extension/main/registry.json"
        const val MORNYE_LATEST_RELEASE_API =
            "https://api.github.com/repos/mornyeapp/Mornye/releases/latest"

        val STREAM_SUPPORTED_PROVIDERS = setOf("qobuz", "tidal", "deezer")

        fun isStreamSupported(kind: String): Boolean =
            kind.lowercase() in STREAM_SUPPORTED_PROVIDERS

        fun loadCached(context: Context): MornyeConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return MornyeConfig.fromJson(prefs.getString(KEY_CONFIG_JSON, null))
        }

        fun isProviderEnabled(context: Context, kind: String): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean("provider_enabled_${kind.lowercase()}", false)
        }

        fun setProviderEnabled(context: Context, kind: String, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean("provider_enabled_${kind.lowercase()}", enabled)
                .apply()
        }
    }
}
