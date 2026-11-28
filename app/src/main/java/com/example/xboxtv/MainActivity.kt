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
 * with native Gamepad API focus/input handling, Windows Desktop Client Hints,
 * H.264 High Profile prioritization, resolution-matched 1:2 4K viewport scaling,
 * and single-pass SVG sharpening presets toggleable from the TV remote.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var activeStreamProfile: StreamProfile
    private var isDocumentStartScriptRegistered = false
    private var pendingPermissionRequest: PermissionRequest? = null
    private var lastBackPressedTime = 0L
    private var sharpnessLevel = DEFAULT_VIDEO_FILTER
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

        sharpnessLevel = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getInt(KEY_VIDEO_FILTER, DEFAULT_VIDEO_FILTER)
            .coerceIn(0, 3)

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
            val scale1080 = computeViewportScale(TARGET_GAME_1080_WIDTH)
            val scale1440 = computeViewportScale(TARGET_GAME_1440_WIDTH)
            webView.evaluateJavascript(
                "window.__xboxTvConfig = { " +
                    "menuWidth: $TARGET_MENU_VIEWPORT_WIDTH, " +
                    "menuScale: '$menuScale', " +
                    "game1080Width: $TARGET_GAME_1080_WIDTH, " +
                    "game1080Scale: '$scale1080', " +
                    "game1440Width: $TARGET_GAME_1440_WIDTH, " +
                    "game1440Scale: '$scale1440' " +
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

        if (!isGamepadSource(event.source)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                (event.keyCode == KeyEvent.KEYCODE_MENU ||
                    event.keyCode == KeyEvent.KEYCODE_INFO ||
                    event.keyCode == KeyEvent.KEYCODE_SETTINGS ||
                    event.keyCode == KeyEvent.KEYCODE_PROG_BLUE)
            ) {
                cycleSharpnessLevel()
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
                            cycleSharpnessLevel()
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
        // (1280px TV-readable UI) and resolution-matched In-Game Mode (1920px or 2560px).
        webView.setInitialScale(0)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(XboxTvBridge(), BRIDGE_NAME)

        val xcloudScript = buildXCloudScript(activeStreamProfile, sharpnessLevel)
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
                    view?.evaluateJavascript(
                        buildXCloudScript(activeStreamProfile, sharpnessLevel),
                        null
                    )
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

    private fun cycleSharpnessLevel() {
        sharpnessLevel = (sharpnessLevel + 1) % 4
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putInt(KEY_VIDEO_FILTER, sharpnessLevel)
            .apply()

        if (::webView.isInitialized) {
            webView.evaluateJavascript(
                "window.__xboxTvSetSharpness && window.__xboxTvSetSharpness($sharpnessLevel);",
                null
            )
        }

        val labelRes = when (sharpnessLevel) {
            0 -> R.string.sharpness_off
            1 -> R.string.sharpness_low
            2 -> R.string.sharpness_medium
            else -> R.string.sharpness_high
        }
        Toast.makeText(
            this,
            getString(R.string.sharpness_toast, getString(labelRes)),
            Toast.LENGTH_SHORT
        ).show()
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

    private fun buildXCloudScript(profile: StreamProfile, initialSharpness: Int): String {
        val menuScale = computeViewportScale(TARGET_MENU_VIEWPORT_WIDTH)
        val scale1080 = computeViewportScale(TARGET_GAME_1080_WIDTH)
        val scale1440 = computeViewportScale(TARGET_GAME_1440_WIDTH)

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

                function prioritizeH264HighProfile() {
                    function codecScore(c) {
                        if (!c || !c.mimeType) return 3;
                        if (c.mimeType.toLowerCase() === 'video/h264') {
                            var fmtp = (c.sdpFmtpLine || '').toLowerCase();
                            var m = fmtp.match(/profile-level-id=([0-9a-f]{2})/);
                            if (m && m[1] === '64') return 0;
                            if (m && m[1] === '4d') return 1;
                            return 2;
                        }
                        return 3;
                    }

                    function sortCodecs(codecs) {
                        return codecs
                            .map(function(c, idx) { return { c: c, idx: idx, s: codecScore(c) }; })
                            .sort(function(a, b) { return a.s !== b.s ? a.s - b.s : a.idx - b.idx; })
                            .map(function(item) { return item.c; });
                    }

                    try {
                        if (typeof RTCRtpTransceiver !== 'undefined' &&
                            RTCRtpTransceiver.prototype &&
                            RTCRtpTransceiver.prototype.setCodecPreferences) {
                            var origSetPrefs = RTCRtpTransceiver.prototype.setCodecPreferences;
                            RTCRtpTransceiver.prototype.setCodecPreferences = function(codecs) {
                                if (Array.isArray(codecs) && codecs.some(function(c) {
                                    return c && c.mimeType && c.mimeType.toLowerCase().indexOf('video/') === 0;
                                })) {
                                    try {
                                        return origSetPrefs.call(this, sortCodecs(codecs));
                                    } catch (err) {}
                                }
                                return origSetPrefs.call(this, codecs);
                            };
                        }

                        if (typeof RTCPeerConnection !== 'undefined' &&
                            RTCPeerConnection.prototype &&
                            RTCPeerConnection.prototype.addTransceiver) {
                            var origAddTransceiver = RTCPeerConnection.prototype.addTransceiver;
                            RTCPeerConnection.prototype.addTransceiver = function(trackOrKind) {
                                var tr = origAddTransceiver.apply(this, arguments);
                                try {
                                    var isVideo = trackOrKind === 'video' ||
                                        (trackOrKind && trackOrKind.kind === 'video') ||
                                        (tr && tr.receiver && tr.receiver.track && tr.receiver.track.kind === 'video');
                                    if (isVideo && tr && typeof tr.setCodecPreferences === 'function' &&
                                        typeof RTCRtpReceiver !== 'undefined' &&
                                        RTCRtpReceiver.getCapabilities) {
                                        var caps = RTCRtpReceiver.getCapabilities('video');
                                        if (caps && caps.codecs && caps.codecs.length) {
                                            tr.setCodecPreferences(sortCodecs(caps.codecs));
                                        }
                                    }
                                } catch (err) {}
                                return tr;
                            };
                        }
                    } catch (e) {}
                }

                prioritizeH264HighProfile();

                window.__xboxTvConfig = {
                    menuWidth: $TARGET_MENU_VIEWPORT_WIDTH,
                    menuScale: '$menuScale',
                    game1080Width: $TARGET_GAME_1080_WIDTH,
                    game1080Scale: '$scale1080',
                    game1440Width: $TARGET_GAME_1440_WIDTH,
                    game1440Scale: '$scale1440'
                };
                window.__xboxTvSharpness = $initialSharpness;

                var STYLE_ID = 'xbox-tv-1080p-style';
                var SVG_ID = 'xbox-tv-svg-filters';
                var MATRIX_ID = 'xbox-tv-sharpen-matrix';
                var SVG_NS = 'http://www.w3.org/2000/svg';
                var lastReportedRes = '';
                var syncTimer = null;

                function removeSvgSharpnessFilter() {
                    var svg = document.getElementById(SVG_ID);
                    if (svg && svg.parentNode) {
                        svg.parentNode.removeChild(svg);
                    }
                }

                function ensureSvgSharpnessFilter(level) {
                    if (level !== 1 && level !== 2) {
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

                    var kernel = level === 1
                        ? '0 -0.34 0 -0.34 2.36 -0.34 0 -0.34 0'
                        : '0 -0.55 0 -0.55 3.2 -0.55 0 -0.55 0';

                    var matrixEl = document.getElementById(MATRIX_ID);
                    if (matrixEl && matrixEl.getAttribute('kernelMatrix') !== kernel) {
                        matrixEl.setAttribute('kernelMatrix', kernel);
                    }
                }

                function getVideoFilterCss(level) {
                    // Levels 1 & 2 use a single-pass SVG convolution only (no chained contrast/saturate
                    // offscreen pass), cutting GPU filter work drastically while keeping crisp edges.
                    if (level === 1 || level === 2) {
                        return 'filter: url(#xbox-tv-sharpen) !important;';
                    }
                    if (level === 3) {
                        return 'filter: contrast(1.07) saturate(1.08) !important;';
                    }
                    // Level 0: omit CSS filter completely so Chromium keeps zero-copy hardware overlay.
                    return '';
                }

                function isWebRtcVideo(v) {
                    return v != null && v.srcObject != null;
                }

                function getActiveVideoWidth() {
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        if (isWebRtcVideo(v) && v.videoWidth > 0) {
                            return v.videoWidth;
                        }
                    }
                    return 0;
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
                        game1080Width: $TARGET_GAME_1080_WIDTH,
                        game1080Scale: '$scale1080',
                        game1440Width: $TARGET_GAME_1440_WIDTH,
                        game1440Scale: '$scale1440'
                    };
                    var inGame = isInGame();
                    if (!inGame) {
                        lastReportedRes = '';
                    }

                    // Match the viewport to 1920x1080 by default (exact 1:2 integer scale on 4K TVs),
                    // switching to 2560x1440 only when the incoming WebRTC stream is actually 1440p.
                    var activeVideoW = inGame ? getActiveVideoWidth() : 0;
                    var use1440 = activeVideoW >= 2560;
                    var targetGameW = use1440 ? cfg.game1440Width : cfg.game1080Width;
                    var targetGameScale = use1440 ? cfg.game1440Scale : cfg.game1080Scale;

                    var targetContent = inGame
                        ? ('width=' + targetGameW + ', initial-scale=' + targetGameScale + ', minimum-scale=' + targetGameScale + ', maximum-scale=' + targetGameScale + ', user-scalable=no')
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
                        var level = typeof window.__xboxTvSharpness === 'number'
                            ? window.__xboxTvSharpness
                            : $initialSharpness;
                        ensureSvgSharpnessFilter(level);
                        var filterCss = getVideoFilterCss(level);
                        var desiredCss =
                            'video { ' +
                            'width: 100vw !important; ' +
                            'height: 100vh !important; ' +
                            'max-width: 100vw !important; ' +
                            'max-height: 100vh !important; ' +
                            'object-fit: contain !important;' +
                            (filterCss ? ' ' + filterCss : '') +
                            ' }';

                        if (!existingStyle) {
                            var style = document.createElement('style');
                            style.id = STYLE_ID;
                            style.textContent = desiredCss;
                            head.appendChild(style);
                        } else if (existingStyle.textContent !== desiredCss) {
                            existingStyle.textContent = desiredCss;
                        }
                    } else {
                        removeSvgSharpnessFilter();
                        if (existingStyle && existingStyle.parentNode) {
                            existingStyle.parentNode.removeChild(existingStyle);
                        }
                    }
                }

                window.__xboxTvSyncMode = syncViewportMode;
                window.__xboxTvSetSharpness = function(level) {
                    window.__xboxTvSharpness = level;
                    syncViewportMode();
                };

                function scheduleSync() {
                    if (syncTimer !== null) return;
                    var delay = isInGame() ? 500 : 200;
                    syncTimer = setTimeout(function() {
                        syncTimer = null;
                        syncViewportMode();
                    }, delay);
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
        private const val TARGET_GAME_1080_WIDTH = 1920
        private const val TARGET_GAME_1440_WIDTH = 2560
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2_000L
        private const val LONG_PRESS_THRESHOLD_MS = 500L
        private const val BRIDGE_NAME = "XboxTvBridge"

        private const val PREFS_NAME = "xbox_tv_prefs"
        private const val KEY_VIDEO_FILTER = "video_filter_v2"
        private const val DEFAULT_VIDEO_FILTER = 1

        private const val MIN_MBPS_FOR_1440P = 30
        private const val MIN_MBPS_FOR_1080P = 15

        private val PROFILE_1440P = StreamProfile(2560, 1440, "1440p")
        private val PROFILE_1080P = StreamProfile(1920, 1080, "1080p")
        private val PROFILE_720P = StreamProfile(1280, 720, "720p")
    }
}
