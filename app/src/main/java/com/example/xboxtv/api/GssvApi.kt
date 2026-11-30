package com.example.xboxtv.api

import android.content.Context
import android.util.Log
import com.example.xboxtv.XboxTvApp
import com.example.xboxtv.auth.AuthManager
import com.example.xboxtv.settings.AppSettings
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

/** A cloud title available to the user's offering (from `/v2/titles`). */
data class CloudTitle(val titleId: String, val productId: String?, val details: JSONObject)

data class QueueInfo(val state: String, val waitSeconds: Int? = null, val position: Int? = null)

/** xCloud gssv REST API (session lifecycle ported from XStreaming `xCloud/index.ts`). */
class GssvApi(
    private val client: OkHttpClient,
    private val auth: AuthManager,
    private val settings: AppSettings,
) {
    private var sessionPath: String? = null
    private var sessionHost: String? = null
    @Volatile var stopped = false
        private set
    var keepAliveSeconds = 20
        private set

    private suspend fun base(): String = auth.gssv().baseUri

    private suspend fun call(url: String, method: String = "GET", body: String? = null, extra: Map<String, String> = emptyMap()): String {
        suspend fun once(force: Boolean): String {
            val token = auth.gssv(force).token
            return Http.request(
                client, url, method, body,
                headers = mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json") + extra,
            )
        }
        return try {
            once(false)
        } catch (e: HttpException) {
            if (e.code == 401 || e.code == 403) once(true) else throw e
        }
    }

    // ---------------------------------------------------------------- catalog
    suspend fun titles(): List<CloudTitle> {
        val o = Http.parseObject(call("${base()}/v2/titles"))
        val arr = o.optJSONArray("results") ?: JSONArray()
        val out = ArrayList<CloudTitle>()
        arr.forEachObject { t ->
            val details = t.optJSONObject("details") ?: JSONObject()
            out += CloudTitle(t.optString("titleId"), details.optStringOrNull("productId"), details)
        }
        return out
    }

    suspend fun recentTitles(): List<CloudTitle> = runCatching {
        val o = Http.parseObject(call("${base()}/v2/titles/mru?mr=25"))
        val arr = o.optJSONArray("results") ?: JSONArray()
        val out = ArrayList<CloudTitle>()
        arr.forEachObject { t ->
            val details = t.optJSONObject("details") ?: JSONObject()
            out += CloudTitle(t.optString("titleId"), details.optStringOrNull("productId"), details)
        }
        out
    }.getOrDefault(emptyList())

    suspend fun waitTime(titleId: String): JSONObject? = runCatching {
        Http.parseObject(call("${base()}/v1/waittime/$titleId"))
    }.getOrNull()

    // ---------------------------------------------------------------- session
    private fun sessionUrl(resource: String = ""): String {
        val path = sessionPath ?: throw IllegalStateException("sessione non avviata")
        val url = if (path.startsWith("http")) path else "${sessionHost!!.trimEnd('/')}/${path.trimStart('/')}"
        return if (resource.isEmpty()) url else "$url/$resource"
    }

    // ---------------------------------------------------------------- persisted session (resume)
    private val prefs get() = XboxTvApp.instance.getSharedPreferences("xbox_session", Context.MODE_PRIVATE)

    private fun persist(titleId: String) {
        val path = sessionPath ?: return
        prefs.edit().putString("titleId", titleId).putString("path", path)
            .putString("host", sessionHost).putLong("at", System.currentTimeMillis()).apply()
    }

    /** Forget the persisted session (it ended on the server). */
    fun forgetSession() = prefs.edit().clear().apply()

    /** Stop local polling/keepalive but leave the cloud session alive so it can be resumed. */
    fun detach() { stopped = true }

    /** Re-attach to the still-running session of the same title (e.g. after the app was closed). */
    private suspend fun tryResume(titleId: String, onQueue: (QueueInfo) -> Unit): JSONObject? {
        val p = prefs
        val savedTitle = p.getString("titleId", null) ?: return null
        val savedPath = p.getString("path", null)
        val savedHost = p.getString("host", null)
        val age = System.currentTimeMillis() - p.getLong("at", 0)
        if (savedPath == null || savedHost == null || age > RESUME_WINDOW_MS) { forgetSession(); return null }
        if (savedTitle != titleId) {
            // A different game is still allocated: release it before starting the new one.
            sessionHost = savedHost; sessionPath = savedPath
            runCatching { call(sessionUrl(), "DELETE") }
            sessionPath = null
            forgetSession()
            return null
        }
        return try {
            sessionHost = savedHost; sessionPath = savedPath
            onQueue(QueueInfo("Resuming"))
            waitState(titleId, onQueue)
            val conf = Http.parseObject(call(sessionUrl("configuration")))
            conf.optInt("keepAlivePulseInSeconds", 20).takeIf { it > 0 }?.let { keepAliveSeconds = maxOf(it, 5) }
            persist(titleId)
            Log.i(TAG, "resumed session $savedPath")
            conf
        } catch (e: Exception) {
            Log.i(TAG, "persisted session not resumable: ${e.message}")
            sessionPath = null
            forgetSession()
            null
        }
    }

    suspend fun startSession(titleId: String, onQueue: (QueueInfo) -> Unit): JSONObject {
        stopped = false
        tryResume(titleId, onQueue)?.let { return it }
        val host = base()
        val osName = when (settings.resolution) {
            AppSettings.Resolution.R720 -> "android"
            AppSettings.Resolution.R1080 -> "windows"
            AppSettings.Resolution.R1080HQ -> "tizen"
        }
        val deviceInfo = JSONObject()
            .put("appInfo", JSONObject().put("env", JSONObject()
                .put("clientAppId", "www.xbox.com").put("clientAppType", "browser")
                .put("clientAppVersion", "29.9.35").put("clientSdkVersion", "10.6.8")
                .put("httpEnvironment", "prod").put("sdkInstallId", "")))
            .put("dev", JSONObject()
                .put("hw", JSONObject().put("make", "Microsoft").put("model", "unknown")
                    .put("platformType", "desktop").put("sdktype", "web"))
                .put("os", JSONObject().put("name", osName).put("ver", "22631.2715").put("platform", "desktop"))
                .put("displayInfo", JSONObject()
                    .put("dimensions", JSONObject().put("widthInPixels", 4096).put("heightInPixels", 2160))
                    .put("pixelDensity", JSONObject().put("dpiX", 1).put("dpiY", 1)))
                .put("browser", JSONObject().put("browserName", "edge").put("browserVersion", "140.0.3485.66")))
        val tzMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        val body = JSONObject()
            .put("clientSessionId", "")
            .put("titleId", titleId)
            .put("systemUpdateGroup", "")
            .put("settings", JSONObject()
                .put("nanoVersion", "V3;WebrtcTransport.dll")
                .put("enableTextToSpeech", false)
                .put("highContrast", 0)
                .put("locale", settings.locale)
                .put("useIceConnection", false)
                .put("timezoneOffsetMinutes", tzMinutes)
                .put("sdkType", "web")
                .put("osName", osName))
            .put("serverId", "")
            .put("fallbackRegionNames", JSONArray())
        val res = Http.parseObject(
            call("$host/v5/sessions/cloud/play", "POST", body.toString(), mapOf("X-MS-Device-Info" to deviceInfo.toString()))
        )
        sessionHost = host
        sessionPath = res.getString("sessionPath")
        persist(titleId)
        Log.i(TAG, "session started: $sessionPath")
        waitState(titleId, onQueue)
        val conf = Http.parseObject(call(sessionUrl("configuration")))
        conf.optInt("keepAlivePulseInSeconds", 20).takeIf { it > 0 }?.let { keepAliveSeconds = maxOf(it, 5) }
        return conf
    }

    private suspend fun waitState(titleId: String, onQueue: (QueueInfo) -> Unit) {
        var lastWaitFetch = 0L
        var connectSent = false
        while (!stopped) {
            val s = Http.parseObject(call(sessionUrl("state")))
            s.optStringOrNull("transferUri")?.let { sessionHost = it }
            when (val state = s.optString("state")) {
                "Provisioned" -> { onQueue(QueueInfo(state)); return }
                "WaitingForResources", "Provisioning" -> {
                    var wait: Int? = when {
                        s.has("estimatedTotalWaitTimeInSeconds") -> s.optInt("estimatedTotalWaitTimeInSeconds")
                        s.has("estimatedAllocationTimeInSeconds") ->
                            s.optInt("estimatedAllocationTimeInSeconds") + s.optInt("estimatedProvisioningTimeInSeconds")
                        else -> s.optJSONObject("waitingDetails")?.optInt("estimatedWaitInSeconds")?.takeIf { it > 0 }
                    }
                    var pos: Int? = s.optInt("position", -1).takeIf { it >= 0 }
                        ?: s.optJSONObject("waitingDetails")?.optInt("position", -1)?.takeIf { it >= 0 }
                    val now = System.currentTimeMillis()
                    if (wait == null && state == "WaitingForResources" && now - lastWaitFetch > 15_000) {
                        lastWaitFetch = now
                        waitTime(titleId)?.let { w ->
                            wait = w.optInt("estimatedTotalWaitTimeInSeconds").takeIf { it > 0 }
                            if (w.has("position")) pos = w.optInt("position")
                        }
                    }
                    onQueue(QueueInfo(state, wait, pos))
                    delay(1000)
                }
                "ReadyToConnect" -> {
                    onQueue(QueueInfo(state))
                    if (!connectSent) {
                        connectSent = true
                        val userToken = auth.transferToken()
                        call(sessionUrl("connect"), "POST", JSONObject().put("userToken", userToken).toString())
                    }
                    delay(500)
                }
                "Failed" -> throw IllegalStateException(
                    "Avvio fallito: " + (s.optJSONObject("errorDetails")?.optString("message") ?: "errore sconosciuto")
                )
                else -> throw IllegalStateException("Stato sessione inatteso: $state")
            }
        }
        throw IllegalStateException("Avvio annullato")
    }

    /** POST the local offer, then poll until the server answer is available. Returns the answer SDP. */
    suspend fun exchangeSdp(offerSdp: String): String {
        val body = JSONObject()
            .put("messageType", "offer")
            .put("sdp", offerSdp)
            .put("configuration", JSONObject()
                .put("chatConfiguration", JSONObject()
                    .put("bytesPerSample", 2).put("expectedClipDurationMs", 20)
                    .put("format", JSONObject().put("codec", "opus").put("container", "webm"))
                    .put("numChannels", 1).put("sampleFrequencyHz", 24000))
                .put("chat", JSONObject().put("minVersion", 1).put("maxVersion", 1))
                .put("control", JSONObject().put("minVersion", 1).put("maxVersion", 3))
                .put("input", JSONObject().put("minVersion", 1).put("maxVersion", 8))
                .put("message", JSONObject().put("minVersion", 1).put("maxVersion", 1)))
        call(sessionUrl("sdp"), "POST", body.toString())
        repeat(60) {
            if (stopped) throw IllegalStateException("Avvio annullato")
            val text = call(sessionUrl("sdp"))
            if (text.isNotBlank()) {
                val res = Http.parseObject(text)
                res.optStringOrNull("exchangeResponse")?.let { ex ->
                    val answer = JSONObject(ex)
                    return answer.optStringOrNull("sdp")
                        ?: throw IllegalStateException("SDP rifiutato: ${answer.optString("status")}")
                }
            }
            delay(1000)
        }
        throw IllegalStateException("Timeout risposta SDP")
    }

    /** Sends local ICE candidates and returns the remote ones. */
    suspend fun exchangeIce(candidates: JSONArray): JSONArray {
        call(sessionUrl("ice"), "POST", JSONObject().put("messageType", "iceCandidate").put("candidate", candidates).toString())
        repeat(60) {
            if (stopped) throw IllegalStateException("Avvio annullato")
            val text = call(sessionUrl("ice"))
            if (text.isNotBlank()) {
                val res = Http.parseObject(text)
                res.optStringOrNull("exchangeResponse")?.let { return JSONArray(it) }
            }
            delay(1000)
        }
        throw IllegalStateException("Timeout candidati ICE")
    }

    /** Current session state, or null if the session no longer exists (quit / expired). */
    suspend fun sessionState(): String? {
        if (sessionPath == null) return null
        return try {
            Http.parseObject(call(sessionUrl("state"))).optString("state").ifBlank { null }
        } catch (e: HttpException) {
            if (e.code == 404 || e.code == 410) null else "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }
    }

    suspend fun keepAlive() {
        prefs.edit().putLong("at", System.currentTimeMillis()).apply()
        runCatching { call(sessionUrl("keepalive"), "POST", "{}") }
            .onFailure { Log.w(TAG, "keepalive failed: ${it.message}") }
    }

    suspend fun stopSession() {
        stopped = true
        if (sessionPath == null) return
        runCatching { call(sessionUrl(), "DELETE") }
        sessionPath = null
    }

    companion object {
        private const val TAG = "XboxTvGssv"
        /** How long after the last keepalive we try to re-attach to a session. */
        private const val RESUME_WINDOW_MS = 15 * 60_000L
    }
}
