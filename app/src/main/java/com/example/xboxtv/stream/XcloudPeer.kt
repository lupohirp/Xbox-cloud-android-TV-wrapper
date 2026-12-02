package com.example.xboxtv.stream

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.example.xboxtv.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Native WebRTC peer for xCloud: data channels (input/control/message/chat), SDP munging,
 * ICE, input reports, rumble and system UI messages. Port of XStreaming `src/webrtc`.
 */
class XcloudPeer(
    context: Context,
    val eglBase: EglBase,
    private val settings: AppSettings,
    private val listener: Listener,
) {
    interface Listener {
        fun onVideoTrack(track: VideoTrack)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
        fun onRumble(left: Float, right: Float, durationMs: Int)
        /** Server-rendered message dialog. Call [complete] with the chosen button index. */
        fun onMessageDialog(title: String, text: String, buttons: List<String>, cancelIndex: Int, complete: (Int) -> Unit)
        fun onLog(line: String)
        /** The server ended the session (game quit from the Xbox guide, idle timeout, ...). */
        fun onServerDisconnect(reason: String)
        /** Fire-and-forget system UI notification (e.g. remaining game time on free tiers). */
        fun onSystemNotification(target: String, content: String)
    }

    private val factory: PeerConnectionFactory
    private val pc: PeerConnection
    private val channels = HashMap<String, DataChannel>()
    private val localCandidates = ArrayList<IceCandidate>()
    private val gatheringDone = CompletableDeferred<Unit>()

    private val inputThread = HandlerThread("xcloud-input").apply { start() }
    private val inputHandler = Handler(inputThread.looper)
    private val latestFrame = AtomicReference(GamepadFrame())
    private var lastSentFrame: GamepadFrame? = null
    private var lastSentAt = 0L
    private var inputSeq = 0
    @Volatile private var inputRunning = false
    @Volatile private var closed = false

    // message channel state
    private val cvPrefix = UUID.randomUUID().toString().replace("-", "")
    private var cvCounter = 0
    private var handshakeDone = false

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoDecoderFactory(H264ProfilesDecoderFactory(eglBase.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, false, false))
            .createPeerConnectionFactory()
        adm.release()

        val ice = listOf(
            "stun:worldaz.relay.teams.microsoft.com:3478",
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
        ).map { PeerConnection.IceServer.builder(it).createIceServer() }
        val config = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) { log("ICE $s") }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
            }
            override fun onIceCandidate(c: IceCandidate) { synchronized(localCandidates) { localCandidates += c } }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                log("connection $s")
                listener.onConnectionState(s)
            }
            override fun onAddTrack(r: RtpReceiver, streams: Array<out MediaStream>) {}
            override fun onTrack(t: RtpTransceiver) {
                val track = t.receiver.track()
                if (track is VideoTrack) listener.onVideoTrack(track)
                if (track is AudioTrack) track.setEnabled(true)
            }
        }) ?: throw IllegalStateException("PeerConnection non creata")

        openChannel("input", ordered = true, protocol = "1.0")
        openChannel("chat", ordered = true, protocol = "chatV1")
        openChannel("control", ordered = true, protocol = "controlV1")
        openChannel("message", ordered = true, protocol = "messageV1")

        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
        )
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        listener.onLog(s)
    }

    // ------------------------------------------------------------------ SDP / ICE

    suspend fun createOffer(): String {
        val offer = suspendCoroutine<SessionDescription?> { cont ->
            pc.createOffer(object : SdpAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
                override fun onCreateFailure(error: String) = cont.resume(null)
            }, MediaConstraints())
        } ?: throw IllegalStateException("createOffer fallito")
        val munged = mungeSdp(offer.description)
        val local = SessionDescription(SessionDescription.Type.OFFER, munged)
        setDescription(local, remote = false)
        return munged
    }

    suspend fun setRemoteAnswer(sdp: String) {
        setDescription(SessionDescription(SessionDescription.Type.ANSWER, sdp), remote = true)
        sdp.split("\r\n").filter { it.startsWith("m=video") || (it.startsWith("a=fmtp") && "profile-level-id" in it) }
            .take(3).forEach { log("answer $it") }
    }

    private suspend fun setDescription(desc: SessionDescription, remote: Boolean) {
        val err = suspendCoroutine<String?> { cont ->
            val obs = object : SdpAdapter() {
                override fun onSetSuccess() = cont.resume(null)
                override fun onSetFailure(error: String) = cont.resume(error)
            }
            if (remote) pc.setRemoteDescription(obs, desc) else pc.setLocalDescription(obs, desc)
        }
        if (err != null) throw IllegalStateException("SDP ${if (remote) "remoto" else "locale"}: $err")
    }

    /** Local ICE candidates in the JSON format expected by xCloud `/ice`. */
    suspend fun localCandidatesJson(): JSONArray {
        withTimeoutOrNull(3000) { gatheringDone.await() }
        val arr = JSONArray()
        synchronized(localCandidates) {
            localCandidates.forEach { c ->
                arr.put(JSONObject()
                    .put("candidate", c.sdp.removePrefix("a="))
                    .put("sdpMid", c.sdpMid)
                    .put("sdpMLineIndex", c.sdpMLineIndex))
            }
        }
        return arr
    }

    fun addRemoteCandidates(arr: JSONArray) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cand = o.optString("candidate")
            if (cand.isBlank() || cand == "a=end-of-candidates") continue
            if (cand.contains("UDP") && cand.contains("tcptype")) continue
            pc.addIceCandidate(IceCandidate(o.optString("sdpMid", "0"), o.optString("sdpMLineIndex", "0").toDouble().toInt(), cand.removePrefix("a=")))
        }
    }

    /** Prefer the configured H.264 profile and optionally cap the bitrate (port of XStreaming setCodec). */
    private fun mungeSdp(sdp: String): String {
        var lines = sdp.split("\r\n").toMutableList()
        val prefixes = settings.codecProfile.prefixes
        if (prefixes.isNotEmpty()) {
            val re = Regex("^a=fmtp:(\\d+).*profile-level-id=([0-9a-fA-F]{6})")
            val found = lines.mapNotNull { re.find(it) }
            val preferred = prefixes.flatMap { p ->
                found.filter { it.groupValues[2].lowercase().startsWith(p) }.map { it.groupValues[1] }
            }
            if (preferred.isNotEmpty()) {
                val i = lines.indexOfFirst { it.startsWith("m=video") }
                if (i >= 0) {
                    val parts = lines[i].trim().split(" ")
                    val ids = parts.drop(3).filterNot { it in preferred }
                    lines[i] = (parts.take(3) + preferred + ids).joinToString(" ")
                }
            }
        }
        val kbps = settings.maxBitrateKbps
        if (kbps > 0) {
            val i = lines.indexOfFirst { it.startsWith("m=video") }
            if (i >= 0) {
                val cLine = (i + 1 until lines.size).firstOrNull { lines[it].startsWith("c=") }
                lines.add((cLine ?: i) + 1, "b=AS:$kbps")
            }
        }
        lines = lines.toMutableList()
        return lines.joinToString("\r\n")
    }

    // ------------------------------------------------------------------ data channels

    private fun openChannel(name: String, ordered: Boolean, protocol: String) {
        val init = DataChannel.Init().apply {
            this.ordered = ordered
            this.protocol = protocol
        }
        val dc = pc.createDataChannel(name, init) ?: throw IllegalStateException("data channel $name")
        channels[name] = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                log("channel $name ${dc.state()}")
                if (dc.state() == DataChannel.State.OPEN && name == "message") sendHandshake()
                if (dc.state() == DataChannel.State.CLOSED && name == "input") inputRunning = false
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                when (name) {
                    "message" -> onMessageChannel(String(bytes, StandardCharsets.UTF_8))
                    "input" -> onInputChannel(bytes)
                    "control" -> log("control <- ${String(bytes, StandardCharsets.UTF_8).take(200)}")
                }
            }
        })
    }

    private fun send(name: String, data: ByteBuffer): Boolean {
        val dc = channels[name] ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return dc.send(DataChannel.Buffer(data, true))
    }

    private fun sendText(name: String, text: String) {
        if (name != "input") log("$name -> ${text.take(200)}")
        send(name, ByteBuffer.wrap(text.toByteArray(StandardCharsets.UTF_8)))
    }

    // message channel ---------------------------------------------------------------
    private fun nextCv(): String = "$cvPrefix.${++cvCounter}"

    private fun incrementCv(cv: String?): String {
        if (cv.isNullOrBlank()) return nextCv()
        val parts = cv.split(".").toMutableList()
        val last = parts.last().toIntOrNull() ?: return "$cv.1"
        parts[parts.size - 1] = (last + 1).toString()
        return parts.joinToString(".")
    }

    private fun sendHandshake() {
        sendText("message", JSONObject()
            .put("type", "Handshake").put("version", "messageV1")
            .put("id", UUID.randomUUID().toString()).put("cv", nextCv()).toString())
    }

    private fun sendMessage(target: String, content: JSONObject) {
        sendText("message", JSONObject()
            .put("type", "Message").put("content", content.toString())
            .put("id", UUID.randomUUID().toString()).put("target", target).put("cv", nextCv()).toString())
    }

    private fun onMessageChannel(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = msg.optString("type")
        log("message <- $type ${msg.optString("target")}")
        when (type) {
            "HandshakeAck" -> if (!handshakeDone) {
                handshakeDone = true
                onHandshakeAck()
            }
            "TransactionStart" -> onTransactionStart(msg)
            "Message" -> {
                // Fire-and-forget: nothing required; acknowledge unknown targets.
                val target = msg.optString("target")
                if (target.startsWith("/streaming/systemUi/messages/")) {
                    listener.onSystemNotification(target.substringAfterLast('/'), msg.optString("content"))
                } else if (!target.startsWith("/streaming/properties") && !target.startsWith("/streaming/touchcontrols")) {
                    sendText("message", JSONObject().put("type", "Unhandled").put("id", msg.optString("id"))
                        .put("target", target).put("cv", incrementCv(msg.optString("cv"))).toString())
                }
            }
        }
    }

    private fun onHandshakeAck() {
        // control channel
        sendText("control", JSONObject().put("message", "authorizationRequest")
            .put("accessKey", "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E").toString())
        sendText("control", JSONObject().put("message", "gamepadChanged").put("gamepadIndex", 0).put("wasAdded", false).toString())
        inputHandler.postDelayed({
            sendText("control", JSONObject().put("message", "gamepadChanged").put("gamepadIndex", 0).put("wasAdded", true).toString())
        }, 500)
        // input channel
        startInputLoop()
        // client characteristics
        sendMessage("/streaming/systemUi/configuration", JSONObject()
            .put("version", JSONArray(listOf(0, 2, 0))).put("systemUis", JSONArray(listOf(10, 19))))
        sendMessage("/streaming/properties/clientappinstallidchanged",
            JSONObject().put("clientAppInstallId", UUID.randomUUID().toString()))
        sendMessage("/streaming/characteristics/orientationchanged", JSONObject().put("orientation", 0))
        sendMessage("/streaming/characteristics/touchinputenabledchanged", JSONObject().put("touchInputEnabled", false))
        sendMessage("/streaming/characteristics/clientdevicecapabilities", JSONObject())
        val (w, h) = if (settings.resolution == AppSettings.Resolution.R720) 1280 to 720 else 1920 to 1080
        sendMessage("/streaming/characteristics/dimensionschanged", JSONObject()
            .put("horizontal", w).put("vertical", h).put("preferredWidth", w).put("preferredHeight", h)
            .put("safeAreaLeft", 0).put("safeAreaTop", 0).put("safeAreaRight", w).put("safeAreaBottom", h)
            .put("supportsCustomResolution", true))
        requestKeyframe()
    }

    fun requestKeyframe() {
        sendText("control", JSONObject().put("message", "videoKeyframeRequested").put("ifrRequested", false).toString())
    }

    private fun onTransactionStart(msg: JSONObject) {
        val id = msg.optString("id")
        val target = msg.optString("target")
        var cv = msg.optString("cv")
        fun complete(content: JSONObject) {
            cv = incrementCv(cv)
            sendText("message", JSONObject().put("type", "TransactionComplete").put("content", content.toString())
                .put("id", id).put("cv", cv).toString())
        }
        fun cancel() {
            cv = incrementCv(cv)
            sendText("message", JSONObject().put("type", "ReceiverCancel").put("id", id).put("cv", cv).toString())
        }
        when (target) {
            "/streaming/systemUi/messages/ShowMessageDialog" -> {
                val p = runCatching { JSONObject(msg.optString("content")) }.getOrDefault(JSONObject())
                val buttons = listOf("CommandLabel1", "CommandLabel2", "CommandLabel3")
                    .mapNotNull { p.optString(it).takeIf { s -> s.isNotBlank() } }
                val cancelIndex = p.optInt("CancelIndex", p.optInt("DefaultIndex", 0))
                listener.onMessageDialog(p.optString("TitleText"), p.optString("ContentText"), buttons, cancelIndex) { idx ->
                    complete(JSONObject().put("Result", idx))
                }
            }
            "/streaming/systemUi/messages/ShowVirtualKeyboard" -> cancel()
            "/streaming/sessionLifetimeManagement/serverInitiatedDisconnect" -> {
                complete(JSONObject())
                listener.onServerDisconnect(msg.optString("content"))
            }
            else -> sendText("message", JSONObject().put("type", "Unhandled").put("id", id)
                .put("target", target).put("cv", incrementCv(cv)).toString())
        }
    }

    // input channel -----------------------------------------------------------------
    fun updateGamepad(frame: GamepadFrame) = latestFrame.set(frame)

    private fun startInputLoop() {
        if (inputRunning) return
        inputRunning = true
        send("input", InputPacket.clientMetadata(inputSeq))
        val period = 16L
        val tick = object : Runnable {
            override fun run() {
                if (!inputRunning || closed) return
                val f = latestFrame.get()
                val now = System.currentTimeMillis()
                // Send on change, plus a periodic refresh so the server never sees a stale pad.
                if (f != lastSentFrame || now - lastSentAt > 100) {
                    inputSeq++
                    if (send("input", InputPacket.gamepad(inputSeq, listOf(f)))) {
                        lastSentFrame = f
                        lastSentAt = now
                    }
                }
                inputHandler.postDelayed(this, period)
            }
        }
        inputHandler.post(tick)
    }

    private fun onInputChannel(bytes: ByteArray) {
        if (bytes.size < 2) return
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val reportType = b.short.toInt() and 0xffff
        if (reportType and 16 != 0) { // ServerMetadata
            if (b.remaining() >= 8) { b.int; b.int } else return
        }
        if (reportType and 128 != 0 && b.remaining() >= 10) { // Vibration
            b.get() // rumble type
            b.get() // gamepad index
            val left = (b.get().toInt() and 0xff) / 100f
            val right = (b.get().toInt() and 0xff) / 100f
            b.get(); b.get() // trigger motors
            val duration = b.short.toInt() and 0xffff
            listener.onRumble(left, right, duration)
        }
    }

    // ------------------------------------------------------------------ stats / teardown

    fun stats(cb: (RTCStatsReport) -> Unit) = pc.getStats(cb)

    fun close() {
        if (closed) return
        closed = true
        inputRunning = false
        sendText("control", JSONObject().put("message", "gamepadChanged").put("gamepadIndex", 0).put("wasAdded", false).toString())
        inputThread.quitSafely()
        channels.values.forEach { runCatching { it.unregisterObserver(); it.close(); it.dispose() } }
        channels.clear()
        runCatching { pc.close(); pc.dispose() }
        runCatching { factory.dispose() }
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {}
        override fun onSetFailure(error: String) {}
    }

    companion object { private const val TAG = "XboxTvPeer" }
}
