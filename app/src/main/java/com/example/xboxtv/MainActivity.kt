package com.example.xboxtv

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.Locale

/**
 * Fullscreen Android TV WebView wrapper for Xbox Cloud Gaming (`https://play.xbox.com`)
 * with native Gamepad API focus/input handling, Windows Desktop Client Hints, and
 * auto-selected stream resolution (720p/1080p/1440p) applied dynamically in-game.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var activeStreamProfile: StreamProfile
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
            webView.removeJavascriptInterface(BRIDGE_NAME)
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
        if (::webView.isInitialized && ::activeStreamProfile.isInitialized) {
            val menuScale = computeViewportScale(TARGET_MENU_VIEWPORT_WIDTH)
            val gameScale = computeViewportScale(activeStreamProfile.width)
            webView.evaluateJavascript(
                "window.__xboxTvConfig = { " +
                    "menuWidth: $TARGET_MENU_VIEWPORT_WIDTH, " +
                    "menuScale: '$menuScale', " +
                    "gameWidth: ${activeStreamProfile.width}, " +
                    "gameScale: '$gameScale' " +
                    "}; " +
                    "window.__xboxTvSyncMode && window.__xboxTvSyncMode();",
                null
            )
        }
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
        activeStreamProfile = determineAutoStreamProfile()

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

        configureDesktopUserAgentMetadata()

        // Let Chromium honor dynamic <meta name="viewport"> switching between Menu Mode
        // (1280px TV-readable UI) and In-Game Mode (auto-selected 720p/1080p/1440p).
        webView.setInitialScale(0)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(XboxTvBridge(), BRIDGE_NAME)

        val xcloudScript = buildXCloudScript(activeStreamProfile)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                xcloudScript,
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
                    view?.evaluateJavascript(buildXCloudScript(activeStreamProfile), null)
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

    private fun determineAutoStreamProfile(): StreamProfile {
        val (panelWidth, panelHeight) = getPhysicalDisplaySize()
        val (downMbps, isEthernet) = getNetworkBandwidthInfo()

        return when {
            panelWidth > 1920 &&
                panelHeight > 1080 &&
                supportsHardwareAvc(2560, 1440, 60.0) &&
                ((downMbps != null && downMbps >= MIN_MBPS_FOR_1440P) || (downMbps == null && isEthernet)) ->
                PROFILE_1440P

            panelWidth >= 1920 &&
                panelHeight >= 1080 &&
                supportsHardwareAvc(1920, 1080, 60.0) &&
                (downMbps == null || downMbps >= MIN_MBPS_FOR_1080P) ->
                PROFILE_1080P

            else -> PROFILE_720P
        }
    }

    private fun getPhysicalDisplaySize(): Pair<Int, Int> {
        display?.mode?.let { mode ->
            return maxOf(mode.physicalWidth, mode.physicalHeight) to
                minOf(mode.physicalWidth, mode.physicalHeight)
        }
        val bounds = windowManager.currentWindowMetrics.bounds
        return maxOf(bounds.width(), bounds.height()) to
            minOf(bounds.width(), bounds.height())
    }

    private fun supportsHardwareAvc(width: Int, height: Int, fps: Double): Boolean {
        return try {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            codecs.any { info ->
                if (info.isEncoder || !info.isHardwareAccelerated || info.isSoftwareOnly) {
                    return@any false
                }
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                    return@any false
                }
                try {
                    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    caps.videoCapabilities?.areSizeAndRateSupported(width, height, fps) == true
                } catch (_: Exception) {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun getNetworkBandwidthInfo(): Pair<Int?, Boolean> {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val downMbps = caps?.linkDownstreamBandwidthKbps
                ?.takeIf { it > 0 }
                ?.div(1000)
            val isEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            downMbps to isEthernet
        } catch (_: Exception) {
            null to false
        }
    }

    private fun configureDesktopUserAgentMetadata() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return

        val brands = listOf(
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Microsoft Edge")
                .setMajorVersion("131")
                .setFullVersion("131.0.0.0")
                .build(),
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Chromium")
                .setMajorVersion("131")
                .setFullVersion("131.0.0.0")
                .build(),
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Not_A Brand")
                .setMajorVersion("24")
                .setFullVersion("24.0.0.0")
                .build()
        )

        val metadata = UserAgentMetadata.Builder()
            .setBrandVersionList(brands)
            .setFullVersion("131.0.0.0")
            .setPlatform("Windows")
            .setPlatformVersion("10.0.0")
            .setArchitecture("x86")
            .setBitness(64)
            .setModel("")
            .setMobile(false)
            .build()

        WebSettingsCompat.setUserAgentMetadata(webView.settings, metadata)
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

    private fun computeViewportScale(targetWidth: Int): String {
        val dm = resources.displayMetrics
        val dpWidth = dm.widthPixels / dm.density
        val scale = (dpWidth / targetWidth.toFloat()).coerceIn(0.25f, 3.0f)
        return String.format(Locale.US, "%.4f", scale)
    }

    private fun buildXCloudScript(profile: StreamProfile): String {
        val menuScale = computeViewportScale(TARGET_MENU_VIEWPORT_WIDTH)
        val gameScale = computeViewportScale(profile.width)

        return """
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
                    width: ${profile.width},
                    height: ${profile.height},
                    availWidth: ${profile.width},
                    availHeight: ${profile.height},
                    colorDepth: 24,
                    pixelDepth: 24
                };

                function overrideProps(target, props) {
                    if (!target) return;
                    Object.keys(props).forEach(function(prop) {
                        try {
                            Object.defineProperty(target, prop, {
                                get: function() { return props[prop]; },
                                configurable: true
                            });
                        } catch (e) {}
                    });
                }

                overrideProps(window.screen, screenProps);
                if (typeof Screen !== 'undefined' && Screen.prototype) {
                    overrideProps(Screen.prototype, screenProps);
                }

                var navProps = {
                    platform: 'Win32',
                    maxTouchPoints: 0
                };
                overrideProps(window.navigator, navProps);
                if (typeof Navigator !== 'undefined' && Navigator.prototype) {
                    overrideProps(Navigator.prototype, navProps);
                }

                window.__xboxTvConfig = {
                    menuWidth: $TARGET_MENU_VIEWPORT_WIDTH,
                    menuScale: '$menuScale',
                    gameWidth: ${profile.width},
                    gameScale: '$gameScale'
                };

                var STYLE_ID = 'xbox-tv-1080p-style';
                var lastReportedRes = '';
                var syncTimer = null;

                function isWebRtcVideo(v) {
                    return v != null && v.srcObject != null;
                }

                function isInGame() {
                    if (window.location.pathname.indexOf('/launch/') !== -1) {
                        return true;
                    }
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        if (isWebRtcVideo(videos[i])) {
                            return true;
                        }
                    }
                    return false;
                }

                function attachVideoListeners() {
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        (function(v) {
                            if (v.__xboxTvTracked) return;
                            v.__xboxTvTracked = true;

                            function reportResolution() {
                                if (!isWebRtcVideo(v)) return;
                                if (v.videoWidth > 0 && v.videoHeight > 0) {
                                    var res = v.videoWidth + 'x' + v.videoHeight;
                                    if (res !== lastReportedRes) {
                                        lastReportedRes = res;
                                        if (window.$BRIDGE_NAME && window.$BRIDGE_NAME.onStreamInfo) {
                                            window.$BRIDGE_NAME.onStreamInfo(v.videoWidth, v.videoHeight);
                                        }
                                    }
                                    syncViewportMode();
                                }
                            }

                            v.addEventListener('loadedmetadata', reportResolution);
                            v.addEventListener('resize', reportResolution);
                            v.addEventListener('playing', reportResolution);
                            reportResolution();
                        })(videos[i]);
                    }
                }

                function syncViewportMode() {
                    attachVideoListeners();

                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head) return;

                    var cfg = window.__xboxTvConfig || {
                        menuWidth: $TARGET_MENU_VIEWPORT_WIDTH,
                        menuScale: '$menuScale',
                        gameWidth: ${profile.width},
                        gameScale: '$gameScale'
                    };
                    var inGame = isInGame();
                    if (!inGame) {
                        lastReportedRes = '';
                    }

                    var targetContent = inGame
                        ? ('width=' + cfg.gameWidth + ', initial-scale=' + cfg.gameScale + ', minimum-scale=' + cfg.gameScale + ', maximum-scale=' + cfg.gameScale + ', user-scalable=no')
                        : ('width=' + cfg.menuWidth + ', initial-scale=' + cfg.menuScale + ', minimum-scale=' + cfg.menuScale + ', maximum-scale=' + cfg.menuScale + ', user-scalable=no');

                    var meta = head.querySelector('meta[name="viewport"]');
                    if (!meta) {
                        meta = document.createElement('meta');
                        meta.setAttribute('name', 'viewport');
                        meta.setAttribute('content', targetContent);
                        head.appendChild(meta);
                    } else if (meta.getAttribute('content') !== targetContent) {
                        meta.setAttribute('content', targetContent);
                    }

                    var existingStyle = document.getElementById(STYLE_ID);
                    if (inGame) {
                        if (!existingStyle) {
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
                    } else if (existingStyle && existingStyle.parentNode) {
                        existingStyle.parentNode.removeChild(existingStyle);
                    }
                }

                window.__xboxTvSyncMode = syncViewportMode;

                function scheduleSync() {
                    if (syncTimer !== null) return;
                    syncTimer = setTimeout(function() {
                        syncTimer = null;
                        syncViewportMode();
                    }, 200);
                }

                syncViewportMode();

                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', syncViewportMode, { once: true });
                }

                if (typeof history !== 'undefined') {
                    var origPushState = history.pushState;
                    history.pushState = function() {
                        var ret = origPushState.apply(this, arguments);
                        syncViewportMode();
                        return ret;
                    };
                    var origReplaceState = history.replaceState;
                    history.replaceState = function() {
                        var ret = origReplaceState.apply(this, arguments);
                        syncViewportMode();
                        return ret;
                    };
                }
                window.addEventListener('popstate', syncViewportMode);

                var observerTarget = document.documentElement;
                if (observerTarget && typeof MutationObserver !== 'undefined') {
                    var observer = new MutationObserver(scheduleSync);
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

    private data class StreamProfile(
        val width: Int,
        val height: Int,
        val label: String
    )

    private inner class XboxTvBridge {
        @JavascriptInterface
        fun onStreamInfo(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            runOnUiThread {
                val targetLabel = if (::activeStreamProfile.isInitialized) {
                    activeStreamProfile.label
                } else {
                    PROFILE_1080P.label
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.stream_resolution_toast, width, height, targetLabel),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    companion object {
        private const val XBOX_CLOUD_URL = "https://play.xbox.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        private const val TARGET_MENU_VIEWPORT_WIDTH = 1280
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2_000L
        private const val BRIDGE_NAME = "XboxTvBridge"

        private const val MIN_MBPS_FOR_1440P = 30
        private const val MIN_MBPS_FOR_1080P = 15

        private val PROFILE_1440P = StreamProfile(2560, 1440, "1440p")
        private val PROFILE_1080P = StreamProfile(1920, 1080, "1080p")
        private val PROFILE_720P = StreamProfile(1280, 720, "720p")
    }
}
