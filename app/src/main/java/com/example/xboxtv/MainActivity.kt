package com.example.xboxtv

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Fullscreen Android TV WebView wrapper for Xbox Cloud Gaming (`https://play.xbox.com`)
 * with native Gamepad API focus/input handling and forced 1080p stream & viewport scaling.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var isDocumentStartScriptRegistered = false
    private var pendingPermissionRequest: PermissionRequest? = null
    private var lastBackPressedTime = 0L

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val pending = pendingPermissionRequest ?: return@registerForActivityResult
        pendingPermissionRequest = null

        val allowedResources = filterAllowedResources(
            resources = pending.resources,
            allowAudioCapture = isGranted
        )
        if (allowedResources.isNotEmpty()) {
            pending.grant(allowedResources)
        } else {
            pending.deny()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)

        configureWebView()
        configureBackNavigation()
        hideSystemBars()

        if (savedInstanceState == null) {
            webView.loadUrl(XBOX_CLOUD_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }

        ensureWebViewFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
        }
        hideSystemBars()
        ensureWebViewFocus()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        if (::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        pendingPermissionRequest?.deny()
        pendingPermissionRequest = null
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            ensureWebViewFocus()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        applyInitialWebViewScale()
        ensureWebViewFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isGamepadSource(event.source)) {
            ensureWebViewFocus()
        }

        // Prevent controller B button (which Android often maps to KEYCODE_BACK with
        // SOURCE_GAMEPAD/SOURCE_JOYSTICK or FLAG_FALLBACK) from leaving the game or exiting.
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            (isGamepadSource(event.source) || (event.flags and KeyEvent.FLAG_FALLBACK) != 0)
        ) {
            ensureWebViewFocus()
            return true
        }

        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (isGamepadSource(ev.source)) {
            ensureWebViewFocus()
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#101010"))
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isHorizontalScrollBarEnabled = false
        webView.isVerticalScrollBarEnabled = false

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = DESKTOP_USER_AGENT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
        }

        applyInitialWebViewScale()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                XCLOUD_1080P_SCRIPT,
                setOf("https://*.xbox.com")
            )
            isDocumentStartScriptRegistered = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // Keep Microsoft OAuth (login.live.com, login.microsoftonline.com) inside the WebView.
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isDocumentStartScriptRegistered && isXboxOrigin(url)) {
                    view?.evaluateJavascript(XCLOUD_1080P_SCRIPT, null)
                }
                ensureWebViewFocus()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                val permissionRequest = request ?: return
                runOnUiThread {
                    handleWebPermissionRequest(permissionRequest)
                }
            }
        }
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val requested = request.resources ?: emptyArray()
        val needsAudioCapture = requested.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)

        if (needsAudioCapture && !hasRecordAudioPermission()) {
            pendingPermissionRequest?.deny()
            pendingPermissionRequest = request
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        val allowedResources = filterAllowedResources(
            resources = requested,
            allowAudioCapture = hasRecordAudioPermission()
        )
        if (allowedResources.isNotEmpty()) {
            request.grant(allowedResources)
        } else {
            request.deny()
        }
    }

    private fun filterAllowedResources(
        resources: Array<String>?,
        allowAudioCapture: Boolean
    ): Array<String> {
        if (resources == null) return emptyArray()
        return resources.filter { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> allowAudioCapture
                else -> false
            }
        }.toTypedArray()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun applyInitialWebViewScale() {
        val widthPixels = resources.displayMetrics.widthPixels
        val scalePercent = ((widthPixels * 100) / TARGET_VIEWPORT_WIDTH).coerceAtLeast(1)
        webView.setInitialScale(scalePercent)
    }

    private fun configureBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastBackPressedTime <= BACK_PRESS_EXIT_WINDOW_MS) {
                            finish()
                        } else {
                            lastBackPressedTime = now
                            Toast.makeText(
                                this@MainActivity,
                                R.string.press_back_again_to_exit,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        )
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun ensureWebViewFocus() {
        if (::webView.isInitialized && !webView.hasFocus()) {
            webView.requestFocus()
        }
    }

    private fun isGamepadSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    private fun isXboxOrigin(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == "xbox.com" || host.endsWith(".xbox.com"))
    }

    companion object {
        private const val XBOX_CLOUD_URL = "https://play.xbox.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        private const val TARGET_VIEWPORT_WIDTH = 1920
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2_000L

        private val XCLOUD_1080P_SCRIPT = """
            (function() {
                if (window.__xboxTv1080pInjected) return;
                window.__xboxTv1080pInjected = true;

                try {
                    Object.defineProperty(window, 'devicePixelRatio', {
                        get: function() { return 1; },
                        configurable: true
                    });
                } catch (e) {}

                var screenProps = {
                    width: 1920,
                    height: 1080,
                    availWidth: 1920,
                    availHeight: 1080
                };

                function overrideScreenProps(target) {
                    if (!target) return;
                    Object.keys(screenProps).forEach(function(prop) {
                        try {
                            Object.defineProperty(target, prop, {
                                get: function() { return screenProps[prop]; },
                                configurable: true
                            });
                        } catch (e) {}
                    });
                }

                overrideScreenProps(window.screen);
                if (typeof Screen !== 'undefined' && Screen.prototype) {
                    overrideScreenProps(Screen.prototype);
                }

                var VIEWPORT_CONTENT = 'width=1920, user-scalable=no';
                var STYLE_ID = 'xbox-tv-1080p-style';

                function applyViewportAndStyle() {
                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head) return;

                    var meta = head.querySelector('meta[name="viewport"]');
                    if (!meta) {
                        meta = document.createElement('meta');
                        meta.setAttribute('name', 'viewport');
                        meta.setAttribute('content', VIEWPORT_CONTENT);
                        head.appendChild(meta);
                    } else if (meta.getAttribute('content') !== VIEWPORT_CONTENT) {
                        meta.setAttribute('content', VIEWPORT_CONTENT);
                    }

                    if (!document.getElementById(STYLE_ID)) {
                        var style = document.createElement('style');
                        style.id = STYLE_ID;
                        style.textContent =
                            'video { ' +
                            'width: 100vw !important; ' +
                            'height: 100vh !important; ' +
                            'max-width: 100vw !important; ' +
                            'max-height: 100vh !important; ' +
                            'object-fit: contain !important; ' +
                            '}';
                        head.appendChild(style);
                    }
                }

                applyViewportAndStyle();

                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', applyViewportAndStyle, { once: true });
                }

                var observerTarget = document.documentElement;
                if (observerTarget && typeof MutationObserver !== 'undefined') {
                    var observer = new MutationObserver(function() {
                        applyViewportAndStyle();
                    });
                    observer.observe(observerTarget, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['content']
                    });
                }
            })();
        """.trimIndent()
    }
}
