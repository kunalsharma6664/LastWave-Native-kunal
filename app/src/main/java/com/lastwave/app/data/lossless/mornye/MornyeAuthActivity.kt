package com.lastwave.app.data.lossless.mornye

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Invisible receiver for `spotiflac://session-grant?grant=...&state=...`
 * callbacks when Zarz requests a one-time browser verification.
 */
class MornyeAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data: Uri? = intent?.data
        if (data == null) {
            finish()
            return
        }
        val grant = data.getQueryParameter("grant") ?: data.getQueryParameter("code")
        val state = data.getQueryParameter("state")
        if (grant.isNullOrBlank() || state.isNullOrBlank()) {
            toast("Mornye verification link missing grant")
            finish()
            return
        }

        val appCtx = applicationContext
        Thread {
            try {
                val prefs = appCtx.getSharedPreferences(MornyeConfigSync.PREFS_NAME, MODE_PRIVATE)
                val kind = MornyeConfig.ALL_PROVIDERS.firstOrNull { k ->
                    prefs.getString("pending_state_$k", null) == state
                } ?: if (MornyeProvider.getSavedSession(appCtx, "qobuz") == null) "qobuz" else "tidal"

                val cfg = MornyeConfigSync.loadCached(appCtx)
                val appVer = cfg.appVersionOf(kind)
                val installId = MornyeProvider.getOrCreateInstallId(appCtx, kind)

                val client = OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(12, TimeUnit.SECONDS)
                    .build()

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

                client.newCall(req).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(txt) }.getOrNull()
                    if (resp.isSuccessful && json != null &&
                        MornyeProvider.saveSessionFromJson(appCtx, kind, json, installId, keepMissing = false)
                    ) {
                        MornyeConfigSync.setProviderEnabled(appCtx, kind, true)
                        toast("Mornye $kind connected!")
                    } else {
                        Log.w("MornyeAuthActivity", "Exchange failed HTTP ${resp.code}: $txt")
                        toast("Mornye $kind verification failed (${resp.code})")
                    }
                }
            } catch (e: Exception) {
                Log.w("MornyeAuthActivity", "Exchange error: ${e.message}")
                toast("Mornye error: ${e.message}")
            } finally {
                runOnUiThread { finish() }
            }
        }.start()
    }

    private fun toast(message: String) {
        runOnUiThread {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}
