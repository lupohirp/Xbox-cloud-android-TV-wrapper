package com.example.xboxtv.auth

import android.content.Context
import org.json.JSONObject

/**
 * Persists the tokens captured from play.xbox.com (and refreshed natively).
 *
 * - msal: refresh token + client_id + token endpoint used by the xbox.com web app (MSAL.js).
 * - gssv: xCloud streaming token (`gsToken`) + region list returned by `/v2/login/user`.
 * - xblWeb: XSTS token for `http://xboxlive.com` (profile, titlehub, achievements).
 */
class TokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("xbox_tokens", Context.MODE_PRIVATE)

    data class Msal(
        val tokenUrl: String,
        val clientId: String,
        val refreshToken: String,
        val xblScope: String?,
        val origin: String,
        /** When this refresh-token lineage was issued by an interactive/silent sign-in. */
        val obtainedAtMs: Long = System.currentTimeMillis(),
    )

    data class Gssv(
        val token: String,
        val expiresAtMs: Long,
        val offering: String,
        val market: String,
        val baseUri: String,
        val regionsJson: String,
    ) {
        fun isValid(marginMs: Long = 120_000) = System.currentTimeMillis() + marginMs < expiresAtMs
    }

    data class Xsts(
        val token: String,
        val userHash: String,
        val expiresAtMs: Long,
        val gamertag: String?,
        val xuid: String?,
    ) {
        fun authHeader() = "XBL3.0 x=$userHash;$token"
        fun isValid(marginMs: Long = 120_000) = System.currentTimeMillis() + marginMs < expiresAtMs
    }

    var msal: Msal?
        get() = prefs.getString("msal", null)?.let {
            runCatching {
                val o = JSONObject(it)
                Msal(
                    o.getString("tokenUrl"), o.getString("clientId"), o.getString("refreshToken"),
                    o.optString("xblScope").ifEmpty { null }, o.optString("origin", "https://www.xbox.com"),
                    o.optLong("obtainedAtMs", 0L),
                )
            }.getOrNull()
        }
        set(v) {
            prefs.edit().apply {
                if (v == null) remove("msal") else putString(
                    "msal",
                    JSONObject()
                        .put("tokenUrl", v.tokenUrl).put("clientId", v.clientId)
                        .put("refreshToken", v.refreshToken).put("xblScope", v.xblScope ?: "")
                        .put("origin", v.origin).put("obtainedAtMs", v.obtainedAtMs).toString()
                )
            }.apply()
        }

    var gssv: Gssv?
        get() = prefs.getString("gssv", null)?.let {
            runCatching {
                val o = JSONObject(it)
                Gssv(
                    o.getString("token"), o.getLong("expiresAtMs"), o.getString("offering"),
                    o.optString("market", "US"), o.getString("baseUri"), o.optString("regions", "[]"),
                )
            }.getOrNull()
        }
        set(v) {
            prefs.edit().apply {
                if (v == null) remove("gssv") else putString(
                    "gssv",
                    JSONObject()
                        .put("token", v.token).put("expiresAtMs", v.expiresAtMs)
                        .put("offering", v.offering).put("market", v.market)
                        .put("baseUri", v.baseUri).put("regions", v.regionsJson).toString()
                )
            }.apply()
        }

    var xblWeb: Xsts?
        get() = prefs.getString("xblWeb", null)?.let {
            runCatching {
                val o = JSONObject(it)
                Xsts(
                    o.getString("token"), o.getString("uhs"), o.getLong("expiresAtMs"),
                    o.optString("gamertag").ifEmpty { null }, o.optString("xuid").ifEmpty { null },
                )
            }.getOrNull()
        }
        set(v) {
            prefs.edit().apply {
                if (v == null) remove("xblWeb") else putString(
                    "xblWeb",
                    JSONObject()
                        .put("token", v.token).put("uhs", v.userHash).put("expiresAtMs", v.expiresAtMs)
                        .put("gamertag", v.gamertag ?: "").put("xuid", v.xuid ?: "").toString()
                )
            }.apply()
        }

    fun isLoggedIn() = msal != null && gssv != null

    fun clear() = prefs.edit().clear().apply()
}
