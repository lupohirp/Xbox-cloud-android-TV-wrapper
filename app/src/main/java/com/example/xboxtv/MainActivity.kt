package com.example.xboxtv

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Fullscreen Android TV WebView wrapper for Xbox Cloud Gaming (`https://play.xbox.com`)
 * with native Gamepad API focus/input handling, Windows Desktop Client Hints,
 * and an interactive Better xCloud-style Settings & Live Stats overlay for testing
 * player modes (Video vs WebGL2), Clarity Boost, codecs, bitrate, and UI speedups.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var activeStreamProfile: StreamProfile
    private var isDocumentStartScriptRegistered = false
    private var pendingPermissionRequest: PermissionRequest? = null
    private var lastBackPressedTime = 0L
    private var remoteBackDownTime = 0L
    private var remoteBackLongPressHandled = false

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

        // Remote inspection via chrome://inspect (adb) to debug streams on the TV.
        WebView.setWebContentsDebuggingEnabled(true)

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

        if (isGamepadNexusButton(event)) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0 && ::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "window.__xboxTvNexusDown && window.__xboxTvNexusDown();",
                            null
                        )
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "window.__xboxTvNexusUp && window.__xboxTvNexusUp();",
                            null
                        )
                    }
                    return true
                }
            }
        }

        // Prevent controller B button (which Android often maps to KEYCODE_BACK with
        // SOURCE_GAMEPAD/SOURCE_JOYSTICK or FLAG_FALLBACK) from leaving the game or exiting.
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            (isGamepadSource(event.source) || (event.flags and KeyEvent.FLAG_FALLBACK) != 0)
        ) {
            ensureWebViewFocus()
            return true
        }

        if (!isGamepadSource(event.source)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                (event.keyCode == KeyEvent.KEYCODE_MENU ||
                    event.keyCode == KeyEvent.KEYCODE_INFO ||
                    event.keyCode == KeyEvent.KEYCODE_SETTINGS ||
                    event.keyCode == KeyEvent.KEYCODE_PROG_BLUE)
            ) {
                toggleInPageSettings()
                return true
            }

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0) {
                            remoteBackDownTime = event.eventTime
                            remoteBackLongPressHandled = false
                        } else if (remoteBackLongPressHandled) {
                            return true
                        } else if (event.eventTime - remoteBackDownTime >= LONG_PRESS_THRESHOLD_MS) {
                            remoteBackLongPressHandled = true
                            toggleInPageSettings()
                            return true
                        }
                    }

                    KeyEvent.ACTION_UP -> {
                        if (remoteBackLongPressHandled) {
                            remoteBackLongPressHandled = false
                            return true
                        }
                    }
                }
            }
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
        // (1280px TV-readable UI) and In-Game Mode (1920x1080 integer 1:2 on 4K).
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

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val host = request?.url?.host?.lowercase()
                if (isTelemetryHost(host)) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        204,
                        "No Content",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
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

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val msg = consoleMessage?.message() ?: return true
                // Forward only our own diagnostics to logcat (adb logcat -s XboxTvJs).
                if (msg.startsWith(JS_LOG_PREFIX)) {
                    Log.i(JS_LOG_TAG, msg)
                }
                return true
            }
        }
    }

    private fun toggleInPageSettings() {
        if (::webView.isInitialized) {
            webView.evaluateJavascript(
                "window.__xboxTvToggleSettings && window.__xboxTvToggleSettings();",
                null
            )
        }
    }

    private fun determineAutoStreamProfile(): StreamProfile {
        val (panelWidth, panelHeight) = getPhysicalDisplaySize()

        // Network bandwidth is NOT used: on Wi-Fi Android reports a coarse placeholder
        // (e.g. LinkDnBandwidth=10000Kbps on Bravia) that wrongly forced 720p.
        // The user picks 720p explicitly in the in-page settings if needed.
        return if (panelWidth >= 1920 &&
            panelHeight >= 1080 &&
            supportsHardwareAvc(1920, 1080, 60.0)
        ) {
            PROFILE_1080P
        } else {
            PROFILE_720P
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
                if (window.__xboxTvInjected) return;
                window.__xboxTvInjected = true;

                // Silence verbose React/xCloud telemetry logs across WebView IPC -> logcat.
                try {
                    var noop = function() {};
                    console.log = noop;
                    console.info = noop;
                    console.debug = noop;
                } catch (e) {}

                // Diagnostics forwarded to logcat (tag XboxTvJs) by onConsoleMessage.
                var nativeWarn = console.warn ? console.warn.bind(console) : function() {};
                function xlog() {
                    try {
                        nativeWarn('[xboxtv] ' + Array.prototype.slice.call(arguments).join(' '));
                    } catch (e) {}
                }

                var SETTINGS_KEY = 'xbox_tv_bx_settings_v3';
                var DEFAULT_SETTINGS = {
                    playerType: 'video',
                    sharpness: 0,
                    maxFps: 60,
                    contrast: 100,
                    saturation: 100,
                    brightness: 100,
                    resolution: '1080p',
                    codecProfile: 'high',
                    maxBitrate: 20000,
                    showStats: true,
                    fastUi: true
                };

                function loadSettings() {
                    var out = Object.assign({}, DEFAULT_SETTINGS);
                    try {
                        var raw = window.localStorage.getItem(SETTINGS_KEY);
                        if (raw) {
                            var parsed = JSON.parse(raw);
                            if (parsed && typeof parsed === 'object') {
                                if (['video', 'webgl2_compat', 'webgl2_desync'].indexOf(parsed.playerType) !== -1) {
                                    out.playerType = parsed.playerType;
                                }
                                if (typeof parsed.sharpness === 'number') {
                                    out.sharpness = Math.max(0, Math.min(10, Math.round(parsed.sharpness)));
                                }
                                if ([30, 45, 60].indexOf(parsed.maxFps) !== -1) {
                                    out.maxFps = parsed.maxFps;
                                }
                                ['contrast', 'saturation', 'brightness'].forEach(function(k) {
                                    if (typeof parsed[k] === 'number') {
                                        out[k] = Math.max(80, Math.min(130, Math.round(parsed[k] / 5) * 5));
                                    }
                                });
                                if (['1080p', '1080p-hq', '720p'].indexOf(parsed.resolution) !== -1) {
                                    out.resolution = parsed.resolution;
                                }
                                if (['default', 'high', 'standard', 'low'].indexOf(parsed.codecProfile) !== -1) {
                                    out.codecProfile = parsed.codecProfile;
                                }
                                if ([0, 8000, 10000, 12000, 15000, 20000].indexOf(parsed.maxBitrate) !== -1) {
                                    out.maxBitrate = parsed.maxBitrate;
                                }
                                if (typeof parsed.showStats === 'boolean') out.showStats = parsed.showStats;
                                if (typeof parsed.fastUi === 'boolean') out.fastUi = parsed.fastUi;
                            }
                        }
                    } catch (e) {}
                    return out;
                }

                var settings = loadSettings();

                function saveSettings() {
                    try {
                        window.localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings));
                    } catch (e) {}
                }

                try {
                    Object.defineProperty(window, 'devicePixelRatio', {
                        get: function() { return 1; },
                        configurable: true
                    });
                } catch (e) {}

                // Advertised screen follows the in-page "Risoluzione Stream" setting:
                // xCloud caps the stream to the reported screen size.
                var force720 = settings.resolution === '720p' || ${profile.width} < 1920;
                var screenW = force720 ? 1280 : 1920;
                var screenH = force720 ? 720 : 1080;
                xlog('profilo schermo: ' + screenW + 'x' + screenH + ' (impostazione ' + settings.resolution + ')');
                var screenProps = {
                    width: screenW,
                    height: screenH,
                    availWidth: screenW,
                    availHeight: screenH,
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

                function installFetchResolutionHook() {
                    if (typeof window.fetch !== 'function') return;
                    var nativeFetch = window.fetch.bind(window);

                    window.fetch = async function(input, init) {
                        try {
                            var reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                            if (reqUrl) {
                                var pathname = new URL(reqUrl, window.location.origin).pathname;
                                if (pathname.endsWith('/sessions/cloud/play') || pathname.endsWith('/sessions/home/play')) {
                                    var req = input instanceof Request ? input : new Request(reqUrl, init);
                                    var clone = req.clone();
                                    var headers = {};
                                    clone.headers.forEach(function(val, key) {
                                        headers[key] = val;
                                    });
                                    var targetOs = settings.resolution === '1080p-hq'
                                        ? 'tizen'
                                        : (settings.resolution === '1080p' ? 'windows' : 'android');
                                    var targetDims = settings.resolution === '720p'
                                        ? { widthInPixels: 1280, heightInPixels: 720 }
                                        : { widthInPixels: 4096, heightInPixels: 2160 };
                                    if (headers['x-ms-device-info']) {
                                        try {
                                            var devInfo = JSON.parse(headers['x-ms-device-info']);
                                            if (devInfo && devInfo.dev) {
                                                if (devInfo.dev.os) {
                                                    devInfo.dev.os.name = targetOs;
                                                }
                                                if (devInfo.dev.displayInfo) {
                                                    devInfo.dev.displayInfo.dimensions = targetDims;
                                                    devInfo.dev.displayInfo.pixelDensity = { dpiX: 1, dpiY: 1 };
                                                }
                                                headers['x-ms-device-info'] = JSON.stringify(devInfo);
                                            }
                                        } catch (err) {}
                                    }
                                    var bodyText = await clone.text();
                                    if (bodyText) {
                                        try {
                                            var bodyObj = JSON.parse(bodyText);
                                            if (bodyObj && bodyObj.settings) {
                                                bodyObj.settings.osName = targetOs;
                                            }
                                            bodyText = JSON.stringify(bodyObj);
                                        } catch (err) {}
                                    }
                                    var reqOpts = { headers: headers };
                                    if (req.method === 'POST' && bodyText) {
                                        reqOpts.body = bodyText;
                                    }
                                    return nativeFetch(new Request(req, reqOpts));
                                }
                            }
                        } catch (err) {}
                        return nativeFetch(input, init);
                    };
                }

                installFetchResolutionHook();

                // ====== Gamepad filtering (hide TV remote) + Nexus/Guide button ======
                // Android TV remotes (e.g. "SONY TV VRC 001") advertise SOURCE_JOYSTICK, so
                // Chromium exposes them as gamepad #0 ahead of the real controller. xCloud then
                // binds player 1 to the remote and the real pad's input is ignored by the game.
                // We hide remote-like / non-standard pads and re-index the visible ones from 0,
                // both in navigator.getGamepads() and in gamepad(dis)connected events.
                function installGamepadHooks() {
                    if (typeof navigator === 'undefined' || typeof navigator.getGamepads !== 'function') return;
                    var origGetGamepads = navigator.getGamepads.bind(navigator);
                    var nexusActive = false;
                    var nexusTimestamp = 0;
                    var nexusReleaseUntil = 0;
                    var compactIndexByRaw = {};
                    var REMOTE_ID_RE = /remote|\bvrc\b|\btv\b|\bir\b|\brc\b|consumer control|keyboard/i;

                    window.__xboxTvNexusDown = function() {
                        nexusActive = true;
                        nexusTimestamp = performance.now();
                        nexusReleaseUntil = Infinity;
                    };

                    window.__xboxTvNexusUp = function() {
                        nexusActive = false;
                        nexusTimestamp = performance.now();
                        nexusReleaseUntil = nexusTimestamp + 250;
                    };

                    function hasStandardPad(raw) {
                        for (var i = 0; i < raw.length; i++) {
                            if (raw[i] && raw[i].mapping === 'standard') return true;
                        }
                        return false;
                    }

                    function shouldHidePad(gp, raw) {
                        if (!gp || gp.mapping === 'standard') return false;
                        if (REMOTE_ID_RE.test(gp.id || '')) return true;
                        // Unknown non-standard device next to a real controller: hide it too.
                        return !!raw && hasStandardPad(raw);
                    }

                    function wrapGamepad(gp, newIndex, withNexus) {
                        var srcButtons = gp.buttons || [];
                        var len = withNexus ? Math.max(srcButtons.length, 17) : srcButtons.length;
                        var buttons = [];
                        for (var i = 0; i < len; i++) {
                            if (withNexus && i === 16) {
                                buttons.push({ pressed: nexusActive, touched: nexusActive, value: nexusActive ? 1 : 0 });
                            } else if (i < srcButtons.length && srcButtons[i]) {
                                buttons.push({
                                    pressed: !!srcButtons[i].pressed,
                                    touched: !!srcButtons[i].touched,
                                    value: srcButtons[i].value
                                });
                            } else {
                                buttons.push({ pressed: false, touched: false, value: 0 });
                            }
                        }
                        return {
                            id: gp.id,
                            index: newIndex,
                            connected: gp.connected,
                            // Never freeze the timestamp: xCloud ignores pads whose timestamp
                            // does not advance, which would drop stick input during Guide.
                            timestamp: withNexus ? Math.max(gp.timestamp || 0, nexusTimestamp) : gp.timestamp,
                            mapping: gp.mapping || 'standard',
                            axes: gp.axes ? Array.prototype.slice.call(gp.axes) : [0, 0, 0, 0],
                            buttons: buttons,
                            vibrationActuator: gp.vibrationActuator,
                            hapticActuators: gp.hapticActuators
                        };
                    }

                    function filteredGamepads() {
                        var raw = origGetGamepads();
                        if (!raw) return raw;
                        var out = [];
                        for (var n = 0; n < raw.length; n++) out.push(null);
                        var nexusOn = nexusActive || performance.now() <= nexusReleaseUntil;
                        var map = {};
                        var k = 0;
                        for (var i = 0; i < raw.length; i++) {
                            var gp = raw[i];
                            if (!gp || shouldHidePad(gp, raw)) continue;
                            var withNexus = nexusOn && k === 0;
                            out[k] = (gp.index === k && !withNexus) ? gp : wrapGamepad(gp, k, withNexus);
                            map[gp.index] = k;
                            k++;
                        }
                        compactIndexByRaw = map;
                        return out;
                    }

                    navigator.getGamepads = filteredGamepads;

                    function onPadEvent(e) {
                        if (e.__xboxTvSynthetic) return;
                        var gp = e && e.gamepad;
                        if (!gp) return;
                        var raw = origGetGamepads() || [];
                        if (shouldHidePad(gp, raw)) {
                            e.stopImmediatePropagation();
                            xlog('gamepad nascosto (' + e.type + '): ' + gp.id);
                            return;
                        }
                        var prevMap = compactIndexByRaw;
                        filteredGamepads();
                        // A disconnected pad is already gone from the raw list: use the old mapping.
                        var map = e.type === 'gamepaddisconnected' ? prevMap : compactIndexByRaw;
                        var k = map.hasOwnProperty(gp.index) ? map[gp.index] : gp.index;
                        if (k === gp.index) return;
                        e.stopImmediatePropagation();
                        var ev = new Event(e.type);
                        ev.__xboxTvSynthetic = true;
                        Object.defineProperty(ev, 'gamepad', { value: wrapGamepad(gp, k, false) });
                        xlog('gamepad ' + e.type + ': ' + gp.id + ' indice ' + gp.index + ' -> ' + k);
                        window.dispatchEvent(ev);
                    }

                    window.addEventListener('gamepadconnected', onPadEvent, true);
                    window.addEventListener('gamepaddisconnected', onPadEvent, true);
                }

                installGamepadHooks();

                var trackedPeerConnections = [];

                function installWebRtcHooks() {
                    function setSdpCodecPreferences(sdp, preferredCodec) {
                        var profilePrefix = preferredCodec === 'high'
                            ? '4d'
                            : (preferredCodec === 'low' ? '420' : '42e');

                        var eol = sdp.indexOf('\r\n') !== -1 ? '\r\n' : '\n';
                        var lines = sdp.split(eol);
                        var preferredIds = [];
                        var rtxApt = {};

                        for (var j = 0; j < lines.length; j++) {
                            var fmtp = lines[j];
                            var profMatch = fmtp.match(/^a=fmtp:(\d+).*profile-level-id=([0-9a-f]{6})/i);
                            if (profMatch && profMatch[2].toLowerCase().indexOf(profilePrefix) === 0) {
                                preferredIds.push(profMatch[1]);
                            }
                            var aptMatch = fmtp.match(/^a=fmtp:(\d+)\s+.*apt=(\d+)/i);
                            if (aptMatch) {
                                rtxApt[aptMatch[2]] = aptMatch[1];
                            }
                        }

                        if (!preferredIds.length) return sdp;

                        var orderedPreferred = [];
                        preferredIds.forEach(function(id) {
                            orderedPreferred.push(id);
                            if (rtxApt[id]) orderedPreferred.push(rtxApt[id]);
                        });

                        for (var i = 0; i < lines.length; i++) {
                            if (lines[i].indexOf('m=video ') !== 0) continue;
                            var tmp = lines[i].trim().split(' ');
                            if (tmp.length > 3) {
                                var ids = tmp.slice(3).filter(function(item) {
                                    return orderedPreferred.indexOf(item) === -1;
                                });
                                ids = orderedPreferred.concat(ids);
                                lines[i] = tmp.slice(0, 3).concat(ids).join(' ');
                            }
                            break;
                        }

                        return lines.join(eol);
                    }

                    function patchSdpBitrate(sdp, videoBitrateKbps) {
                        var eol = sdp.indexOf('\r\n') !== -1 ? '\r\n' : '\n';
                        var lines = sdp.split(eol);
                        var bLine = 'b=AS:' + videoBitrateKbps;

                        for (var i = 0; i < lines.length; i++) {
                            if (lines[i].indexOf('m=video ') !== 0) continue;
                            var j = i + 1;
                            while (j < lines.length) {
                                var line = lines[j];
                                if (line.indexOf('i=') === 0 || line.indexOf('c=') === 0) {
                                    j++;
                                    continue;
                                }
                                if (line.indexOf('b=AS:') === 0) {
                                    lines[j] = bLine;
                                    break;
                                }
                                if (line.indexOf('m=') === 0) {
                                    lines.splice(j, 0, bLine);
                                    break;
                                }
                                j++;
                            }
                            if (j === lines.length) {
                                lines.push(bLine);
                            }
                            break;
                        }

                        return lines.join(eol);
                    }

                    function patchSdp(sdp) {
                        if (!sdp || typeof sdp !== 'string') return sdp;
                        if (settings.codecProfile !== 'default') {
                            sdp = setSdpCodecPreferences(sdp, settings.codecProfile);
                        }
                        if (settings.maxBitrate > 0) {
                            sdp = patchSdpBitrate(sdp, settings.maxBitrate);
                        }
                        return sdp;
                    }

                    try {
                        if (typeof RTCPeerConnection !== 'undefined') {
                            var OrigPC = RTCPeerConnection;
                            var WrappedPC = function() {
                                var pc = new (Function.prototype.bind.apply(OrigPC, [null].concat(Array.prototype.slice.call(arguments))))();
                                trackedPeerConnections.push(pc);
                                if (trackedPeerConnections.length > 4) trackedPeerConnections.shift();
                                return pc;
                            };
                            WrappedPC.prototype = OrigPC.prototype;
                            Object.keys(OrigPC).forEach(function(k) {
                                try { WrappedPC[k] = OrigPC[k]; } catch (e) {}
                            });
                            window.RTCPeerConnection = WrappedPC;
                        }

                        if (typeof RTCPeerConnection !== 'undefined' &&
                            RTCPeerConnection.prototype &&
                            typeof RTCPeerConnection.prototype.setLocalDescription === 'function') {
                            var origSetLocalDescription = RTCPeerConnection.prototype.setLocalDescription;
                            RTCPeerConnection.prototype.setLocalDescription = function(desc) {
                                if (desc && desc.sdp && (settings.codecProfile !== 'default' || settings.maxBitrate > 0)) {
                                    try {
                                        var patched = { type: desc.type, sdp: patchSdp(desc.sdp) };
                                        var restArgs = Array.prototype.slice.call(arguments, 1);
                                        var self = this;
                                        var origArgs = arguments;
                                        return origSetLocalDescription.apply(self, [patched].concat(restArgs))
                                            .catch(function() {
                                                return origSetLocalDescription.apply(self, origArgs);
                                            });
                                    } catch (err) {}
                                }
                                return origSetLocalDescription.apply(this, arguments);
                            };
                        }
                    } catch (e) {}
                }

                installWebRtcHooks();

                window.__xboxTvConfig = {
                    menuWidth: $TARGET_MENU_VIEWPORT_WIDTH,
                    menuScale: '$menuScale',
                    gameWidth: ${profile.width},
                    gameScale: '$gameScale'
                };

                var STYLE_ID = 'xbox-tv-1080p-style';
                var UI_PERF_STYLE_ID = 'xbox-tv-ui-perf-style';
                var SVG_ID = 'xbox-tv-svg-filters';
                var MATRIX_ID = 'xbox-tv-sharpen-matrix';
                var SVG_NS = 'http://www.w3.org/2000/svg';
                var CANVAS_ID = 'xbox-tv-webgl-canvas';
                var PIXEL_CLASS = 'xbox-tv-pixel';
                var lastReportedRes = '';
                var syncTimer = null;
                var headObserved = false;

                var glCanvas = null;
                var glCtx = null;
                var glUniforms = null;
                var glCurrentDesync = null;
                var glFailed = false;
                var renderToken = 0;
                var lastDrawTime = 0;
                var lastAppliedUniformKey = '';
                var lastCanvasW = 0;
                var lastCanvasH = 0;

                function isWebRtcVideo(v) {
                    return v != null && v.srcObject != null;
                }

                function getActiveWebRtcVideo() {
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        if (isWebRtcVideo(videos[i])) return videos[i];
                    }
                    return null;
                }

                function isInGame() {
                    if (window.location.pathname.indexOf('/launch/') !== -1) {
                        return true;
                    }
                    return getActiveWebRtcVideo() !== null;
                }

                function removeSvgSharpnessFilter() {
                    var svg = document.getElementById(SVG_ID);
                    if (svg && svg.parentNode) {
                        svg.parentNode.removeChild(svg);
                    }
                }

                function ensureSvgSharpnessFilter(sharpness) {
                    if (sharpness <= 0) {
                        removeSvgSharpnessFilter();
                        return;
                    }
                    var host = document.body || document.documentElement;
                    if (!host) return;

                    var svg = document.getElementById(SVG_ID);
                    if (!svg) {
                        svg = document.createElementNS(SVG_NS, 'svg');
                        svg.setAttribute('id', SVG_ID);
                        svg.setAttribute('aria-hidden', 'true');
                        svg.style.cssText = 'position:fixed;width:0;height:0;overflow:hidden;pointer-events:none';

                        var filter = document.createElementNS(SVG_NS, 'filter');
                        filter.setAttribute('id', 'xbox-tv-sharpen');
                        filter.setAttribute('x', '0%');
                        filter.setAttribute('y', '0%');
                        filter.setAttribute('width', '100%');
                        filter.setAttribute('height', '100%');
                        filter.setAttribute('color-interpolation-filters', 'sRGB');

                        var matrix = document.createElementNS(SVG_NS, 'feConvolveMatrix');
                        matrix.setAttribute('id', MATRIX_ID);
                        matrix.setAttribute('order', '3');
                        matrix.setAttribute('preserveAlpha', 'true');
                        matrix.setAttribute('kernelMatrix', '0 0 0 0 1 0 0 0 0');

                        filter.appendChild(matrix);
                        svg.appendChild(filter);
                        host.appendChild(svg);
                    }

                    // Pre-normalized 5-tap unsharp mask kernel (sum = 1.0) matching Bilanciato profile
                    var w = +(sharpness * 0.17).toFixed(3);
                    var center = +(1 + 4 * w).toFixed(3);
                    var kernel = '0 -' + w + ' 0 -' + w + ' ' + center + ' -' + w + ' 0 -' + w + ' 0';
                    var matrixEl = document.getElementById(MATRIX_ID);
                    if (matrixEl && matrixEl.getAttribute('kernelMatrix') !== kernel) {
                        matrixEl.setAttribute('kernelMatrix', kernel);
                    }
                }

                function getVideoPlayerFilterCss() {
                    var parts = [];
                    if (settings.sharpness > 0) {
                        ensureSvgSharpnessFilter(settings.sharpness);
                        parts.push('url(#xbox-tv-sharpen)');
                    } else {
                        removeSvgSharpnessFilter();
                    }
                    if (settings.saturation !== 100) parts.push('saturate(' + settings.saturation + '%)');
                    if (settings.contrast !== 100) parts.push('contrast(' + settings.contrast + '%)');
                    if (settings.brightness !== 100) parts.push('brightness(' + settings.brightness + '%)');
                    return parts.length ? ('filter: ' + parts.join(' ') + ' !important;') : '';
                }

                function destroyGlContext() {
                    if (glCtx) {
                        try {
                            var ext = glCtx.getExtension('WEBGL_lose_context');
                            if (ext) ext.loseContext();
                        } catch (e) {}
                    }
                    glCtx = null;
                    glUniforms = null;
                    glCurrentDesync = null;
                    lastAppliedUniformKey = '';
                    lastCanvasW = 0;
                    lastCanvasH = 0;
                }

                function initWebGl2(canvas, desync) {
                    if (glCtx && !glCtx.isContextLost() && glCurrentDesync === desync) {
                        return true;
                    }
                    if (glCurrentDesync !== null && glCurrentDesync !== desync) {
                        destroyGlContext();
                        if (canvas.parentNode) {
                            canvas.parentNode.removeChild(canvas);
                        }
                        glCanvas = null;
                        canvas = ensureWebGlCanvas(getActiveWebRtcVideo());
                        if (!canvas) return false;
                    }

                    var opts = {
                        antialias: false,
                        alpha: false,
                        depth: false,
                        desynchronized: !!desync,
                        preserveDrawingBuffer: false,
                        stencil: false,
                        powerPreference: 'high-performance'
                    };
                    var gl = canvas.getContext('webgl2', opts);
                    if (!gl) return false;

                    var vsSrc =
                        '#version 300 es\n' +
                        'void main() {\n' +
                        '    vec2 pos = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);\n' +
                        '    gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);\n' +
                        '}';

                    var fsSrc =
                        '#version 300 es\n' +
                        'precision mediump float;\n' +
                        'precision mediump sampler2D;\n' +
                        'uniform sampler2D data;\n' +
                        'uniform vec2 iResolution;\n' +
                        'uniform vec2 texelSize;\n' +
                        'uniform float sharpenFactor;\n' +
                        'uniform float brightness;\n' +
                        'uniform float contrast;\n' +
                        'uniform float saturation;\n' +
                        'const float CAS_CONTRAST_PEAK = 0.8 * -3.0 + 8.0;\n' +
                        'const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);\n' +
                        'out vec4 fragColor;\n' +
                        'vec3 clarityBoost(sampler2D tex, vec2 coord, vec3 e) {\n' +
                        '    vec3 b = texture(tex, coord + texelSize * vec2(0.0, 1.0)).rgb;\n' +
                        '    vec3 d = texture(tex, coord + texelSize * vec2(-1.0, 0.0)).rgb;\n' +
                        '    vec3 f = texture(tex, coord + texelSize * vec2(1.0, 0.0)).rgb;\n' +
                        '    vec3 h = texture(tex, coord + texelSize * vec2(0.0, -1.0)).rgb;\n' +
                        '    vec3 minRgb = min(min(min(d, e), min(f, b)), h);\n' +
                        '    vec3 maxRgb = max(max(max(d, e), max(f, b)), h);\n' +
                        '    vec3 reciprocalMaxRgb = 1.0 / max(maxRgb, 1e-4);\n' +
                        '    vec3 amplifyRgb = clamp(min(minRgb, 1.0 - maxRgb) * reciprocalMaxRgb, 0.0, 1.0);\n' +
                        '    amplifyRgb = inversesqrt(max(amplifyRgb, 1e-4));\n' +
                        '    vec3 weightRgb = -(1.0 / (amplifyRgb * CAS_CONTRAST_PEAK));\n' +
                        '    vec3 reciprocalWeightRgb = 1.0 / (4.0 * weightRgb + 1.0);\n' +
                        '    vec3 win = b + d + f + h;\n' +
                        '    vec3 outColor = clamp((win * weightRgb + e) * reciprocalWeightRgb, 0.0, 1.0);\n' +
                        '    return mix(e, outColor, sharpenFactor / 2.0);\n' +
                        '}\n' +
                        'void main() {\n' +
                        '    vec2 uv = vec2(gl_FragCoord.x, iResolution.y - gl_FragCoord.y) * texelSize;\n' +
                        '    vec3 color = texture(data, uv).rgb;\n' +
                        '    if (sharpenFactor > 0.0) {\n' +
                        '        color = clarityBoost(data, uv, color);\n' +
                        '    }\n' +
                        '    color = mix(vec3(dot(color, LUMA709)), color, saturation);\n' +
                        '    color = contrast * (color - 0.5) + 0.5;\n' +
                        '    color = brightness * color;\n' +
                        '    fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);\n' +
                        '}';

                    function compile(type, src) {
                        var sh = gl.createShader(type);
                        gl.shaderSource(sh, src);
                        gl.compileShader(sh);
                        if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) {
                            gl.deleteShader(sh);
                            return null;
                        }
                        return sh;
                    }

                    var vs = compile(gl.VERTEX_SHADER, vsSrc);
                    var fs = compile(gl.FRAGMENT_SHADER, fsSrc);
                    if (!vs || !fs) return false;

                    var prog = gl.createProgram();
                    gl.attachShader(prog, vs);
                    gl.attachShader(prog, fs);
                    gl.linkProgram(prog);
                    gl.detachShader(prog, vs);
                    gl.detachShader(prog, fs);
                    gl.deleteShader(vs);
                    gl.deleteShader(fs);
                    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) return false;

                    gl.useProgram(prog);
                    gl.activeTexture(gl.TEXTURE0);
                    var tex = gl.createTexture();
                    gl.bindTexture(gl.TEXTURE_2D, tex);
                    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
                    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
                    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
                    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

                    glCtx = gl;
                    glCurrentDesync = !!desync;
                    glUniforms = {
                        data: gl.getUniformLocation(prog, 'data'),
                        iResolution: gl.getUniformLocation(prog, 'iResolution'),
                        texelSize: gl.getUniformLocation(prog, 'texelSize'),
                        sharpenFactor: gl.getUniformLocation(prog, 'sharpenFactor'),
                        brightness: gl.getUniformLocation(prog, 'brightness'),
                        contrast: gl.getUniformLocation(prog, 'contrast'),
                        saturation: gl.getUniformLocation(prog, 'saturation')
                    };
                    gl.uniform1i(glUniforms.data, 0);
                    lastAppliedUniformKey = '';
                    lastCanvasW = 0;
                    lastCanvasH = 0;
                    return true;
                }

                function stopWebGlOverlay() {
                    renderToken++;
                    if (glCanvas && glCanvas.style.display !== 'none') {
                        glCanvas.style.display = 'none';
                    }
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        videos[i].classList.remove(PIXEL_CLASS);
                    }
                }

                function ensureWebGlCanvas(video) {
                    if (!video) return null;
                    var parent = video.parentNode || document.body;
                    if (!parent) return null;

                    if (!glCanvas) {
                        glCanvas = document.getElementById(CANVAS_ID);
                    }
                    if (!glCanvas) {
                        glCanvas = document.createElement('canvas');
                        glCanvas.id = CANVAS_ID;
                        glCanvas.width = 1920;
                        glCanvas.height = 1080;
                        glCanvas.style.cssText =
                            'position:absolute;inset:0;margin:auto;width:100%;height:100%;' +
                            'object-fit:contain;pointer-events:none;display:none;';
                        glCanvas.addEventListener('webglcontextlost', function(e) {
                            e.preventDefault();
                            xlog('webglcontextlost: overlay WebGL fermato');
                            stopWebGlOverlay();
                        });
                        glCanvas.addEventListener('webglcontextrestored', function() {
                            glCtx = null;
                            syncViewportMode();
                        });
                    }
                    if (glCanvas.parentNode !== parent || video.nextElementSibling !== glCanvas) {
                        video.insertAdjacentElement('afterend', glCanvas);
                    }
                    return glCanvas;
                }

                function startWebGlOverlay(video) {
                    var useDesync = settings.playerType === 'webgl2_desync';
                    if (glFailed || !video || settings.playerType === 'video') {
                        stopWebGlOverlay();
                        return;
                    }

                    var canvas = ensureWebGlCanvas(video);
                    if (!canvas || !initWebGl2(canvas, useDesync)) {
                        glFailed = true;
                        stopWebGlOverlay();
                        return;
                    }

                    var myToken = ++renderToken;
                    lastDrawTime = 0;
                    var firstFrameShown = false;

                    function renderFrame(now) {
                        if (myToken !== renderToken) return;
                        if (settings.playerType === 'video' || !isWebRtcVideo(video)) {
                            stopWebGlOverlay();
                            return;
                        }

                        if (typeof video.requestVideoFrameCallback === 'function') {
                            video.requestVideoFrameCallback(renderFrame);
                        } else {
                            requestAnimationFrame(renderFrame);
                        }

                        var minIntervalMs = settings.maxFps >= 60 ? 0 : Math.floor(1000 / settings.maxFps);
                        var ts = typeof now === 'number' ? now : performance.now();
                        if (video.readyState >= 2 &&
                            !video.paused &&
                            !video.ended &&
                            video.videoWidth > 0 &&
                            (minIntervalMs === 0 || (ts - lastDrawTime) >= minIntervalMs)) {
                            try {
                                var vw = video.videoWidth;
                                var vh = video.videoHeight;
                                if (lastCanvasW !== vw || lastCanvasH !== vh) {
                                    canvas.width = vw;
                                    canvas.height = vh;
                                    glCtx.viewport(0, 0, vw, vh);
                                    glCtx.uniform2f(glUniforms.iResolution, vw, vh);
                                    glCtx.uniform2f(glUniforms.texelSize, 1.0 / vw, 1.0 / vh);
                                    lastCanvasW = vw;
                                    lastCanvasH = vh;
                                }
                                var uKey = settings.sharpness + '|' + settings.brightness + '|' + settings.contrast + '|' + settings.saturation;
                                if (lastAppliedUniformKey !== uKey) {
                                    glCtx.uniform1f(glUniforms.sharpenFactor, settings.sharpness / 1.2);
                                    glCtx.uniform1f(glUniforms.brightness, settings.brightness / 100);
                                    glCtx.uniform1f(glUniforms.contrast, settings.contrast / 100);
                                    glCtx.uniform1f(glUniforms.saturation, settings.saturation / 100);
                                    lastAppliedUniformKey = uKey;
                                }
                                glCtx.texImage2D(glCtx.TEXTURE_2D, 0, glCtx.RGB, glCtx.RGB, glCtx.UNSIGNED_BYTE, video);
                                glCtx.drawArrays(glCtx.TRIANGLES, 0, 3);
                                if (!firstFrameShown) {
                                    firstFrameShown = true;
                                    canvas.style.display = 'block';
                                    video.classList.add(PIXEL_CLASS);
                                }
                                lastDrawTime = ts;
                            } catch (err) {
                                xlog('errore render WebGL:', err && err.message);
                                glFailed = true;
                                stopWebGlOverlay();
                            }
                        }
                    }

                    if (typeof video.requestVideoFrameCallback === 'function') {
                        video.requestVideoFrameCallback(renderFrame);
                    } else {
                        requestAnimationFrame(renderFrame);
                    }
                }

                function syncUiPerfStyle(head) {
                    var existing = document.getElementById(UI_PERF_STYLE_ID);
                    if (!settings.fastUi) {
                        if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
                        return;
                    }
                    if (existing) return;
                    var perfStyle = document.createElement('style');
                    perfStyle.id = UI_PERF_STYLE_ID;
                    perfStyle.textContent =
                        '*, *::before, *::after { ' +
                        'backdrop-filter: none !important; ' +
                        '-webkit-backdrop-filter: none !important; ' +
                        '} ' +
                        'div[aria-hidden=true][class^=BackgroundImageAbsoluteContainer], ' +
                        '#headerArea, #uhfSkipToMain, .uhf-footer { ' +
                        'display: none !important; ' +
                        '} ' +
                        'div[class^=GameCard-module__gameTitleInnerWrapper], ' +
                        'div[class^=ScrollArrows-module], ' +
                        'div[class^=ContextMenu-module__][class*=Dropdown-module__dropdownWrapper] { ' +
                        'animation: none !important; ' +
                        'transition: none !important; ' +
                        '}';
                    head.appendChild(perfStyle);
                }

                // ====== Live Stream Stats HUD + Decoder Watchdog ======
                // Runs at 1 Hz while in game (even with the HUD hidden): feeds the HUD,
                // logs detailed WebRTC stats to logcat every 5 s / on resolution change,
                // and recovers from a lost hardware decoder (WebView has no software H.264
                // fallback, so a GPU context loss leaves the stream black forever).
                var statsTimer = null;
                var prevBytes = 0;
                var prevDecodeTime = 0;
                var prevFramesDecoded = 0;
                var prevStatsTs = 0;
                var stallSince = 0;
                var stallBytesStart = 0;
                var lastStatsLogTs = 0;
                var lastLoggedFrameRes = '';
                var RECOVERY_KEY = 'xbox_tv_decoder_recovery_ts';
                var RECOVERY_COOLDOWN_MS = 90000;
                var STALL_TIMEOUT_MS = 3000;
                var STALL_MIN_BYTES = 150000;

                function ensureStatsBar() {
                    var bar = document.getElementById('xbox-tv-stats-bar');
                    if (!bar && document.body) {
                        bar = document.createElement('div');
                        bar.id = 'xbox-tv-stats-bar';
                        bar.style.cssText =
                            'position:fixed;top:6px;left:50%;transform:translateX(-50%);' +
                            'z-index:2147483640;background:rgba(10,12,14,0.84);color:#e6edf3;' +
                            'border:1px solid rgba(255,255,255,0.18);border-radius:8px;' +
                            'padding:5px 12px;font-family:monospace;font-size:13px;' +
                            'white-space:nowrap;pointer-events:none;display:none;';
                        document.body.appendChild(bar);
                    }
                    return bar;
                }

                function recoverFromDecoderLoss(reason) {
                    var now = Date.now();
                    var last = 0;
                    try {
                        last = parseInt(window.sessionStorage.getItem(RECOVERY_KEY) || '0', 10) || 0;
                    } catch (e) {}
                    xlog('decoder perso:', reason, '| player=' + settings.playerType);
                    if (now - last < RECOVERY_COOLDOWN_MS) {
                        xlog('recovery gia tentato da meno di 90s: nessun reload automatico');
                        return;
                    }
                    try { window.sessionStorage.setItem(RECOVERY_KEY, String(now)); } catch (e) {}
                    if (settings.playerType !== 'video') {
                        // WebGL frame copies are what kill the decoder on low-RAM Mali TVs.
                        settings.playerType = 'video';
                        saveSettings();
                    }
                    try {
                        if (window.$BRIDGE_NAME && window.$BRIDGE_NAME.onDecoderLost) {
                            window.$BRIDGE_NAME.onDecoderLost();
                        }
                    } catch (e) {}
                    setTimeout(function() { window.location.reload(); }, 400);
                }

                // ====== Invisible "gamepad disconnected" dialog watchdog ======
                // At stream start xCloud opens /dialog/game-stream/gamepad-disconnected when its
                // input tracker has not yet seen controller input (e.g. the Stadia pad is not yet
                // exposed by Chromium because the user navigated with the TV remote). In this
                // WebView the dialog never renders, but it pauses the session (title constrained,
                // input ignored, ads frozen) and only the dialog UI could dismiss it -> deadlock.
                // If a real controller is visible, mark it as active so xCloud closes the dialog.
                var xcQueryClient = null;

                function findXcloudQueryClient() {
                    if (xcQueryClient) return xcQueryClient;
                    var els = document.querySelectorAll('body *');
                    for (var i = 0; i < els.length; i++) {
                        var fiberKey = null;
                        for (var k in els[i]) {
                            if (k.indexOf('__reactFiber') === 0) { fiberKey = k; break; }
                        }
                        if (!fiberKey) continue;
                        var f = els[i][fiberKey];
                        for (var depth = 0; f && depth < 400; depth++, f = f.return) {
                            var p = f.memoizedProps;
                            if (!p || typeof p !== 'object') continue;
                            for (var pk in p) {
                                var v = p[pk];
                                if (v && typeof v === 'object' && typeof v.getQueryCache === 'function') {
                                    xcQueryClient = v;
                                    return v;
                                }
                            }
                        }
                    }
                    return null;
                }

                function findInputModality(gs) {
                    for (var k in gs) {
                        var v = gs[k];
                        if (!v || typeof v !== 'object') continue;
                        if ('isGamepadDisconnectDialogOpen' in v && v.inputModalityTracker) return v;
                        if (typeof v.getInputModality === 'function') {
                            try {
                                var im = v.getInputModality();
                                if (im && im.inputModalityTracker) return im;
                            } catch (e) {}
                        }
                    }
                    return null;
                }

                function showPressButtonHint(show) {
                    var hint = document.getElementById('xbox-tv-press-hint');
                    if (!show) {
                        if (hint) hint.style.display = 'none';
                        return;
                    }
                    if (!hint && document.body) {
                        hint = document.createElement('div');
                        hint.id = 'xbox-tv-press-hint';
                        hint.textContent = '🎮 Premi un tasto sul controller per continuare';
                        hint.style.cssText =
                            'position:fixed;left:50%;bottom:12%;transform:translateX(-50%);' +
                            'z-index:2147483641;background:rgba(16,124,16,0.92);color:#fff;' +
                            'padding:12px 22px;border-radius:10px;font:600 20px sans-serif;' +
                            'pointer-events:none;';
                        document.body.appendChild(hint);
                    }
                    if (hint) hint.style.display = 'block';
                }

                function checkGamepadDisconnectedDialog() {
                    try {
                        var qc = findXcloudQueryClient();
                        if (!qc) return;
                        var gs = qc.getQueryData(['system', 'game-stream', 'instance']);
                        if (!gs) return;
                        var im = findInputModality(gs);
                        if (!im || !im.isGamepadDisconnectDialogOpen) {
                            showPressButtonHint(false);
                            return;
                        }
                        var pads = navigator.getGamepads ? navigator.getGamepads() : [];
                        var hasPad = false;
                        for (var i = 0; pads && i < pads.length; i++) {
                            if (pads[i] && pads[i].connected) { hasPad = true; break; }
                        }
                        if (!hasPad) {
                            // Chromium exposes a pad only after its first button press.
                            showPressButtonHint(true);
                            return;
                        }
                        showPressButtonHint(false);
                        im.inputModalityTracker.onLocalControllerInput();
                        xlog('dialogo invisibile "controller disconnesso" chiuso (controller presente)');
                    } catch (e) {
                        xlog('watchdog dialogo gamepad errore:', e && e.message);
                    }
                }

                function updateStatsBar() {
                    checkGamepadDisconnectedDialog();
                    var showBar = settings.showStats && isInGame();
                    var bar = ensureStatsBar();
                    if (bar && !showBar) bar.style.display = 'none';

                    var v = getActiveWebRtcVideo();
                    var resStr = (v && v.videoWidth > 0) ? (v.videoWidth + 'x' + v.videoHeight) : '--';
                    var pc = trackedPeerConnections.length ? trackedPeerConnections[trackedPeerConnections.length - 1] : null;
                    if (!pc || typeof pc.getStats !== 'function') {
                        if (bar && showBar) {
                            bar.style.display = 'block';
                            bar.textContent = 'RIS: ' + resStr + ' | Player: ' + settings.playerType;
                        }
                        return;
                    }
                    pc.getStats().then(function(report) {
                        var vin = null;
                        var rttMs = null;
                        report.forEach(function(stat) {
                            if (stat.type === 'inbound-rtp' && (stat.kind === 'video' || stat.mediaType === 'video')) {
                                vin = stat;
                            } else if (stat.type === 'candidate-pair' && stat.state === 'succeeded' &&
                                typeof stat.currentRoundTripTime === 'number') {
                                rttMs = Math.round(stat.currentRoundTripTime * 1000);
                            }
                        });

                        var nowMs = performance.now();
                        var fpsStr = '--';
                        var bitrateStr = '--';
                        var decodeStr = '--';
                        var mbps = null;
                        var decodeMs = null;

                        if (vin) {
                            var bytes = vin.bytesReceived || 0;
                            var decoded = vin.framesDecoded || 0;
                            var decodeTime = vin.totalDecodeTime || 0;

                            if (typeof vin.framesPerSecond === 'number') {
                                fpsStr = Math.round(vin.framesPerSecond) + '';
                            }
                            if (prevStatsTs > 0 && nowMs > prevStatsTs && bytes >= prevBytes) {
                                mbps = ((bytes - prevBytes) * 8) / ((nowMs - prevStatsTs) * 1000);
                                bitrateStr = mbps.toFixed(1) + ' Mbps';
                            }
                            if (prevStatsTs > 0 && decoded > prevFramesDecoded) {
                                decodeMs = ((decodeTime - prevDecodeTime) * 1000) / (decoded - prevFramesDecoded);
                                if (decodeMs >= 0) decodeStr = decodeMs.toFixed(1) + ' ms';
                            }

                            // Watchdog: packets keep arriving but nothing gets decoded.
                            if (prevStatsTs > 0 && decoded === prevFramesDecoded && bytes > prevBytes) {
                                if (!stallSince) {
                                    stallSince = nowMs;
                                    stallBytesStart = prevBytes;
                                } else if (nowMs - stallSince >= STALL_TIMEOUT_MS &&
                                    bytes - stallBytesStart >= STALL_MIN_BYTES) {
                                    stallSince = 0;
                                    recoverFromDecoderLoss(
                                        'framesDecoded fermo a ' + decoded + ' con ' +
                                        Math.round((bytes - stallBytesStart) / 1024) + ' KB ricevuti, dec=' +
                                        (vin.decoderImplementation || '?'));
                                }
                            } else {
                                stallSince = 0;
                            }

                            var frameRes = (vin.frameWidth || 0) + 'x' + (vin.frameHeight || 0);
                            var resChanged = frameRes !== lastLoggedFrameRes;
                            if (resChanged || nowMs - lastStatsLogTs >= 5000) {
                                lastStatsLogTs = nowMs;
                                lastLoggedFrameRes = frameRes;
                                var jbMs = (vin.jitterBufferEmittedCount > 0)
                                    ? Math.round(vin.jitterBufferDelay / vin.jitterBufferEmittedCount * 1000)
                                    : null;
                                xlog((resChanged ? 'RES ' : 'stats ') + JSON.stringify({
                                    res: frameRes,
                                    fps: vin.framesPerSecond,
                                    mbps: mbps !== null ? +mbps.toFixed(2) : null,
                                    decMs: decodeMs !== null ? +decodeMs.toFixed(1) : null,
                                    rttMs: rttMs,
                                    lost: vin.packetsLost,
                                    jitMs: typeof vin.jitter === 'number' ? Math.round(vin.jitter * 1000) : null,
                                    jbMs: jbMs,
                                    dropped: vin.framesDropped,
                                    decoded: decoded,
                                    freezes: vin.freezeCount,
                                    nack: vin.nackCount,
                                    pli: vin.pliCount,
                                    fir: vin.firCount,
                                    dec: vin.decoderImplementation,
                                    pwrEff: vin.powerEfficientDecoder,
                                    player: settings.playerType,
                                    sharp: settings.sharpness
                                }));
                            }

                            prevBytes = bytes;
                            prevDecodeTime = decodeTime;
                            prevFramesDecoded = decoded;
                            prevStatsTs = nowMs;
                        }

                        if (bar && showBar) {
                            bar.style.display = 'block';
                            bar.textContent =
                                'RIS: ' + resStr +
                                ' | FPS: ' + fpsStr +
                                ' | BITRATE: ' + bitrateStr +
                                ' | DECODE: ' + decodeStr +
                                ' | PING: ' + (rttMs !== null ? rttMs + ' ms' : '--');
                        }
                    }).catch(function() {});
                }

                function syncStatsTimer() {
                    if (isInGame()) {
                        if (!statsTimer) {
                            prevStatsTs = 0;
                            stallSince = 0;
                            lastLoggedFrameRes = '';
                            statsTimer = setInterval(updateStatsBar, 1000);
                        }
                        updateStatsBar();
                    } else {
                        if (statsTimer) {
                            clearInterval(statsTimer);
                            statsTimer = null;
                        }
                        var bar = document.getElementById('xbox-tv-stats-bar');
                        if (bar) bar.style.display = 'none';
                    }
                }

                // ====== Better xCloud-style TV Settings Overlay ======
                var settingsOpen = false;
                var selectedRowIdx = 0;
                var gpPollId = null;
                var gpLastNavTime = 0;
                var gpPrevButtons = {};

                var SETTING_DEFS = [
                    {
                        key: 'playerType',
                        label: 'Player Video',
                        hint: 'WebGL2 usa piu RAM/GPU: se il video si perde torna da solo a Video',
                        options: [
                            { v: 'video', t: 'Video (Default)' },
                            { v: 'webgl2_compat', t: 'WebGL2 CAS (Compatibile TV)' },
                            { v: 'webgl2_desync', t: 'WebGL2 CAS (Desync)' }
                        ],
                        reload: false
                    },
                    {
                        key: 'sharpness',
                        label: 'Nitidezza Clarity Boost',
                        hint: '0 = Off, 1–10 = affilatura (USM / WebGL2 CAS)',
                        min: 0, max: 10, step: 1,
                        format: function(v) { return v === 0 ? '0 (Off)' : String(v); },
                        reload: false
                    },
                    {
                        key: 'maxFps',
                        label: 'Limite FPS (solo WebGL2)',
                        hint: 'Limita i frame renderizzati in WebGL2',
                        options: [
                            { v: 60, t: '60 fps' },
                            { v: 45, t: '45 fps' },
                            { v: 30, t: '30 fps' }
                        ],
                        reload: false
                    },
                    {
                        key: 'contrast',
                        label: 'Contrasto',
                        hint: '100% = originale (zero carico extra)',
                        min: 80, max: 130, step: 5,
                        format: function(v) { return v + '%'; },
                        reload: false
                    },
                    {
                        key: 'saturation',
                        label: 'Saturazione',
                        hint: '100% = originale',
                        min: 80, max: 130, step: 5,
                        format: function(v) { return v + '%'; },
                        reload: false
                    },
                    {
                        key: 'brightness',
                        label: 'Luminosita',
                        hint: '100% = originale',
                        min: 80, max: 130, step: 5,
                        format: function(v) { return v + '%'; },
                        reload: false
                    },
                    {
                        key: 'resolution',
                        label: 'Risoluzione Stream (Richiede Ricarica)',
                        hint: 'Default = standard; HQ (Tizen) forza profilo TV',
                        options: [
                            { v: '1080p', t: '1080p (Default)' },
                            { v: '1080p-hq', t: '1080p-HQ (Tizen)' },
                            { v: '720p', t: '720p' }
                        ],
                        reload: true
                    },
                    {
                        key: 'codecProfile',
                        label: 'Profilo Codec H.264 (Richiede Ricarica)',
                        hint: 'High/Main riduce blocchi; Default = originale',
                        options: [
                            { v: 'default', t: 'Default (Originale)' },
                            { v: 'high', t: 'High / Main (4d/64)' },
                            { v: 'standard', t: 'Standard (42e)' },
                            { v: 'low', t: 'Low (420 - Leggero)' }
                        ],
                        reload: true
                    },
                    {
                        key: 'maxBitrate',
                        label: 'Bitrate Massimo (Richiede Ricarica)',
                        hint: 'Auto = negoziato da xCloud',
                        options: [
                            { v: 0, t: 'Default (Auto)' },
                            { v: 20000, t: '20 Mbps' },
                            { v: 15000, t: '15 Mbps' },
                            { v: 12000, t: '12 Mbps' },
                            { v: 10000, t: '10 Mbps' },
                            { v: 8000, t: '8 Mbps' }
                        ],
                        reload: true
                    },
                    {
                        key: 'showStats',
                        label: 'Statistiche Stream in alto',
                        hint: 'Mostra RIS, FPS, Bitrate, Decode ms e Ping in gioco',
                        options: [
                            { v: false, t: 'OFF' },
                            { v: true, t: 'ON' }
                        ],
                        reload: false
                    },
                    {
                        key: 'fastUi',
                        label: 'Velocizza Menu TV',
                        hint: 'Disattiva sfocature backdrop-filter e animazioni card',
                        options: [
                            { v: true, t: 'ON' },
                            { v: false, t: 'OFF' }
                        ],
                        reload: false
                    }
                ];

                function stepSetting(def, dir) {
                    var cur = settings[def.key];
                    if (def.options) {
                        var idx = 0;
                        for (var i = 0; i < def.options.length; i++) {
                            if (def.options[i].v === cur) { idx = i; break; }
                        }
                        var nextIdx = (idx + dir + def.options.length) % def.options.length;
                        settings[def.key] = def.options[nextIdx].v;
                    } else {
                        var nextVal = cur + dir * def.step;
                        if (nextVal > def.max) nextVal = def.min;
                        if (nextVal < def.min) nextVal = def.max;
                        settings[def.key] = nextVal;
                    }
                    saveSettings();
                    if (!def.reload) {
                        if (def.key === 'playerType') {
                            glFailed = false;
                        }
                        syncViewportMode();
                    }
                    renderSettingsRows();
                }

                function formatSettingValue(def) {
                    var val = settings[def.key];
                    if (def.options) {
                        for (var i = 0; i < def.options.length; i++) {
                            if (def.options[i].v === val) return def.options[i].t;
                        }
                        return String(val);
                    }
                    return def.format(val);
                }

                function ensureGearButton() {
                    if (!document.body) return null;
                    var btn = document.getElementById('xbox-tv-gear-btn');
                    if (!btn) {
                        btn = document.createElement('button');
                        btn.id = 'xbox-tv-gear-btn';
                        btn.type = 'button';
                        btn.textContent = '\u2699\ufe0f Impostazioni';
                        btn.style.cssText =
                            'position:fixed;top:14px;right:18px;z-index:2147483645;' +
                            'background:rgba(20,22,25,0.92);color:#fff;' +
                            'border:2px solid #107C10;border-radius:8px;' +
                            'padding:8px 14px;font-size:15px;font-weight:600;' +
                            'font-family:sans-serif;cursor:pointer;';
                        btn.addEventListener('click', function() {
                            openSettingsOverlay();
                        });
                        document.body.appendChild(btn);
                    }
                    btn.style.display = (!isInGame() && !settingsOpen) ? 'block' : 'none';
                    return btn;
                }

                var rowElements = [];

                function updateSelectionHighlight() {
                    for (var i = 0; i < rowElements.length; i++) {
                        var el = rowElements[i];
                        var active = i === selectedRowIdx;
                        el.style.borderColor = active ? '#107C10' : 'rgba(255,255,255,0.08)';
                        el.style.background = active ? '#1f2b20' : '#1c1f24';
                        if (active && typeof el.scrollIntoView === 'function') {
                            try { el.scrollIntoView({ block: 'nearest' }); } catch (e) {}
                        }
                    }
                }

                function renderSettingsRows() {
                    var list = document.getElementById('xbox-tv-settings-list');
                    if (!list) return;
                    while (list.firstChild) list.removeChild(list.firstChild);
                    rowElements = [];

                    SETTING_DEFS.forEach(function(def, idx) {
                        var row = document.createElement('div');
                        row.tabIndex = 0;
                        row.style.cssText =
                            'display:flex;justify-content:space-between;align-items:center;' +
                            'padding:10px 14px;margin-bottom:6px;border-radius:8px;' +
                            'border:2px solid rgba(255,255,255,0.08);background:#1c1f24;' +
                            'cursor:pointer;outline:none;';

                        var left = document.createElement('div');
                        left.style.cssText = 'display:flex;flex-direction:column;padding-right:16px;';
                        var title = document.createElement('span');
                        title.textContent = def.label;
                        title.style.cssText = 'color:#fff;font-size:16px;font-weight:600;';
                        var hint = document.createElement('span');
                        hint.textContent = def.hint;
                        hint.style.cssText = 'color:#9aa4b2;font-size:12px;margin-top:2px;';
                        left.appendChild(title);
                        left.appendChild(hint);

                        var right = document.createElement('div');
                        right.style.cssText = 'display:flex;align-items:center;gap:8px;flex-shrink:0;';

                        var prevBtn = document.createElement('button');
                        prevBtn.type = 'button';
                        prevBtn.textContent = '\u25c0';
                        prevBtn.style.cssText =
                            'background:#2b3038;color:#fff;border:none;border-radius:6px;' +
                            'width:30px;height:30px;font-size:14px;cursor:pointer;';
                        prevBtn.addEventListener('click', function(e) {
                            e.stopPropagation();
                            selectedRowIdx = idx;
                            stepSetting(def, -1);
                        });

                        var valSpan = document.createElement('span');
                        valSpan.textContent = formatSettingValue(def);
                        valSpan.style.cssText =
                            'min-width:190px;text-align:center;color:#5dc21e;' +
                            'font-size:15px;font-weight:700;';

                        var nextBtn = document.createElement('button');
                        nextBtn.type = 'button';
                        nextBtn.textContent = '\u25b6';
                        nextBtn.style.cssText =
                            'background:#2b3038;color:#fff;border:none;border-radius:6px;' +
                            'width:30px;height:30px;font-size:14px;cursor:pointer;';
                        nextBtn.addEventListener('click', function(e) {
                            e.stopPropagation();
                            selectedRowIdx = idx;
                            stepSetting(def, 1);
                        });

                        right.appendChild(prevBtn);
                        right.appendChild(valSpan);
                        right.appendChild(nextBtn);

                        row.appendChild(left);
                        row.appendChild(right);
                        row.addEventListener('click', function() {
                            selectedRowIdx = idx;
                            stepSetting(def, 1);
                        });

                        list.appendChild(row);
                        rowElements.push(row);
                    });

                    var actions = document.createElement('div');
                    actions.style.cssText = 'display:flex;gap:12px;margin-top:12px;';

                    var reloadBtn = document.createElement('button');
                    reloadBtn.type = 'button';
                    reloadBtn.textContent = '\ud83d\udd04 Salva e Ricarica Stream';
                    reloadBtn.style.cssText =
                        'flex:1;padding:12px;border-radius:8px;border:2px solid rgba(255,255,255,0.12);' +
                        'background:#107C10;color:#fff;font-size:15px;font-weight:700;cursor:pointer;';
                    reloadBtn.addEventListener('click', function() {
                        saveSettings();
                        closeSettingsOverlay();
                        window.location.reload();
                    });

                    var closeBtn = document.createElement('button');
                    closeBtn.type = 'button';
                    closeBtn.textContent = '\u2715 Chiudi';
                    closeBtn.style.cssText =
                        'padding:12px 24px;border-radius:8px;border:2px solid rgba(255,255,255,0.12);' +
                        'background:#2d3036;color:#fff;font-size:15px;font-weight:700;cursor:pointer;';
                    closeBtn.addEventListener('click', function() {
                        closeSettingsOverlay();
                    });

                    actions.appendChild(reloadBtn);
                    actions.appendChild(closeBtn);
                    list.appendChild(actions);

                    rowElements.push(reloadBtn);
                    rowElements.push(closeBtn);

                    if (selectedRowIdx >= rowElements.length) selectedRowIdx = 0;
                    updateSelectionHighlight();
                }

                function activateSelectedRow(dir) {
                    if (selectedRowIdx < SETTING_DEFS.length) {
                        stepSetting(SETTING_DEFS[selectedRowIdx], dir || 1);
                    } else {
                        var el = rowElements[selectedRowIdx];
                        if (el) el.click();
                    }
                }

                function onSettingsKeyDown(e) {
                    if (!settingsOpen) return;
                    var code = e.keyCode || e.which;
                    if (code === 38) { // ArrowUp
                        e.preventDefault();
                        e.stopPropagation();
                        selectedRowIdx = (selectedRowIdx - 1 + rowElements.length) % rowElements.length;
                        updateSelectionHighlight();
                    } else if (code === 40) { // ArrowDown
                        e.preventDefault();
                        e.stopPropagation();
                        selectedRowIdx = (selectedRowIdx + 1) % rowElements.length;
                        updateSelectionHighlight();
                    } else if (code === 37) { // ArrowLeft
                        e.preventDefault();
                        e.stopPropagation();
                        if (selectedRowIdx < SETTING_DEFS.length) activateSelectedRow(-1);
                    } else if (code === 39) { // ArrowRight
                        e.preventDefault();
                        e.stopPropagation();
                        if (selectedRowIdx < SETTING_DEFS.length) activateSelectedRow(1);
                    } else if (code === 13 || code === 32) { // Enter / Space
                        e.preventDefault();
                        e.stopPropagation();
                        activateSelectedRow(1);
                    } else if (code === 27) { // Escape
                        e.preventDefault();
                        e.stopPropagation();
                        closeSettingsOverlay();
                    }
                }

                function pollGamepadForSettings() {
                    if (!settingsOpen) {
                        gpPollId = null;
                        return;
                    }
                    try {
                        var pads = navigator.getGamepads ? navigator.getGamepads() : [];
                        var now = performance.now();
                        for (var i = 0; i < pads.length; i++) {
                            var p = pads[i];
                            if (!p || !p.buttons) continue;
                            var pressed = function(idx) {
                                return p.buttons[idx] && p.buttons[idx].pressed;
                            };
                            var justPressed = function(idx) {
                                var cur = pressed(idx);
                                var prev = !!gpPrevButtons[idx];
                                gpPrevButtons[idx] = cur;
                                return cur && !prev;
                            };

                            var up = pressed(12) || (p.axes && p.axes[1] < -0.55);
                            var down = pressed(13) || (p.axes && p.axes[1] > 0.55);
                            var left = pressed(14) || (p.axes && p.axes[0] < -0.55);
                            var right = pressed(15) || (p.axes && p.axes[0] > 0.55);

                            if ((up || down || left || right) && (now - gpLastNavTime > 190)) {
                                gpLastNavTime = now;
                                if (up) {
                                    selectedRowIdx = (selectedRowIdx - 1 + rowElements.length) % rowElements.length;
                                    updateSelectionHighlight();
                                } else if (down) {
                                    selectedRowIdx = (selectedRowIdx + 1) % rowElements.length;
                                    updateSelectionHighlight();
                                } else if (left && selectedRowIdx < SETTING_DEFS.length) {
                                    activateSelectedRow(-1);
                                } else if (right && selectedRowIdx < SETTING_DEFS.length) {
                                    activateSelectedRow(1);
                                }
                            }
                            if (justPressed(0)) activateSelectedRow(1); // A button
                            if (justPressed(1)) { closeSettingsOverlay(); return; } // B button
                        }
                    } catch (e) {}
                    gpPollId = requestAnimationFrame(pollGamepadForSettings);
                }

                function ensureSettingsOverlay() {
                    var overlay = document.getElementById('xbox-tv-settings-overlay');
                    if (overlay || !document.body) return overlay;

                    overlay = document.createElement('div');
                    overlay.id = 'xbox-tv-settings-overlay';
                    overlay.style.cssText =
                        'position:fixed;inset:0;z-index:2147483647;' +
                        'background:rgba(0,0,0,0.78);display:none;' +
                        'align-items:center;justify-content:center;font-family:sans-serif;';

                    var card = document.createElement('div');
                    card.style.cssText =
                        'width:min(760px,92vw);max-height:88vh;background:#141619;' +
                        'border:2px solid #107C10;border-radius:14px;padding:18px 20px;' +
                        'display:flex;flex-direction:column;box-shadow:0 12px 40px rgba(0,0,0,0.8);';

                    var header = document.createElement('div');
                    header.style.cssText =
                        'display:flex;justify-content:space-between;align-items:baseline;margin-bottom:12px;';
                    var hTitle = document.createElement('div');
                    hTitle.textContent = 'Impostazioni Stream (Better xCloud)';
                    hTitle.style.cssText = 'color:#fff;font-size:20px;font-weight:700;';
                    var hSub = document.createElement('div');
                    hSub.textContent = 'Frecce/D-Pad: regola  \u2022  Indietro: chiudi';
                    hSub.style.cssText = 'color:#9aa4b2;font-size:12px;';
                    header.appendChild(hTitle);
                    header.appendChild(hSub);

                    var list = document.createElement('div');
                    list.id = 'xbox-tv-settings-list';
                    list.style.cssText = 'overflow-y:auto;padding-right:4px;';

                    card.appendChild(header);
                    card.appendChild(list);
                    overlay.appendChild(card);
                    overlay.addEventListener('click', function(e) {
                        if (e.target === overlay) closeSettingsOverlay();
                    });
                    document.body.appendChild(overlay);
                    return overlay;
                }

                function openSettingsOverlay() {
                    var overlay = ensureSettingsOverlay();
                    if (!overlay) return;
                    settingsOpen = true;
                    selectedRowIdx = 0;
                    gpPrevButtons = { 0: true, 1: true };
                    renderSettingsRows();
                    overlay.style.display = 'flex';
                    if (rowElements[0]) {
                        try { rowElements[0].focus(); } catch (e) {}
                    }
                    ensureGearButton();
                    window.addEventListener('keydown', onSettingsKeyDown, true);
                    if (!gpPollId) gpPollId = requestAnimationFrame(pollGamepadForSettings);
                }

                function closeSettingsOverlay() {
                    settingsOpen = false;
                    var overlay = document.getElementById('xbox-tv-settings-overlay');
                    if (overlay) overlay.style.display = 'none';
                    window.removeEventListener('keydown', onSettingsKeyDown, true);
                    if (gpPollId) {
                        cancelAnimationFrame(gpPollId);
                        gpPollId = null;
                    }
                    ensureGearButton();
                }

                window.__xboxTvToggleSettings = function() {
                    if (settingsOpen) closeSettingsOverlay();
                    else openSettingsOverlay();
                };
                window.__xboxTvCloseSettingsIfOpen = function() {
                    if (!settingsOpen) return false;
                    closeSettingsOverlay();
                    return true;
                };

                function onMediaEvent(e) {
                    var v = e && e.target;
                    if (!v || v.tagName !== 'VIDEO') return;
                    if (isWebRtcVideo(v)) {
                        if (v.videoWidth > 0 && v.videoHeight > 0) {
                            var res = v.videoWidth + 'x' + v.videoHeight;
                            if (res !== lastReportedRes) {
                                lastReportedRes = res;
                                if (window.$BRIDGE_NAME && window.$BRIDGE_NAME.onStreamInfo) {
                                    window.$BRIDGE_NAME.onStreamInfo(v.videoWidth, v.videoHeight);
                                }
                            }
                        }
                        syncViewportMode();
                    }
                }

                document.addEventListener('loadedmetadata', onMediaEvent, true);
                document.addEventListener('playing', onMediaEvent, true);
                document.addEventListener('resize', onMediaEvent, true);

                function syncViewportMode() {
                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head) return;

                    syncUiPerfStyle(head);
                    ensureGearButton();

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
                        var activeVideo = getActiveWebRtcVideo();
                        var useWebGl = (settings.playerType !== 'video') && !glFailed && activeVideo != null;
                        var videoFilterCss = useWebGl ? '' : getVideoPlayerFilterCss();

                        var desiredCss =
                            'video.' + PIXEL_CLASS + ' { ' +
                            'width: 1px !important; height: 1px !important; ' +
                            'opacity: 0 !important; position: absolute !important; ' +
                            'pointer-events: none !important; ' +
                            '} ' +
                            'video:not(.' + PIXEL_CLASS + '), #' + CANVAS_ID + ' { ' +
                            'width: 100vw !important; ' +
                            'height: 100vh !important; ' +
                            'max-width: 100vw !important; ' +
                            'max-height: 100vh !important; ' +
                            'object-fit: contain !important; ' +
                            '} ' +
                            (videoFilterCss ? ('video:not(.' + PIXEL_CLASS + ') { ' + videoFilterCss + ' }') : '');

                        if (!existingStyle) {
                            var style = document.createElement('style');
                            style.id = STYLE_ID;
                            style.textContent = desiredCss;
                            head.appendChild(style);
                        } else if (existingStyle.textContent !== desiredCss) {
                            existingStyle.textContent = desiredCss;
                        }

                        if (useWebGl) {
                            startWebGlOverlay(activeVideo);
                        } else {
                            stopWebGlOverlay();
                        }
                    } else {
                        stopWebGlOverlay();
                        removeSvgSharpnessFilter();
                        if (existingStyle && existingStyle.parentNode) {
                            existingStyle.parentNode.removeChild(existingStyle);
                        }
                    }

                    syncStatsTimer();
                }

                window.__xboxTvSyncMode = syncViewportMode;

                function scheduleSync() {
                    if (syncTimer !== null) return;
                    syncTimer = setTimeout(function() {
                        syncTimer = null;
                        syncViewportMode();
                    }, 200);
                }

                function attachHeadObserver() {
                    if (headObserved) return;
                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head || typeof MutationObserver === 'undefined') return;
                    headObserved = true;
                    var headObserver = new MutationObserver(scheduleSync);
                    headObserver.observe(head, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['content']
                    });
                }

                function initHeadWatcher() {
                    attachHeadObserver();
                    if (!headObserved && document.documentElement && typeof MutationObserver !== 'undefined') {
                        var rootWatcher = new MutationObserver(function() {
                            if (document.head) {
                                rootWatcher.disconnect();
                                syncViewportMode();
                                attachHeadObserver();
                            }
                        });
                        rootWatcher.observe(document.documentElement, { childList: true, subtree: false });
                    }
                }

                syncViewportMode();
                initHeadWatcher();

                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', function() {
                        syncViewportMode();
                        attachHeadObserver();
                    }, { once: true });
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
            })();
        """.trimIndent()
    }

    private fun configureBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "(function(){ return (window.__xboxTvCloseSettingsIfOpen && window.__xboxTvCloseSettingsIfOpen()) ? 'closed' : 'pass'; })();"
                        ) { result ->
                            if (result != "\"closed\"") {
                                performBackOrExit()
                            }
                        }
                    } else {
                        performBackOrExit()
                    }
                }
            }
        )
    }

    private fun performBackOrExit() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackPressedTime <= BACK_PRESS_EXIT_WINDOW_MS) {
                finish()
            } else {
                lastBackPressedTime = now
                Toast.makeText(
                    this,
                    R.string.press_back_again_to_exit,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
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

    private fun isGamepadNexusButton(event: KeyEvent): Boolean {
        if (!isGamepadSource(event.source)) return false
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) return true
        if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN && event.scanCode in 704..708) return true
        return false
    }

    private fun isXboxOrigin(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == "xbox.com" || host.endsWith(".xbox.com"))
    }

    private fun isTelemetryHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return TELEMETRY_HOST_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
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

        @JavascriptInterface
        fun onDecoderLost() {
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    R.string.decoder_lost_toast,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    companion object {
        private const val JS_LOG_TAG = "XboxTvJs"
        private const val JS_LOG_PREFIX = "[xboxtv]"
        private const val XBOX_CLOUD_URL = "https://play.xbox.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        private const val TARGET_MENU_VIEWPORT_WIDTH = 1280
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2_000L
        private const val LONG_PRESS_THRESHOLD_MS = 500L
        private const val BRIDGE_NAME = "XboxTvBridge"

        private val PROFILE_1080P = StreamProfile(1920, 1080, "1080p")
        private val PROFILE_720P = StreamProfile(1280, 720, "720p")

        private val TELEMETRY_HOST_SUFFIXES = setOf(
            "browser.events.data.microsoft.com",
            "vortex.data.microsoft.com",
            "dc.services.visualstudio.com",
            "clarity.ms",
            "c.bing.com",
            "c.msn.com"
        )
    }
}
