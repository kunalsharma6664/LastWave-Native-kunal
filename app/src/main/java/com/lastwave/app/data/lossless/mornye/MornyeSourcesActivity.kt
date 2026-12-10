package com.lastwave.app.data.lossless.mornye

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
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

    private data class ProviderMeta(val id: String, val label: String, val note: String)

    private val providers = listOf(
        ProviderMeta("qobuz", "Qobuz", "Hi-Res 24-bit & CD FLAC"),
        ProviderMeta("tidal", "Tidal", "Hi-Res & CD FLAC (DASH / BTS)"),
        ProviderMeta("apple", "Apple Music", "ALAC Lossless & Dolby Atmos"),
        ProviderMeta("amazon", "Amazon Music", "Ultra HD FLAC & Dolby Atmos"),
        ProviderMeta("deezer", "Deezer", "CD 16-bit FLAC"),
        ProviderMeta("resonance", "Resonance", "Custom lossless source"),
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private lateinit var rootFrame: FrameLayout
    private lateinit var listContainer: LinearLayout
    private lateinit var statusBanner: TextView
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
            setPadding(0, 0, 0, dp(12))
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
        headerRow.addView(titleView)
        mainCol.addView(headerRow)

        statusBanner = TextView(this).apply {
            text = "Toggle the sources you want and tap Verify one by one."
            setTextColor(Color.parseColor("#B0B3C2"))
            textSize = 13f
            setPadding(0, 0, 0, dp(14))
        }
        mainCol.addView(statusBanner)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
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
        Thread {
            try {
                val cfg = MornyeConfigSync.loadCached(applicationContext)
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
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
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
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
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
        if (!url.startsWith("mornye://") && !url.startsWith("spotiflac://")) return false
        val uri = Uri.parse(url)
        val grant = uri.getQueryParameter("grant") ?: uri.getQueryParameter("code")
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
            minimumHeight = 0
            minHeight = 0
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
