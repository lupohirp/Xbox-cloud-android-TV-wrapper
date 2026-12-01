package com.example.xboxtv.auth

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.launch
import androidx.webkit.WebViewFeature
import com.example.xboxtv.XboxTvApp
import com.example.xboxtv.api.optStringOrNull
import com.example.xboxtv.ui.HomeActivity
import org.json.JSONObject

/**
 * Microsoft login through play.xbox.com in a WebView. The page's own MSAL/XSTS/gssv requests
 * are observed (login_capture.js) and their tokens stored for the native client.
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var banner: TextView
    private var finished = false
    /** Silent renewal of an expired/expiring sign-in: keep the page hidden unless input is needed. */
    private var renew = false
    private var cover: TextView? = null
    /** True once a refresh token newer than the stored one was obtained in this activity. */
    private var msalFresh = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(true)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#101010")) }
        webView = WebView(this)
        banner = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#E6107C10"))
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(32, 16, 32, 16)
            gravity = Gravity.CENTER
            text = "Accedi con il tuo account Microsoft. L'app continuerà da sola appena l'accesso è completato."
        }
        root.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        renew = intent.getBooleanExtra(EXTRA_RENEW, false) && XboxTvApp.instance.tokenStore.msal != null
        if (renew) {
            cover = TextView(this).apply {
                setBackgroundColor(Color.parseColor("#0E0F11"))
                setTextColor(Color.WHITE)
                textSize = 22f
                gravity = Gravity.CENTER
                text = "Rinnovo dell'accesso a Xbox…"
            }
            root.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root.postDelayed({ revealLogin("Accesso scaduto: accedi di nuovo con il tuo account Microsoft.") }, RENEW_TIMEOUT_MS)
        }
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = DESKTOP_UA
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(Bridge(), "XboxTvAuth")

        val script = (if (renew) "window.__xboxTvRenew = true;\n" else "") +
            assets.open("login_capture.js").bufferedReader().use { it.readText() }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("https://*.xbox.com"))
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                // The page navigated to the Microsoft sign-in form: the silent renewal is not possible.
                val host = Uri.parse(url).host.orEmpty()
                if (renew && (host.startsWith("login.live.com") || host.startsWith("login.microsoftonline.com"))) {
                    revealLogin("Accesso scaduto: accedi di nuovo con il tuo account Microsoft.")
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                    Uri.parse(url).host?.endsWith("xbox.com") == true
                ) {
                    view.evaluateJavascript(script, null)
                }
            }
        }
        webView.loadUrl("https://play.xbox.com/")
        webView.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    private fun onCaptured(kind: String, url: String, reqBody: String, respText: String, origin: String) {
        val app = XboxTvApp.instance
        val store = app.tokenStore
        try {
            when (kind) {
                "msal" -> {
                    val resp = JSONObject(respText)
                    val req = parseForm(reqBody)
                    val clientId = req["client_id"] ?: return
                    val refresh = resp.optStringOrNull("refresh_token") ?: req["refresh_token"] ?: return
                    val scope = req["scope"].orEmpty()
                    val prev = store.msal
                    val xblScope = scope.takeIf { it.contains("xboxlive", ignoreCase = true) } ?: prev?.xblScope
                    val freshGrant = req["grant_type"] != "refresh_token"
                    store.msal = TokenStore.Msal(
                        url.substringBefore('?'), clientId, refresh, xblScope, origin,
                        obtainedAtMs = if (freshGrant || prev == null) System.currentTimeMillis() else prev.obtainedAtMs,
                    )
                    if (freshGrant) msalFresh = true
                    Log.i(TAG, "captured MSAL token (client=$clientId scope=$scope grant=${req["grant_type"]})")
                }
                "xsts" -> {
                    val req = JSONObject(reqBody.ifBlank { "{}" })
                    val rp = req.optString("RelyingParty")
                    if (rp == "http://xboxlive.com") {
                        store.xblWeb = AuthManager.parseXsts(JSONObject(respText))
                    }
                    Log.i(TAG, "captured XSTS for $rp")
                }
                "gssv" -> {
                    val offering = Uri.parse(url).host?.substringBefore('.') ?: "xgpuweb"
                    store.gssv = AuthManager.parseGssv(JSONObject(respText), offering)
                    Log.i(TAG, "captured gssv token offering=$offering")
                }
                "user" -> Log.i(TAG, "user.auth request: ${reqBody.take(160)}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "capture $kind failed: ${e.message}")
        }
        if (!finished && store.isLoggedIn() && (!renew || msalFresh)) {
            finished = true
            banner.text = "Accesso completato ✓"
            banner.postDelayed({
                startActivity(Intent(this, HomeActivity::class.java))
                finish()
            }, 600)
        }
    }

    private fun parseForm(body: String): Map<String, String> =
        body.split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else Uri.decode(it.substring(0, i)) to Uri.decode(it.substring(i + 1).replace('+', ' '))
        }.toMap()

    private var bootstrapping = false

    /** MSAL.js cache entry found in localStorage: mint gssv/XSTS natively and continue. */
    private fun onMsalCache(clientId: String, refreshToken: String, realm: String, origin: String) {
        if (finished || bootstrapping) return
        val store = XboxTvApp.instance.tokenStore
        val previous = store.msal
        // In renew mode the stale tokens were dropped from the page cache: whatever shows up now is
        // new. Otherwise ignore the token we already know (it is the expired one).
        if (previous?.refreshToken == refreshToken) return
        val tenant = if (realm.isBlank() || realm == MSA_CONSUMERS_TENANT) "consumers" else realm
        store.msal = TokenStore.Msal(
            tokenUrl = "https://login.microsoftonline.com/$tenant/oauth2/v2.0/token",
            clientId = clientId,
            refreshToken = refreshToken,
            xblScope = store.msal?.xblScope ?: "xboxlive.signin openid profile offline_access",
            origin = origin,
            obtainedAtMs = System.currentTimeMillis(),
        )
        bootstrapping = true
        banner.text = "Account trovato, collegamento a Xbox Cloud Gaming…"
        lifecycleScope.launch {
            try {
                XboxTvApp.instance.auth.bootstrap()
                Log.i(TAG, "bootstrap ok, offering=${store.gssv?.offering}")
                finished = true
                banner.text = "Accesso completato ✓"
                startActivity(Intent(this@LoginActivity, HomeActivity::class.java))
                finish()
            } catch (e: Exception) {
                Log.w(TAG, "bootstrap failed: ${e.message}")
                bootstrapping = false
                // An old token surfacing from the page cache while MSAL.js is still renewing:
                // keep waiting for the fresh one (the timeout shows the login page if none comes).
                if (renew && e is LoginExpiredException) return@launch
                revealLogin("Accedi con il tuo account Microsoft (${e.message?.take(80)})")
            }
        }
    }

    /** Shows the play.xbox.com page so the user can sign in interactively. */
    private fun revealLogin(message: String) {
        if (finished || isDestroyed) return
        cover?.let { (it.parent as? ViewGroup)?.removeView(it) }
        cover = null
        banner.text = message
        webView.requestFocus()
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onCapture(kind: String, url: String, reqBody: String, respText: String, origin: String) {
            runOnUiThread { onCaptured(kind, url, reqBody, respText, origin) }
        }

        @JavascriptInterface
        fun onMsalCache(clientId: String, refreshToken: String, environment: String, realm: String, origin: String) {
            runOnUiThread { this@LoginActivity.onMsalCache(clientId, refreshToken, realm, origin) }
        }
    }

    companion object {
        private const val TAG = "XboxTvAuth"
        private const val EXTRA_RENEW = "renew"
        private const val RENEW_TIMEOUT_MS = 25_000L

        /** Renews the Microsoft sign-in silently (falls back to the login page if needed). */
        fun renewIntent(context: android.content.Context) =
            Intent(context, LoginActivity::class.java).putExtra(EXTRA_RENEW, true)
        private const val MSA_CONSUMERS_TENANT = "9188040d-6c67-4c5b-b112-36a304b66dad"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
    }
}
