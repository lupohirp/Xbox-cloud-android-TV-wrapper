package com.example.xboxtv.stream

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.VibrationEffect
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.example.xboxtv.XboxTvApp
import com.example.xboxtv.api.GssvApi
import com.example.xboxtv.api.QueueInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.util.Locale
import kotlin.math.roundToInt

class StreamActivity : AppCompatActivity(), XcloudPeer.Listener {

    private val app get() = XboxTvApp.instance
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var status: TextView
    private lateinit var statsView: TextView
    private val eglBase: EglBase = EglBase.create()
    private var peer: XcloudPeer? = null
    private lateinit var gssv: GssvApi
    private var keepAliveJob: Job? = null
    private var statsJob: Job? = null
    private var firstFrame = false
    private var lastPadDeviceId = -1
    private var exitDialog: AlertDialog? = null
    private val gamepad = GamepadInput { frame ->
        peer?.updateGamepad(frame)
        if (frame.view && frame.menu) runOnUiThread { showExitDialog() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        renderer = SurfaceViewRenderer(this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        statsView = TextView(this).apply {
            setTextColor(Color.parseColor("#E6EDF3"))
            setBackgroundColor(Color.parseColor("#B30A0C0E"))
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(16, 6, 16, 6)
            visibility = android.view.View.GONE
        }
        root.addView(renderer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(statsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 8 })
        setContentView(root)

        renderer.init(eglBase.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    firstFrame = true
                    status.text = ""
                }
            }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                Log.i(TAG, "video ${w}x$h")
            }
        })
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)

        val titleId = intent.getStringExtra(EXTRA_TITLE_ID) ?: return finish()
        val name = intent.getStringExtra(EXTRA_TITLE_NAME) ?: titleId
        status.text = "Avvio di $name…"
        gssv = GssvApi(com.example.xboxtv.api.Http.client, app.auth, app.settings)
        lifecycleScope.launch { start(titleId) }
    }

    private suspend fun start(titleId: String) {
        try {
            gssv.startSession(titleId) { q -> runOnUiThread { status.text = queueText(q) } }
            status.text = "Connessione allo stream…"
            val p = XcloudPeer(this, eglBase, app.settings, this)
            peer = p
            val offer = p.createOffer()
            val answer = gssv.exchangeSdp(offer)
            p.setRemoteAnswer(answer)
            val remote = gssv.exchangeIce(p.localCandidatesJson())
            p.addRemoteCandidates(remote)
            keepAliveJob = lifecycleScope.launch {
                while (isActive) {
                    delay(gssv.keepAliveSeconds * 1000L)
                    gssv.keepAlive()
                }
            }
            startStats()
        } catch (e: Exception) {
            Log.e(TAG, "stream start failed", e)
            status.text = "Impossibile avviare lo stream:\n${e.message}\n\nPremi Indietro per tornare."
        }
    }

    private fun queueText(q: QueueInfo): String = when (q.state) {
        "WaitingForResources" -> buildString {
            append("In coda")
            q.waitSeconds?.takeIf { it > 0 }?.let { append(if (it > 60) " · circa ${(it + 59) / 60} min" else " · meno di un minuto") }
            q.position?.let { append("\nPosizione: $it") }
        }
        "Provisioning" -> "Preparazione del server…"
        "ReadyToConnect" -> "Autenticazione…"
        "Provisioned" -> "Server pronto"
        else -> q.state
    }

    private fun startStats() {
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            var prevBytes = 0L
            var prevTs = 0.0
            var prevDecode = 0.0
            var prevFrames = 0L
            while (isActive) {
                delay(1000)
                if (!app.settings.showStats) {
                    statsView.visibility = android.view.View.GONE
                    continue
                }
                peer?.stats { report ->
                    var res = "--"; var fps = "--"; var mbps = "--"; var dec = "--"; var rtt = "--"; var lost = "--"
                    report.statsMap.values.forEach { s ->
                        val m = s.members
                        if (s.type == "inbound-rtp" && m["kind"] == "video") {
                            val w = m["frameWidth"]; val h = m["frameHeight"]
                            if (w != null && h != null) res = "${w}x$h"
                            (m["framesPerSecond"] as? Number)?.let { fps = it.toDouble().roundToInt().toString() }
                            val bytes = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                            val ts = s.timestampUs / 1000.0
                            if (prevTs > 0 && ts > prevTs) mbps = String.format(Locale.US, "%.1f", (bytes - prevBytes) * 8 / ((ts - prevTs) * 1000))
                            val decodeTotal = (m["totalDecodeTime"] as? Number)?.toDouble() ?: 0.0
                            val frames = (m["framesDecoded"] as? Number)?.toLong() ?: 0L
                            if (frames > prevFrames && prevFrames > 0) dec = String.format(Locale.US, "%.1f", (decodeTotal - prevDecode) * 1000 / (frames - prevFrames))
                            lost = ((m["packetsLost"] as? Number)?.toLong() ?: 0L).toString()
                            prevBytes = bytes; prevTs = ts; prevDecode = decodeTotal; prevFrames = frames
                        } else if (s.type == "candidate-pair" && m["state"] == "succeeded") {
                            (m["currentRoundTripTime"] as? Number)?.let { rtt = (it.toDouble() * 1000).roundToInt().toString() }
                        }
                    }
                    val line = "RIS $res · FPS $fps · $mbps Mbps · DECODE $dec ms · PING $rtt ms · PERSI $lost"
                    runOnUiThread {
                        statsView.visibility = android.view.View.VISIBLE
                        statsView.text = line
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ input

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gamepad.isGamepad(event.device)) {
            lastPadDeviceId = event.deviceId
            if (exitDialog?.isShowing == true) return super.dispatchKeyEvent(event)
            return gamepad.onKey(event)
        }
        // TV remote
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) showExitDialog()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (gamepad.isGamepad(ev.device)) {
            lastPadDeviceId = ev.deviceId
            if (exitDialog?.isShowing == true) return super.dispatchGenericMotionEvent(ev)
            return gamepad.onMotion(ev)
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun showExitDialog() {
        if (exitDialog?.isShowing == true || isFinishing) return
        gamepad.reset()
        val stats = if (app.settings.showStats) "Nascondi statistiche" else "Mostra statistiche"
        exitDialog = AlertDialog.Builder(this)
            .setTitle("Stream in pausa")
            .setItems(arrayOf("Continua a giocare", stats, "Esci dal gioco")) { _, which ->
                when (which) {
                    1 -> app.settings.showStats = !app.settings.showStats
                    2 -> finish()
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ XcloudPeer.Listener

    override fun onVideoTrack(track: VideoTrack) {
        runOnUiThread { track.addSink(renderer) }
    }

    override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
        runOnUiThread {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> if (!firstFrame) status.text = "Connesso, attendo il video…"
                PeerConnection.PeerConnectionState.FAILED -> status.text = "Connessione persa.\nPremi Indietro per tornare."
                PeerConnection.PeerConnectionState.DISCONNECTED -> status.text = "Connessione instabile…"
                else -> {}
            }
        }
    }

    override fun onRumble(left: Float, right: Float, durationMs: Int) {
        if (!app.settings.vibration || durationMs <= 0) return
        val dev = InputDevice.getDevice(lastPadDeviceId) ?: return
        val amp = (maxOf(left, right) * 255).roundToInt().coerceIn(0, 255)
        if (amp == 0) return
        runCatching {
            dev.vibratorManager.defaultVibrator.vibrate(VibrationEffect.createOneShot(durationMs.toLong().coerceAtMost(2000), amp))
        }
    }

    override fun onMessageDialog(title: String, text: String, buttons: List<String>, cancelIndex: Int, complete: (Int) -> Unit) {
        runOnUiThread {
            var done = false
            val labels = buttons.ifEmpty { listOf("OK") }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(text)
                .setItems(labels.toTypedArray()) { _, which -> if (!done) { done = true; complete(which) } }
                .setOnDismissListener { if (!done) { done = true; complete(cancelIndex) } }
                .show()
        }
    }

    override fun onLog(line: String) {}

    override fun onDestroy() {
        keepAliveJob?.cancel()
        statsJob?.cancel()
        peer?.close()
        peer = null
        // Release the cloud console even though the activity scope is gone.
        if (::gssv.isInitialized) {
            val api = gssv
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { api.stopSession() }
        }
        renderer.release()
        eglBase.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "XboxTvStream"
        const val EXTRA_TITLE_ID = "titleId"
        const val EXTRA_TITLE_NAME = "titleName"

        fun intent(context: Context, titleId: String, name: String) =
            Intent(context, StreamActivity::class.java)
                .putExtra(EXTRA_TITLE_ID, titleId)
                .putExtra(EXTRA_TITLE_NAME, name)
    }
}
