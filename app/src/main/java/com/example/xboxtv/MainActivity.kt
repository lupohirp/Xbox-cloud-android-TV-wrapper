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
 * Better xCloud-style `tizen` 1080p-HQ session unlocking, WebRTC SDP H.264 High Profile
 * + 20 Mbps bitrate patching, WebGL2 AMD FidelityFX CAS rendering, and UI performance
 * optimizations for Smart TVs.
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
        // (1280px TV-readable UI) and In-Game Mode (1920x1080 integer 1:2 on 4K).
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
        val (downMbps, _) = getNetworkBandwidthInfo()

        return if (panelWidth >= 1920 &&
            panelHeight >= 1080 &&
            supportsHardwareAvc(1920, 1080, 60.0) &&
            (downMbps == null || downMbps >= MIN_MBPS_FOR_1080P)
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
        val gameScale = computeViewportScale(profile.width)

        return """
            (function() {
                if (window.__xboxTv1080pInjected) return;
                window.__xboxTv1080pInjected = true;

                // Silence noisy React/xCloud telemetry logs across WebView IPC -> logcat.
                try {
                    var noop = function() {};
                    console.log = noop;
                    console.info = noop;
                    console.debug = noop;
                } catch (e) {}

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

                function installFetch1080pHqHook() {
                    if (typeof window.fetch !== 'function') return;
                    var nativeFetch = window.fetch.bind(window);

                    function generateMsDeviceInfo() {
                        return {
                            appInfo: {
                                env: {
                                    clientAppId: window.location.host,
                                    clientAppType: 'browser',
                                    clientAppVersion: '26.1.97',
                                    clientSdkVersion: '10.3.7',
                                    httpEnvironment: 'prod',
                                    sdkInstallId: ''
                                }
                            },
                            dev: {
                                os: { name: 'tizen', ver: '22631.2715', platform: 'desktop' },
                                hw: { make: 'Microsoft', model: 'unknown', sdktype: 'web' },
                                browser: { browserName: 'chrome', browserVersion: '131.0.0.0' },
                                displayInfo: {
                                    dimensions: { widthInPixels: 4096, heightInPixels: 2160 },
                                    pixelDensity: { dpiX: 1, dpiY: 1 }
                                }
                            }
                        };
                    }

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
                                    headers['x-ms-device-info'] = JSON.stringify(generateMsDeviceInfo());
                                    var bodyText = await clone.text();
                                    if (bodyText) {
                                        try {
                                            var bodyObj = JSON.parse(bodyText);
                                            if (bodyObj && bodyObj.settings) {
                                                bodyObj.settings.osName = 'tizen';
                                            }
                                            bodyText = JSON.stringify(bodyObj);
                                        } catch (e) {}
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

                installFetch1080pHqHook();

                function installWebRtcQualityHooks() {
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

                    function patchSdp(sdp) {
                        if (!sdp || typeof sdp !== 'string') return sdp;
                        var eol = sdp.indexOf('\r\n') !== -1 ? '\r\n' : '\n';
                        var lines = sdp.split(eol);
                        var mStart = -1;
                        var mEnd = lines.length;
                        for (var i = 0; i < lines.length; i++) {
                            if (lines[i].indexOf('m=video ') === 0) {
                                mStart = i;
                            } else if (mStart !== -1 && lines[i].indexOf('m=') === 0) {
                                mEnd = i;
                                break;
                            }
                        }
                        if (mStart === -1) return sdp;

                        var h264Pts = {};
                        var rtxApt = {};
                        var fmtpMap = {};
                        for (var j = mStart + 1; j < mEnd; j++) {
                            var line = lines[j];
                            var rtpMatch = line.match(/^a=rtpmap:(\d+)\s+H264\//i);
                            if (rtpMatch) {
                                h264Pts[rtpMatch[1]] = true;
                            }
                            var fmtpMatch = line.match(/^a=fmtp:(\d+)\s+(.*)$/);
                            if (fmtpMatch) {
                                fmtpMap[fmtpMatch[1]] = { index: j, params: fmtpMatch[2] };
                                var aptMatch = fmtpMatch[2].match(/apt=(\d+)/);
                                if (aptMatch) {
                                    rtxApt[fmtpMatch[1]] = aptMatch[1];
                                }
                            }
                        }

                        var h264Ids = Object.keys(h264Pts);
                        if (h264Ids.length === 0) return sdp;

                        function ptScore(pt) {
                            var entry = fmtpMap[pt];
                            var params = entry ? entry.params.toLowerCase() : '';
                            var m = params.match(/profile-level-id=([0-9a-f]{2})/);
                            if (m && m[1] === '64') return 0;
                            if (m && m[1] === '4d') return 1;
                            return 2;
                        }

                        h264Ids.sort(function(a, b) { return ptScore(a) - ptScore(b); });

                        // Reorder m=video payload types with H.264 High/Main first
                        var mParts = lines[mStart].split(' ');
                        if (mParts.length > 3) {
                            var header = mParts.slice(0, 3);
                            var pts = mParts.slice(3);
                            var used = {};
                            var ordered = [];
                            h264Ids.forEach(function(pt) {
                                if (pts.indexOf(pt) !== -1 && !used[pt]) {
                                    ordered.push(pt);
                                    used[pt] = true;
                                    Object.keys(rtxApt).forEach(function(rtxPt) {
                                        if (rtxApt[rtxPt] === pt && pts.indexOf(rtxPt) !== -1 && !used[rtxPt]) {
                                            ordered.push(rtxPt);
                                            used[rtxPt] = true;
                                        }
                                    });
                                }
                            });
                            pts.forEach(function(pt) {
                                if (!used[pt]) ordered.push(pt);
                            });
                            lines[mStart] = header.concat(ordered).join(' ');
                        }

                        // Boost bitrate hints on H.264 fmtp lines
                        h264Ids.forEach(function(pt) {
                            var entry = fmtpMap[pt];
                            if (!entry) return;
                            var p = entry.params;
                            if (p.indexOf('x-google-max-bitrate') === -1) {
                                p += ';x-google-min-bitrate=10000;x-google-start-bitrate=15000;x-google-max-bitrate=20000';
                                lines[entry.index] = 'a=fmtp:' + pt + ' ' + p;
                            }
                        });

                        // Ensure b=AS:20000 exists in the m=video section
                        var hasBas = false;
                        var insertPos = mStart + 1;
                        for (var k = mStart + 1; k < mEnd; k++) {
                            if (lines[k].indexOf('c=') === 0) {
                                insertPos = k + 1;
                            } else if (lines[k].indexOf('b=AS:') === 0) {
                                hasBas = true;
                                var curVal = parseInt(lines[k].substring(5), 10) || 0;
                                if (curVal < 20000) {
                                    lines[k] = 'b=AS:20000';
                                }
                                break;
                            }
                        }
                        if (!hasBas) {
                            lines.splice(insertPos, 0, 'b=AS:20000');
                        }

                        return lines.join(eol);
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

                        if (typeof RTCPeerConnection !== 'undefined' && RTCPeerConnection.prototype) {
                            if (RTCPeerConnection.prototype.addTransceiver) {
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

                            ['setLocalDescription', 'setRemoteDescription'].forEach(function(fnName) {
                                var origFn = RTCPeerConnection.prototype[fnName];
                                if (typeof origFn !== 'function') return;
                                RTCPeerConnection.prototype[fnName] = function(desc) {
                                    if (desc && desc.sdp) {
                                        try {
                                            var patched = { type: desc.type, sdp: patchSdp(desc.sdp) };
                                            var restArgs = Array.prototype.slice.call(arguments, 1);
                                            var self = this;
                                            var origArgs = arguments;
                                            return origFn.apply(self, [patched].concat(restArgs))
                                                .catch(function() {
                                                    return origFn.apply(self, origArgs);
                                                });
                                        } catch (err) {}
                                    }
                                    return origFn.apply(this, arguments);
                                };
                            });
                        }
                    } catch (e) {}
                }

                installWebRtcQualityHooks();

                window.__xboxTvConfig = {
                    menuWidth: $TARGET_MENU_VIEWPORT_WIDTH,
                    menuScale: '$menuScale',
                    gameWidth: ${profile.width},
                    gameScale: '$gameScale'
                };
                window.__xboxTvSharpness = $initialSharpness;

                var STYLE_ID = 'xbox-tv-1080p-style';
                var UI_PERF_STYLE_ID = 'xbox-tv-ui-perf-style';
                var CANVAS_ID = 'xbox-tv-webgl-canvas';
                var PIXEL_CLASS = 'xbox-tv-pixel';
                var lastReportedRes = '';
                var syncTimer = null;
                var headObserved = false;

                var glCanvas = null;
                var glCtx = null;
                var glUniforms = null;
                var glFailed = false;
                var renderToken = 0;
                var lastDrawTime = 0;
                var lastAppliedLevel = -1;
                var lastCanvasW = 0;
                var lastCanvasH = 0;

                function getPreset(level) {
                    if (level === 1) return { active: true, minIntervalMs: 0,  sharp: 2.0, contrast: 1.03, saturation: 1.05 };
                    if (level === 2) return { active: true, minIntervalMs: 21, sharp: 2.0, contrast: 1.03, saturation: 1.05 };
                    if (level === 3) return { active: true, minIntervalMs: 32, sharp: 2.0, contrast: 1.03, saturation: 1.05 };
                    return { active: false, minIntervalMs: 0, sharp: 0.0, contrast: 1.0, saturation: 1.0 };
                }

                function initWebGl2(canvas) {
                    if (glCtx && !glCtx.isContextLost()) return true;
                    var opts = {
                        antialias: false,
                        alpha: false,
                        depth: false,
                        desynchronized: true,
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

                    // AMD FidelityFX CAS (fast 5-tap mode) ported from Better xCloud WebGL2Player
                    var fsSrc =
                        '#version 300 es\n' +
                        'precision mediump float;\n' +
                        'precision mediump sampler2D;\n' +
                        'uniform sampler2D data;\n' +
                        'uniform vec2 iResolution;\n' +
                        'uniform vec2 texelSize;\n' +
                        'uniform float sharpenFactor;\n' +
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
                    glUniforms = {
                        data: gl.getUniformLocation(prog, 'data'),
                        iResolution: gl.getUniformLocation(prog, 'iResolution'),
                        texelSize: gl.getUniformLocation(prog, 'texelSize'),
                        sharpenFactor: gl.getUniformLocation(prog, 'sharpenFactor'),
                        contrast: gl.getUniformLocation(prog, 'contrast'),
                        saturation: gl.getUniformLocation(prog, 'saturation')
                    };
                    gl.uniform1i(glUniforms.data, 0);
                    lastAppliedLevel = -1;
                    lastCanvasW = 0;
                    lastCanvasH = 0;
                    return true;
                }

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

                function startWebGlOverlay(video, level) {
                    if (glFailed || !video) {
                        stopWebGlOverlay();
                        return;
                    }
                    var preset = getPreset(level);
                    if (!preset.active) {
                        stopWebGlOverlay();
                        return;
                    }

                    var canvas = ensureWebGlCanvas(video);
                    if (!canvas || !initWebGl2(canvas)) {
                        glFailed = true;
                        stopWebGlOverlay();
                        return;
                    }

                    canvas.style.display = 'block';
                    video.classList.add(PIXEL_CLASS);

                    var myToken = ++renderToken;
                    lastDrawTime = 0;

                    function renderFrame(now) {
                        if (myToken !== renderToken) return;
                        var activeLevel = typeof window.__xboxTvSharpness === 'number'
                            ? window.__xboxTvSharpness
                            : $initialSharpness;
                        var activePreset = getPreset(activeLevel);
                        if (!activePreset.active || !isWebRtcVideo(video)) {
                            stopWebGlOverlay();
                            return;
                        }

                        if (typeof video.requestVideoFrameCallback === 'function') {
                            video.requestVideoFrameCallback(renderFrame);
                        } else {
                            requestAnimationFrame(renderFrame);
                        }

                        var ts = typeof now === 'number' ? now : performance.now();
                        if (video.readyState >= 2 &&
                            !video.paused &&
                            !video.ended &&
                            video.videoWidth > 0 &&
                            (activePreset.minIntervalMs === 0 || (ts - lastDrawTime) >= activePreset.minIntervalMs)) {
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
                                if (lastAppliedLevel !== activeLevel) {
                                    glCtx.uniform1f(glUniforms.sharpenFactor, activePreset.sharp);
                                    glCtx.uniform1f(glUniforms.contrast, activePreset.contrast);
                                    glCtx.uniform1f(glUniforms.saturation, activePreset.saturation);
                                    lastAppliedLevel = activeLevel;
                                }
                                glCtx.texImage2D(glCtx.TEXTURE_2D, 0, glCtx.RGB, glCtx.RGB, glCtx.UNSIGNED_BYTE, video);
                                glCtx.drawArrays(glCtx.TRIANGLES, 0, 3);
                                lastDrawTime = ts;
                            } catch (err) {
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

                function ensureUiPerfStyle(head) {
                    if (document.getElementById(UI_PERF_STYLE_ID)) return;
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

                function isInGame() {
                    if (window.location.pathname.indexOf('/launch/') !== -1) {
                        return true;
                    }
                    return getActiveWebRtcVideo() !== null;
                }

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
                    } else if (!v.paused) {
                        // Pause background promo/splash trailers so menu scrolling stays responsive.
                        try { v.pause(); } catch (err) {}
                    }
                }

                document.addEventListener('loadedmetadata', onMediaEvent, true);
                document.addEventListener('playing', onMediaEvent, true);
                document.addEventListener('resize', onMediaEvent, true);

                function syncViewportMode() {
                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head) return;

                    ensureUiPerfStyle(head);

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
                            '}';

                        if (!existingStyle) {
                            var style = document.createElement('style');
                            style.id = STYLE_ID;
                            style.textContent = desiredCss;
                            head.appendChild(style);
                        } else if (existingStyle.textContent !== desiredCss) {
                            existingStyle.textContent = desiredCss;
                        }

                        var activeVideo = getActiveWebRtcVideo();
                        var level = typeof window.__xboxTvSharpness === 'number'
                            ? window.__xboxTvSharpness
                            : $initialSharpness;
                        if (activeVideo && getPreset(level).active) {
                            startWebGlOverlay(activeVideo, level);
                        } else {
                            stopWebGlOverlay();
                        }
                    } else {
                        stopWebGlOverlay();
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
    }

    companion object {
        private const val XBOX_CLOUD_URL = "https://play.xbox.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        private const val TARGET_MENU_VIEWPORT_WIDTH = 1280
        private const val BACK_PRESS_EXIT_WINDOW_MS = 2_000L
        private const val LONG_PRESS_THRESHOLD_MS = 500L
        private const val BRIDGE_NAME = "XboxTvBridge"

        private const val PREFS_NAME = "xbox_tv_prefs"
        private const val KEY_VIDEO_FILTER = "video_filter_v4"
        private const val DEFAULT_VIDEO_FILTER = 1

        private const val MIN_MBPS_FOR_1080P = 15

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
