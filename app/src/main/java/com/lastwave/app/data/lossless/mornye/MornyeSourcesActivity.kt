package com.lastwave.app.data.lossless.mornye

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.lossless.rezenonance.ReZenOnanceProvider
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MornyeSourcesActivity : Activity() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface MornyeActivityEntryPoint {
        fun mornyeConfigSync(): MornyeConfigSync
        fun mornyeProvider(): MornyeProvider
        fun rezenOnanceProvider(): ReZenOnanceProvider
        fun losslessMusicApi(): LosslessMusicApi
    }

    private data class ProviderMeta(val id: String, val label: String, val note: String)

    private val providers = listOf(
        ProviderMeta("qobuz", "Qobuz", "Hi-Res 24-bit & CD FLAC"),
        ProviderMeta("tidal", "Tidal", "Hi-Res & CD FLAC (DASH / BTS)"),
        ProviderMeta("deezer", "Deezer", "CD 16-bit FLAC (via Zarz)"),
        ProviderMeta("apple", "Apple Music", "Verify only · stream protocol not in local refs"),
        ProviderMeta("amazon", "Amazon Music", "Verify only · stream protocol not in local refs"),
        ProviderMeta("resonance", "Resonance", "Verify only · stream protocol not in local refs"),
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val entryPoint by lazy {
        EntryPointAccessors.fromApplication(applicationContext, MornyeActivityEntryPoint::class.java)
    }

    private lateinit var rootFrame: FrameLayout
    private lateinit var listContainer: LinearLayout
    private lateinit var statusBanner: TextView
    private lateinit var addonInfoView: TextView
    private lateinit var updateAddonsBtn: Button
    private lateinit var testTrackBtn: Button
    private lateinit var copyLogBtn: Button
    private lateinit var diagnosticView: TextView
    private var webOverlay: LinearLayout? = null
    private var activeWebView: WebView? = null
    private var activeVerifyKind: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#121216"))
            fitsSystemWindows = true
        }
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }

        // Top bar
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val backBtn = makePillButton("← Back", "#262630") { finish() }
        val titleView = TextView(this).apply {
            text = "Mornye Sources"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        headerRow.addView(backBtn)
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mainCol.addView(headerRow)

        // Action row: Update Add-ons + Test Track + Copy Log
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        updateAddonsBtn = makePillButton("Update Add-ons", "#2563EB") { runUpdateAddons() }
        testTrackBtn = makePillButton("Test Track", "#10B981") { runStarboyDiagnostic() }
        copyLogBtn = makePillButton("Copy Log", "#374151") { copyDiagnosticLog() }.apply {
            visibility = View.GONE
        }
        actionRow.addView(updateAddonsBtn)
        actionRow.addView(space(dp(8)))
        actionRow.addView(testTrackBtn)
        actionRow.addView(space(dp(8)))
        actionRow.addView(copyLogBtn)
        mainCol.addView(actionRow)

        statusBanner = TextView(this).apply {
            text = "Toggle the sources you want and tap Verify one by one."
            setTextColor(Color.parseColor("#B0B3C2"))
            textSize = 13f
            setPadding(0, 0, 0, dp(4))
        }
        mainCol.addView(statusBanner)

        addonInfoView = TextView(this).apply {
            setTextColor(Color.parseColor("#8E92A4"))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        mainCol.addView(addonInfoView)
        updateAddonInfoLine(MornyeConfigSync.loadCached(applicationContext))

        diagnosticView = TextView(this).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
            setTextColor(Color.parseColor("#E5E7EB"))
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            background = roundedBg("#16171D", 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val diagLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val contentWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(diagnosticView, diagLp)
            addView(listContainer)
        }
        val scroll = ScrollView(this).apply {
            addView(contentWrapper)
        }
        mainCol.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        rootFrame.addView(
            mainCol,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        setContentView(rootFrame)
        renderCards()

        uiScope.launch {
            val cfg = runCatching { entryPoint.mornyeConfigSync().getConfig(forceRefresh = false) }
                .getOrDefault(MornyeConfigSync.loadCached(applicationContext))
            updateAddonInfoLine(cfg)
            renderCards()
        }
    }

    private fun updateAddonInfoLine(cfg: MornyeConfig) {
        val stamp = if (cfg.lastUpdatedMs > 0L) {
            SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(cfg.lastUpdatedMs))
        } else {
            "built-in"
        }
        addonInfoView.text = "Integration v${cfg.integrationVersion} (${cfg.integrationVersionCode}) · Last updated: $stamp"
    }

    private fun runUpdateAddons() {
        updateAddonsBtn.isEnabled = false
        setBanner("Updating Mornye integration manifest & endpoints from Codeberg...")
        uiScope.launch {
            try {
                val res = entryPoint.mornyeConfigSync().updateAddonsNow()
                val cfg = MornyeConfigSync.loadCached(applicationContext)
                updateAddonInfoLine(cfg)
                renderCards()
                setBanner(res.summary)
                Toast.makeText(applicationContext, res.summary, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                setBanner("Update failed: ${e.message}")
            } finally {
                updateAddonsBtn.isEnabled = true
            }
        }
    }

    private fun copyDiagnosticLog() {
        val text = diagnosticView.text?.toString().orEmpty()
        if (text.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Lossless Diagnostic Log", text))
        Toast.makeText(applicationContext, "Copied diagnostic log", Toast.LENGTH_SHORT).show()
    }

    private fun renderCards() {
        listContainer.removeAllViews()
        val cfg = MornyeConfigSync.loadCached(applicationContext)
        for (p in providers) {
            val enabled = MornyeConfigSync.isProviderEnabled(applicationContext, p.id)
            val session = MornyeProvider.getSavedSession(applicationContext, p.id)
            val expMs = MornyeProvider.parseIsoMs(session?.expiresAt)
            val isVerified = session != null && (expMs == 0L || expMs > System.currentTimeMillis())

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#1C1D24", 16)
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }

            // Top row: Name + Toggle
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val nameTv = TextView(this).apply {
                text = p.label
                setTextColor(Color.WHITE)
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
            }
            val subTv = TextView(this).apply {
                text = "${p.note}  •  ${cfg.appVersionOf(p.id)}"
                setTextColor(Color.parseColor("#8E92A4"))
                textSize = 12f
            }
            titleCol.addView(nameTv)
            titleCol.addView(subTv)
            topRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val toggle = Switch(this).apply {
                isChecked = enabled
                setOnCheckedChangeListener { _, checked ->
                    MornyeConfigSync.setProviderEnabled(applicationContext, p.id, checked)
                }
            }
            topRow.addView(toggle)
            card.addView(topRow)

            // Status line
            val statusText = when {
                isVerified && expMs > 0L -> {
                    val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(expMs))
                    "Verified · until $fmt"
                }
                isVerified -> "Verified"
                else -> "Not verified"
            }
            val statusTv = TextView(this).apply {
                text = statusText
                setTextColor(if (isVerified) Color.parseColor("#4ADE80") else Color.parseColor("#F59E0B"))
                textSize = 12.5f
                setPadding(0, dp(8), 0, dp(10))
            }
            card.addView(statusTv)

            // Action buttons row
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val verifyBtn = makePillButton(if (isVerified) "Re-verify" else "Verify", "#3B82F6") {
                startVerification(p)
            }
            btnRow.addView(verifyBtn)

            if (isVerified) {
                btnRow.addView(space(dp(8)))
                btnRow.addView(makePillButton("Test", "#10B981") { testProvider(p) })
                btnRow.addView(space(dp(8)))
                btnRow.addView(makePillButton("Clear", "#374151") {
                    MornyeProvider.clearSession(applicationContext, p.id)
                    setBanner("Cleared ${p.label} session.")
                    renderCards()
                })
            }

            card.addView(btnRow)
            listContainer.addView(card, lp)
        }
    }

    private fun startVerification(p: ProviderMeta) {
        setBanner("Contacting Zarz for ${p.label}...")
        uiScope.launch(Dispatchers.IO) {
            try {
                val cfg = entryPoint.mornyeConfigSync().getConfig(forceRefresh = true)
                val installId = MornyeProvider.getOrCreateInstallId(applicationContext, p.id)
                val appVer = cfg.appVersionOf(p.id)
                val url = "${cfg.zarzBase}/bootstrap?app_version=${MornyeProvider.enc(appVer)}&install_id=${MornyeProvider.enc(installId)}"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", cfg.userAgent)
                    .header("Accept", "application/json")
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(txt) }.getOrNull()
                    if (!resp.isSuccessful || json == null) {
                        runOnUiThread { setBanner("${p.label} bootstrap failed (HTTP ${resp.code})") }
                        return@use
                    }
                    if (MornyeProvider.saveSessionFromJson(applicationContext, p.id, json, installId, keepMissing = false)) {
                        MornyeConfigSync.setProviderEnabled(applicationContext, p.id, true)
                        runOnUiThread {
                            setBanner("${p.label} verified automatically!")
                            renderCards()
                        }
                        return@use
                    }

                    val challengeUrl = json.optString("auth_url", "").trim()
                        .ifBlank { json.optString("challenge_url", "").trim() }
                        .ifBlank {
                            val cid = json.optString("challenge_id", "").trim()
                            if (cid.isNotBlank()) {
                                "${cfg.zarzBase}/challenge?id=${MornyeProvider.enc(cid)}&cb=${MornyeProvider.enc("${cfg.callback}?cb_version=v2grant")}"
                            } else ""
                        }

                    if (challengeUrl.isBlank()) {
                        runOnUiThread { setBanner("${p.label}: Zarz returned no challenge URL.") }
                        return@use
                    }

                    runOnUiThread { openVerifyWebView(p, challengeUrl) }
                }
            } catch (e: Exception) {
                runOnUiThread { setBanner("${p.label} error: ${e.message}") }
            }
        }
    }

    private fun runStarboyDiagnostic() {
        testTrackBtn.isEnabled = false
        setBanner("Resolving \"Starboy\" by \"The Weeknd\" across Mornye & ReZenOnance...")
        diagnosticView.visibility = View.VISIBLE
        copyLogBtn.visibility = View.VISIBLE
        diagnosticView.text = "Running diagnostic for \"Starboy\" - \"The Weeknd\"..."
        uiScope.launch {
            try {
                val mornyeTrace = entryPoint.mornyeProvider().resolveStreamDiagnostic(
                    title = "Starboy",
                    artist = "The Weeknd",
                    expectedDurationSeconds = 230,
                )
                val rezenTrace = entryPoint.rezenOnanceProvider().resolveStreamDiagnostic(
                    title = "Starboy",
                    artist = "The Weeknd",
                    expectedDurationSeconds = 230,
                )
                val apiStream = entryPoint.losslessMusicApi().resolveStream(
                    title = "Starboy",
                    artist = "The Weeknd",
                    expectedDurationSeconds = 230,
                )
                val apiSummary = if (apiStream != null) {
                    val urlSummary = if (apiStream.url.startsWith("data:")) {
                        "${apiStream.url.substringBefore(',')} (length=${apiStream.url.length})"
                    } else {
                        apiStream.url
                    }
                    "\n[LosslessMusicApi.resolveStream]\n" +
                        "  source=${apiStream.sourceName}, mime=${apiStream.mimeType}, " +
                        "${apiStream.bitDepth}-bit/${apiStream.samplingRate}kHz, formatId=${apiStream.formatId}\n" +
                        "  url=$urlSummary"
                } else {
                    "\n[LosslessMusicApi.resolveStream]\n  returned null (coolingDown=${entryPoint.losslessMusicApi().isCoolingDown}, " +
                        "hasActiveMornye=${entryPoint.losslessMusicApi().hasActiveMornyeSources()}, " +
                        "hasActiveReZenOnance=${entryPoint.losslessMusicApi().hasActiveRezenOnance()})"
                }
                diagnosticView.text = "$mornyeTrace\n$rezenTrace\n$apiSummary"
                setBanner(
                    if (apiStream != null) {
                        "Starboy resolved via ${apiStream.sourceName ?: "Lossless"} (${apiStream.bitDepth}-bit/${apiStream.samplingRate}kHz)!"
                    } else {
                        "Starboy did not resolve — check trace below."
                    },
                )
            } catch (e: Exception) {
                diagnosticView.text = "Diagnostic failed: ${e.javaClass.simpleName}: ${e.message}"
                setBanner("Starboy test error: ${e.message}")
            } finally {
                testTrackBtn.isEnabled = true
            }
        }
    }

    private inner class MornyeGrantBridge(private val provider: ProviderMeta) {
        @JavascriptInterface
        fun postMessage(payload: String?) {
            val raw = payload?.trim().orEmpty()
            if (raw.isBlank()) return
            runOnUiThread {
                if (raw.startsWith("gr_")) {
                    closeWebView()
                    exchangeGrant(provider, raw)
                } else {
                    handlePossibleGrant(provider, raw)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun openVerifyWebView(p: ProviderMeta, url: String) {
        closeWebView()
        activeVerifyKind = p.id

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121216"))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#1C1D24"))
        }
        val cancelBtn = makePillButton("Cancel", "#374151") {
            closeWebView()
            setBanner("Verification cancelled.")
        }
        val label = TextView(this).apply {
            text = "Verify ${p.label}"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        topBar.addView(cancelBtn)
        topBar.addView(label)
        overlay.addView(topBar)

        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(MornyeGrantBridge(p), "MornyeGrant")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    val target = url.orEmpty()
                    if (handlePossibleGrant(p, target)) {
                        view?.stopLoading()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    return handlePossibleGrant(p, target)
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return handlePossibleGrant(p, url.orEmpty())
                }
            }
            loadUrl(url)
        }
        overlay.addView(
            webView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        activeWebView = webView
        webOverlay = overlay
        rootFrame.addView(
            overlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private fun handlePossibleGrant(p: ProviderMeta, url: String): Boolean {
        val isGrantScheme = url.startsWith("mornye://") ||
            url.startsWith("spotiflac://") ||
            url.startsWith("gr_") ||
            url.contains("grant=gr_")
        if (!isGrantScheme) return false
        val grant = if (url.startsWith("gr_")) {
            url.trim()
        } else {
            val uri = Uri.parse(url)
            uri.getQueryParameter("grant")
                ?: uri.getQueryParameter("code")
                ?: uri.getQueryParameter("token")
        }
        closeWebView()
        if (grant.isNullOrBlank()) {
            setBanner("${p.label} callback missing grant.")
            return true
        }
        exchangeGrant(p, grant)
        return true
    }

    private fun exchangeGrant(p: ProviderMeta, grant: String) {
        setBanner("Finishing ${p.label} verification...")
        Thread {
            try {
                val cfg = MornyeConfigSync.loadCached(applicationContext)
                val installId = MornyeProvider.getOrCreateInstallId(applicationContext, p.id)
                val appVer = cfg.appVersionOf(p.id)
                val body = JSONObject()
                    .put("grant", grant)
                    .put("install_id", installId)
                    .put("app_version", appVer)
                    .put("platform", cfg.platform)
                    .toString()

                val req = Request.Builder()
                    .url("${cfg.zarzBase}/session/exchange")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("User-Agent", cfg.userAgent)
                    .header("Accept", "application/json")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(txt) }.getOrNull()
                    if (resp.isSuccessful && json != null &&
                        MornyeProvider.saveSessionFromJson(applicationContext, p.id, json, installId, keepMissing = false)
                    ) {
                        MornyeConfigSync.setProviderEnabled(applicationContext, p.id, true)
                        runOnUiThread {
                            setBanner("${p.label} connected!")
                            Toast.makeText(applicationContext, "${p.label} connected!", Toast.LENGTH_SHORT).show()
                            renderCards()
                        }
                    } else {
                        runOnUiThread {
                            setBanner("${p.label} exchange failed (HTTP ${resp.code})")
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { setBanner("${p.label} exchange error: ${e.message}") }
            }
        }.start()
    }

    private fun testProvider(p: ProviderMeta) {
        setBanner("Testing ${p.label} session...")
        Thread {
            try {
                val cfg = MornyeConfigSync.loadCached(applicationContext)
                val session = MornyeProvider.getSavedSession(applicationContext, p.id)
                if (session == null) {
                    runOnUiThread { setBanner("${p.label} is not verified.") }
                    return@Thread
                }
                val body = JSONObject().put("install_id", session.installId).toString()
                val headers = MornyeProvider.signHeaders(cfg, p.id, session, "POST", "/session/refresh", body)
                val reqBuilder = Request.Builder()
                    .url("${cfg.zarzBase}/session/refresh")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Accept", "application/json")
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }

                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(txt) }.getOrNull()
                    if (resp.isSuccessful && json != null) {
                        MornyeProvider.saveSessionFromJson(applicationContext, p.id, json, session.installId, keepMissing = true)
                        runOnUiThread {
                            setBanner("${p.label} session OK (HTTP ${resp.code})!")
                            renderCards()
                        }
                    } else {
                        val err = json?.optString("code", "").orEmpty().ifBlank { "HTTP ${resp.code}" }
                        runOnUiThread { setBanner("${p.label} test failed: $err") }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { setBanner("${p.label} test error: ${e.message}") }
            }
        }.start()
    }

    private fun closeWebView() {
        activeWebView?.destroy()
        activeWebView = null
        webOverlay?.let { rootFrame.removeView(it) }
        webOverlay = null
        activeVerifyKind = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webOverlay != null) {
            closeWebView()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        uiScope.cancel()
        closeWebView()
        super.onDestroy()
    }

    private fun setBanner(msg: String) {
        statusBanner.text = msg
    }

    private fun makePillButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            background = roundedBg(bgHex, 10)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minimumHeight = dp(48)
            minHeight = dp(48)
            minimumWidth = 0
            minWidth = 0
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(hex: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun space(widthPx: Int): View =
        View(this).apply { layoutParams = LinearLayout.LayoutParams(widthPx, 1) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
