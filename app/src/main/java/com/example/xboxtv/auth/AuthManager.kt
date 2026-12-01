package com.example.xboxtv.auth

import android.util.Log
import com.example.xboxtv.api.Http
import com.example.xboxtv.api.HttpException
import com.example.xboxtv.api.optStringOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

open class NotLoggedInException(msg: String = "Login richiesto") : Exception(msg)

/** The MSAL refresh token was rejected (SPA refresh tokens live 24h): the WebView must renew it. */
class LoginExpiredException : NotLoggedInException("Accesso Microsoft scaduto")

/**
 * Token chain (same as the xbox.com web app):
 *   MSAL refresh token --(refresh_token grant)--> MSA access token
 *   --> user.auth.xboxlive.com (user token)
 *   --> xsts.auth.xboxlive.com (XSTS for a relying party)
 *   --> {offering}.gssv-play-prod.xboxlive.com/v2/login/user (gsToken for xCloud)
 *
 * The refresh token, client_id and scopes are captured once from the WebView login.
 */
class AuthManager(private val store: TokenStore, private val client: OkHttpClient) {

    private val mutex = Mutex()
    private val xblMutex = Mutex()
    private val msalMutex = Mutex()

    fun isLoggedIn() = store.isLoggedIn()

    /**
     * Refresh tokens issued to play.xbox.com (a SPA) expire 24h after sign-in and rotation does not
     * extend them, so they are renewed silently through the WebView before that happens.
     */
    fun needsRenewal(): Boolean {
        val m = store.msal ?: return false
        return System.currentTimeMillis() - m.obtainedAtMs > RENEW_AFTER_MS
    }

    /**
     * The default streaming region in the gssv login response follows the caller's public IP.
     * A token cached while e.g. a VPN was on would keep sending sessions to a far region, so the
     * first call of every app process logs in again.
     */
    @Volatile private var gssvRefreshedThisProcess = false

    suspend fun gssv(forceRefresh: Boolean = false): TokenStore.Gssv = mutex.withLock {
        val cached = store.gssv
        if (!forceRefresh && gssvRefreshedThisProcess && cached != null && cached.isValid()) return cached
        val xsts = xsts("http://gssv.xboxlive.com/")
        // Game Pass accounts use "xgpuweb"; free-with-ads accounts use "xgpuwebf2p".
        val offerings = listOfNotNull(cached?.offering, "xgpuweb", "xgpuwebf2p").distinct()
        var lastError: Exception? = null
        for (offering in offerings) {
            try {
                val fresh = loginGssv(xsts.token, offering)
                store.gssv = fresh
                gssvRefreshedThisProcess = true
                Log.i(TAG, "gssv login ok offering=$offering region=${android.net.Uri.parse(fresh.baseUri).host}")
                return fresh
            } catch (e: Exception) {
                Log.w(TAG, "gssv login failed offering=$offering: ${e.message}")
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("login xCloud fallito")
    }

    /** Validates freshly captured MSAL credentials by minting all derived tokens. */
    suspend fun bootstrap() {
        gssv(forceRefresh = true)
        runCatching { xblWeb() }
    }

    suspend fun xblWeb(): TokenStore.Xsts = xblMutex.withLock {
        val cached = store.xblWeb
        if (cached != null && cached.isValid()) return cached
        val fresh = xsts("http://xboxlive.com")
        store.xblWeb = fresh
        fresh
    }

    /** Long-lived MSA token sent to `/connect` when the session is ReadyToConnect. */
    suspend fun transferToken(): String {
        val res = msalRefresh(TRANSFER_SCOPE)
        return res.optStringOrNull("access_token") ?: throw IllegalStateException("transfer token mancante")
    }

    // ---------------------------------------------------------------------------------------

    /** Serialized: MSAL rotates the refresh token on every redemption. */
    private suspend fun msalRefresh(scope: String): JSONObject = msalMutex.withLock { msalRefreshLocked(scope) }

    private suspend fun msalRefreshLocked(scope: String): JSONObject {
        val msal = store.msal ?: throw NotLoggedInException()
        val form = mapOf(
            "client_id" to msal.clientId,
            "grant_type" to "refresh_token",
            "refresh_token" to msal.refreshToken,
            "scope" to scope,
        ).entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val text = try {
            Http.request(
                client, msal.tokenUrl, "POST", form, Http.FORM,
                // MSAL.js refresh tokens are SPA tokens: they must be redeemed cross-origin.
                headers = mapOf("Origin" to msal.origin, "Referer" to "${msal.origin}/"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "msal refresh failed for scope=$scope: ${e.message}")
            if (e is HttpException && e.body.contains("invalid_grant")) throw LoginExpiredException()
            throw e
        }
        val json = Http.parseObject(text)
        json.optStringOrNull("refresh_token")?.let { rotated ->
            store.msal = msal.copy(refreshToken = rotated)
        }
        return json
    }

    private suspend fun userToken(): String {
        val scope = store.msal?.xblScope ?: DEFAULT_XBL_SCOPE
        val access = msalRefresh(scope).optStringOrNull("access_token")
            ?: throw IllegalStateException("access token xboxlive mancante")
        val body = JSONObject()
            .put("Properties", JSONObject()
                .put("AuthMethod", "RPS")
                .put("SiteName", "user.auth.xboxlive.com")
                .put("RpsTicket", "d=$access"))
            .put("RelyingParty", "http://auth.xboxlive.com")
            .put("TokenType", "JWT")
        val text = Http.request(
            client, "https://user.auth.xboxlive.com/user/authenticate", "POST", body.toString(),
            headers = mapOf("x-xbl-contract-version" to "1", "Accept" to "application/json"),
        )
        return Http.parseObject(text).getString("Token")
    }

    private suspend fun xsts(relyingParty: String): TokenStore.Xsts {
        val user = userToken()
        val body = JSONObject()
            .put("Properties", JSONObject()
                .put("SandboxId", "RETAIL")
                .put("UserTokens", JSONArray().put(user)))
            .put("RelyingParty", relyingParty)
            .put("TokenType", "JWT")
        val text = Http.request(
            client, "https://xsts.auth.xboxlive.com/xsts/authorize", "POST", body.toString(),
            headers = mapOf("x-xbl-contract-version" to "1", "Accept" to "application/json"),
        )
        return parseXsts(Http.parseObject(text))
    }

    private suspend fun loginGssv(xstsToken: String, offering: String): TokenStore.Gssv {
        val body = JSONObject().put("token", xstsToken).put("offeringId", offering)
        val base = "https://$offering.gssv-play-prod.xboxlive.com"
        val text = Http.request(
            client, "$base/v2/login/user", "POST", body.toString(),
            headers = mapOf(
                "x-gssv-client" to "XboxComBrowser",
                "Cache-Control" to "no-store, must-revalidate, no-cache",
            ),
        )
        return parseGssv(Http.parseObject(text), offering)
    }

    companion object {
        private const val TAG = "XboxTvAuth"
        const val TRANSFER_SCOPE =
            "service::http://Passport.NET/purpose::PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN"
        /** Renew well before the 24h SPA refresh-token limit. */
        const val RENEW_AFTER_MS = 20L * 3600_000
        const val DEFAULT_XBL_SCOPE = "xboxlive.signin openid profile offline_access"

        fun parseXsts(o: JSONObject): TokenStore.Xsts {
            val xui = o.getJSONObject("DisplayClaims").getJSONArray("xui").getJSONObject(0)
            val exp = o.optStringOrNull("NotAfter")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                ?: (System.currentTimeMillis() + 3_600_000)
            return TokenStore.Xsts(
                token = o.getString("Token"),
                userHash = xui.getString("uhs"),
                expiresAtMs = exp,
                gamertag = xui.optStringOrNull("gtg"),
                xuid = xui.optStringOrNull("xid"),
            )
        }

        /** Parses a `/v2/login/user` response. */
        fun parseGssv(o: JSONObject, offeringHint: String): TokenStore.Gssv {
            val regions = o.optJSONObject("offeringSettings")?.optJSONArray("regions") ?: JSONArray()
            var base: String? = null
            for (i in 0 until regions.length()) {
                val r = regions.getJSONObject(i)
                if (r.optBoolean("isDefault")) base = r.optStringOrNull("baseUri")
            }
            if (base == null && regions.length() > 0) base = regions.getJSONObject(0).optStringOrNull("baseUri")
            val offering = when {
                base?.contains("xgpuwebf2p") == true -> "xgpuwebf2p"
                base?.contains("xgpuweb") == true -> "xgpuweb"
                else -> offeringHint
            }
            val duration = o.optLong("durationInSeconds", 3600)
            return TokenStore.Gssv(
                token = o.getString("gsToken"),
                expiresAtMs = System.currentTimeMillis() + duration * 1000,
                offering = offering,
                market = o.optString("market", "US"),
                baseUri = (base ?: "https://$offering.gssv-play-prod.xboxlive.com").trimEnd('/'),
                regionsJson = regions.toString(),
            )
        }
    }
}
