package com.example.xboxtv.stream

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
import android.view.View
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
import com.example.xboxtv.api.Http
import com.example.xboxtv.api.QueueInfo
import com.example.xboxtv.settings.AppSettings
import com.example.xboxtv.settings.SettingsCatalog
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
import org.webrtc.SharpenDrawer
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.util.Locale
import kotlin.math.roundToInt

class StreamActivity : AppCompatActivity(), XcloudPeer.Listener {

    private val app get() = XboxTvApp.instance
    private val settings: AppSettings get() = app.settings
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var status: TextView
    private lateinit var statsView: TextView
    private lateinit var hintView: TextView
    private lateinit var menu: OverlayMenu
    private val eglBase: EglBase = EglBase.create()
    private val sharpen = SharpenDrawer()
    @Volatile private var peer: XcloudPeer? = null
    private lateinit var gssv: GssvApi
    private var keepAliveJob: Job? = null
    private var statsJob: Job? = null
    private var firstFrame = false
    private var lastPadDeviceId = -1
    private var statsLogCount = 0
    /** Settings that only apply after reconnecting the WebRTC peer. */
    private var pendingReconnect = false

    private val gamepad = GamepadInput(
        onGuideButton = { runOnUiThread { onStadiaButton() } },
        onSettingsButton = {
            runOnUiThread { if (menu.isShowing) menu.cancel() else showPauseMenu() }
        },
        onChange = { frame ->
            runOnUiThread {
                if (menu.isShowing) menu.onGamepad(frame) else peer?.updateGamepad(frame)
            }
        },
    )

    private var pendingGuide: Runnable? = null
    private var guideHintShown = 0

    /**
     * Stadia/Xbox button: single press = Xbox guide (sent after a short delay), double press =
     * streaming settings. The Xbox guide is rendered by the console, so the app cannot add an
     * entry to it; this is the closest equivalent.
     */
    private fun onStadiaButton() {
        if (menu.isShowing) { menu.cancel(); return }
        val pending = pendingGuide
        if (pending != null) {
            renderer.removeCallbacks(pending)
            pendingGuide = null
            showPauseMenu()
            return
        }
        val r = Runnable {
            pendingGuide = null
            pressXboxGuide()
            if (guideHintShown < 3) {
                guideHintShown++
                showHint("Doppio tocco sul tasto Stadia = impostazioni streaming")
            }
        }
        pendingGuide = r
        renderer.postDelayed(r, DOUBLE_TAP_MS)
    }

    private fun showHint(text: String) {
        hintView.text = text
        hintView.visibility = View.VISIBLE
        hintView.removeCallbacks(hideHint)
        hintView.postDelayed(hideHint, 3500)
    }

    private val hideHint = Runnable { hintView.visibility = View.GONE }

    /** Sends a short Xbox (Nexus) button press to the cloud console. */
    private fun pressXboxGuide() {
        val p = peer ?: return
        p.updateGamepad(GamepadFrame(nexus = true))
        renderer.postDelayed({ p.updateGamepad(GamepadFrame()) }, 150)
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
            visibility = View.GONE
        }
        root.addView(renderer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(statsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 8 })
        hintView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(24, 12, 24, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 20f
                setColor(Color.parseColor("#E6107C10"))
            }
            visibility = View.GONE
        }
        root.addView(hintView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 40 })
        setContentView(root)
        menu = OverlayMenu(this, root)

        applyPicture()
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
        }, EglBase.CONFIG_PLAIN, sharpen)
        applyScaling()
        applyScalerMode()

        val titleId = intent.getStringExtra(EXTRA_TITLE_ID) ?: return finish()
        val name = intent.getStringExtra(EXTRA_TITLE_NAME) ?: titleId
        status.text = "Avvio di $name…"
        gssv = GssvApi(Http.client, app.auth, settings)
        lifecycleScope.launch { start(titleId) }
    }

    /**
     * The surface always takes the stream size and the display hardware scales it to the screen
     * (free). RCAS therefore runs at the stream resolution: an edge-directed upscale to 1080p in
     * the shader cost ~28 ms/frame on the Mali-G52 (30 fps), sharpening at 720p is cheap.
     */
    private fun applyScalerMode() {
        renderer.setEnableHardwareScaler(true)
    }

    private fun applyScaling() {
        renderer.setScalingType(
            if (settings.fillScreen) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT
        )
    }

    private suspend fun start(titleId: String) {
        try {
            var attempt = 0
            while (true) {
                try {
                    gssv.startSession(titleId) { q -> runOnUiThread { status.text = queueText(q) } }
                    break
                } catch (e: IllegalStateException) {
                    // Right after quitting, the server may still be tearing the previous console
                    // down and briefly refuses new sessions: wait and retry automatically.
                    val busy = e.message?.contains("would be denied", ignoreCase = true) == true
                    if (!busy || ++attempt > 4) throw e
                    gssv.forgetSession()
                    status.text = "Il server sta chiudendo la partita precedente.\nNuovo tentativo tra 10 secondi… ($attempt/4)"
                    delay(10_000)
                }
            }
            connectPeer()
            keepAliveJob = lifecycleScope.launch {
                while (isActive) {
                    delay(gssv.keepAliveSeconds * 1000L)
                    gssv.keepAlive()
                }
            }
            startStats()
        } catch (e: com.example.xboxtv.auth.LoginExpiredException) {
            Log.w(TAG, "login expired, renewing")
            status.text = "Accesso a Xbox scaduto, lo rinnovo…\nPoi riavvia il gioco."
            delay(1500)
            startActivity(com.example.xboxtv.auth.LoginActivity.renewIntent(this))
            finish()
        } catch (e: Exception) {
            Log.e(TAG, "stream start failed", e)
            status.text = "Impossibile avviare lo stream:\n${e.message}\n\nPremi Indietro per tornare."
        }
    }

    /** (Re)creates the WebRTC peer on the current cloud session. */
    private suspend fun connectPeer() {
        status.text = "Connessione allo stream…"
        firstFrame = false
        val p = XcloudPeer(this, eglBase, settings, this)
        peer = p
        val offer = p.createOffer()
        val answer = gssv.exchangeSdp(offer)
        p.setRemoteAnswer(answer)
        val remote = gssv.exchangeIce(p.localCandidatesJson())
        p.addRemoteCandidates(remote)
    }

    private fun reconnect() {
        pendingReconnect = false
        val old = peer
        peer = null
        old?.close()
        lifecycleScope.launch {
            try {
                status.text = "Riconnessione con le nuove impostazioni…"
                connectPeer()
            } catch (e: Exception) {
                Log.e(TAG, "reconnect failed", e)
                status.text = "Riconnessione fallita:\n${e.message}\n\nPremi Indietro per tornare."
            }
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
        "Resuming" -> "Ripresa della partita in corso…"
        else -> q.state
    }

    private fun startStats() {
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            var prevBytes = 0L
            var prevTs = 0.0
            var prevDecode = 0.0
            var prevFrames = 0L
            var prevDropped = 0L
            while (isActive) {
                delay(1000)
                val p = peer
                if (p == null) { prevTs = 0.0; continue }
                p.stats { report ->
                    var res = "--"; var fps = "--"; var mbps = "--"; var dec = "--"; var rtt = "--"; var lost = "--"; var dropped = "--"
                    report.statsMap.values.forEach { s ->
                        val m = s.members
                        if (s.type == "inbound-rtp" && m["kind"] == "video") {
                            val w = m["frameWidth"]; val h = m["frameHeight"]
                            if (w != null && h != null) res = "${w}x$h"
                            (m["framesPerSecond"] as? Number)?.let { fps = it.toDouble().roundToInt().toString() }
                            val bytes = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                            val ts = s.timestampUs / 1000.0
                            if (prevTs > 0 && ts > prevTs && bytes >= prevBytes) {
                                mbps = String.format(Locale.US, "%.1f", (bytes - prevBytes) * 8 / ((ts - prevTs) * 1000))
                            }
                            val decodeTotal = (m["totalDecodeTime"] as? Number)?.toDouble() ?: 0.0
                            val frames = (m["framesDecoded"] as? Number)?.toLong() ?: 0L
                            if (frames > prevFrames && prevFrames > 0) {
                                dec = String.format(Locale.US, "%.1f", (decodeTotal - prevDecode) * 1000 / (frames - prevFrames))
                            }
                            lost = ((m["packetsLost"] as? Number)?.toLong() ?: 0L).toString()
                            val dr = (m["framesDropped"] as? Number)?.toLong() ?: 0L
                            dropped = (dr - prevDropped).coerceAtLeast(0).toString()
                            prevBytes = bytes; prevTs = ts; prevDecode = decodeTotal; prevFrames = frames; prevDropped = dr
                        } else if (s.type == "candidate-pair" && m["state"] == "succeeded") {
                            (m["currentRoundTripTime"] as? Number)?.let { rtt = (it.toDouble() * 1000).roundToInt().toString() }
                        }
                    }
                    val line = "RIS $res · FPS $fps · $mbps Mbps · DECODE $dec ms · PING $rtt ms · PERSI $lost · SCARTATI $dropped"
                    if (++statsLogCount % 10 == 0) Log.i(STATS_TAG, line)
                    val receiving = fps != "--" && fps != "0"
                    runOnUiThread {
                        // The renderer reports its first frame only once: after a reconnect clear the
                        // status overlay as soon as video frames are flowing again.
                        if (receiving && status.text.isNotEmpty() &&
                            (status.text.startsWith("Connesso") || status.text.startsWith("Riconnessione") ||
                                status.text.startsWith("Connessione"))
                        ) status.text = ""
                        statsView.visibility = if (settings.showStats) View.VISIBLE else View.GONE
                        statsView.text = line
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ pause / settings menu

    private fun settingLabel(st: SettingsCatalog.Setting) =
        "${st.title}:  ‹ ${st.valueLabel(settings)} ›" + if (st.applies == SettingsCatalog.Applies.NEXT_STREAM) "  *" else ""

    private fun settingDetail(st: SettingsCatalog.Setting) =
        "${st.summary}\n→ ${st.current(settings).note}" +
            if (st.applies == SettingsCatalog.Applies.NEXT_STREAM) "\n* Si applica con \"Riconnetti stream\"." else ""

    private fun reconnectLabel() = if (pendingReconnect) "⟳  Applica le modifiche * (riconnetti)" else "⟳  Riconnetti stream"

    /** Settings that take effect immediately while streaming. */
    private fun applyPicture() {
        sharpen.strength = settings.sharpness / 10f
        sharpen.setDeband(settings.deband)
        sharpen.setAdjustments(settings.brightness / 100f, settings.contrast / 100f, settings.saturation / 100f)
    }

    private fun applyLiveSettings() {
        applyPicture()
        applyScalerMode()
        applyScaling()
    }

    private class MenuRow(val label: String, val detail: String?, val setting: SettingsCatalog.Setting? = null, val action: (Int) -> Unit = {})

    private fun showPauseMenu(index: Int = 0) {
        if (isFinishing) return
        gamepad.reset()
        peer?.updateGamepad(GamepadFrame())
        val rows = ArrayList<MenuRow>()
        rows += MenuRow("▶  Continua a giocare", "Chiude il menu e torna al gioco.")
        rows += MenuRow("Ⓧ  Guida Xbox (menu di sistema)", "Apre il menu Xbox del gioco: profilo, obiettivi, esci dal gioco salvando.") { pressXboxGuide() }
        SettingsCatalog.all.forEach { st -> rows += MenuRow(settingLabel(st), settingDetail(st), st) }
        val reconnectIndex = rows.size
        rows += MenuRow(reconnectLabel(), "Riavvia la connessione video senza chiudere il gioco: applica risoluzione, codec e bitrate (*).") { reconnect() }
        rows += MenuRow("✕  Esci dallo stream", "Torna alla home. Il gioco resta attivo qualche minuto sul server.") { i -> confirmExit(i) }

        val message = "Doppio tocco Stadia, tasto Cattura/Assistente o Indietro: apri/chiudi"
        menu.show(
            "Menu", message, rows.map { it.label }, cancelIndex = 0, initialIndex = index,
            details = rows.map { it.detail },
            onAdjust = adjust@{ i, delta, wrap ->
                val st = rows.getOrNull(i)?.setting ?: return@adjust false
                if (st.step(settings, delta, wrap)) {
                    if (st.applies == SettingsCatalog.Applies.LIVE) applyLiveSettings() else pendingReconnect = true
                    menu.update(i, settingLabel(st), settingDetail(st))
                    menu.update(reconnectIndex, reconnectLabel(), rows[reconnectIndex].detail)
                }
                true
            },
        ) { which ->
            rows.getOrNull(which)?.action?.invoke(which)
        }
    }

    private fun confirmExit(returnIndex: Int) {
        menu.show(
            "Uscire dallo stream?",
            "La partita resta attiva qualche minuto sul server: rilanciando lo stesso gioco riprendi da dove eri. " +
                "Per chiudere il gioco salvando, usa Guida Xbox → Esci.",
            listOf("Esci", "Annulla"), cancelIndex = 1,
        ) { which ->
            if (which == 0) finish() else showPauseMenu(returnIndex)
        }
    }

    // ------------------------------------------------------------------ input

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gamepad.isGamepad(event.device)) {
            lastPadDeviceId = event.deviceId
            return gamepad.onKey(event)
        }
        // TV remote
        if (menu.isShowing) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> menu.move(-1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> menu.move(1)
                    KeyEvent.KEYCODE_DPAD_LEFT -> menu.adjust(-1)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> menu.adjust(1)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> menu.confirm()
                    KeyEvent.KEYCODE_BACK -> menu.cancel()
                }
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) showPauseMenu()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (gamepad.isGamepad(ev.device)) {
            lastPadDeviceId = ev.deviceId
            return gamepad.onMotion(ev)
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    // ------------------------------------------------------------------ XcloudPeer.Listener

    override fun onVideoTrack(track: VideoTrack) {
        runOnUiThread { track.addSink(renderer) }
    }

    override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
        runOnUiThread {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> if (!firstFrame) status.text = "Connesso, attendo il video…"
                PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> checkSessionEnded()
                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    status.text = "Connessione instabile…"
                    checkSessionEnded()
                }
                else -> {}
            }
        }
    }

    private var sessionCheckJob: Job? = null
    /** True once the server reports the session gone (quit from the Xbox guide / expired). */
    private var sessionEnded = false

    /**
     * The server closes the peer when the game is quit from the Xbox dialog or the session
     * expires: in that case go back home instead of reporting a network error.
     */
    private fun checkSessionEnded() {
        if (sessionCheckJob?.isActive == true || !::gssv.isInitialized || isFinishing) return
        sessionCheckJob = lifecycleScope.launch {
            delay(1500)
            val state = gssv.sessionState()
            Log.i(TAG, "session state after disconnect: $state")
            val alive = state in setOf("Provisioned", "Provisioning", "ReadyToConnect", "WaitingForResources", "Unknown")
            if (!alive) {
                sessionEnded = true
                android.widget.Toast.makeText(this@StreamActivity, "Sessione di gioco terminata", android.widget.Toast.LENGTH_SHORT).show()
                finish()
            } else if (peer != null) {
                status.text = "Connessione persa.\nPremi Indietro (o Cattura sullo Stadia) → Riconnetti stream."
            }
        }
    }

    override fun onRumble(left: Float, right: Float, durationMs: Int) {
        if (!settings.vibration || durationMs <= 0) return
        val dev = InputDevice.getDevice(lastPadDeviceId) ?: return
        val amp = (maxOf(left, right) * 255).roundToInt().coerceIn(0, 255)
        if (amp == 0) return
        runCatching {
            dev.vibratorManager.defaultVibrator.vibrate(VibrationEffect.createOneShot(durationMs.toLong().coerceAtMost(2000), amp))
        }
    }

    /** Xbox system dialogs (e.g. "quit game?") rendered in our overlay menu. */
    override fun onMessageDialog(title: String, text: String, buttons: List<String>, cancelIndex: Int, complete: (Int) -> Unit) {
        runOnUiThread {
            gamepad.reset()
            val labels = buttons.ifEmpty { listOf("OK") }
            Log.i(TAG, "Xbox dialog: \"$title\" — \"$text\" buttons=$labels cancel=$cancelIndex")
            menu.show(title.ifBlank { "Xbox" }, text, labels, cancelIndex.coerceIn(0, labels.size - 1)) { which ->
                Log.i(TAG, "Xbox dialog answer: $which (${labels.getOrNull(which)})")
                complete(which)
            }
        }
    }

    override fun onLog(line: String) {}

    override fun onSystemNotification(target: String, content: String) {
        Log.i(TAG, "system notification $target: ${content.take(300)}")
        if (target != "ShowGameTimeNotification") return
        val o = runCatching { org.json.JSONObject(content) }.getOrNull() ?: return
        val left = sequenceOf("SecondsLeft", "secondsLeft", "RemainingTimeInSeconds", "remainingTimeInSeconds")
            .firstOrNull { o.has(it) }?.let { o.optInt(it, -1) } ?: -1
        if (left < 0) return
        val text = when {
            left >= 3600 -> "Tempo di gioco rimasto: ${left / 3600} h ${(left % 3600) / 60} min"
            left >= 60 -> "Tempo di gioco rimasto: ${(left + 59) / 60} min"
            else -> "Tempo di gioco quasi esaurito: $left s"
        }
        runOnUiThread { showHint(text) }
    }

    override fun onServerDisconnect(reason: String) {
        Log.i(TAG, "server initiated disconnect: $reason")
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            sessionEnded = true
            android.widget.Toast.makeText(this, "Partita chiusa", android.widget.Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onDestroy() {
        keepAliveJob?.cancel()
        statsJob?.cancel()
        peer?.close()
        peer = null
        // Never DELETE the session here: tearing the console down right after a quit can cut the
        // cloud-save sync. Leave it to expire on the server (or be resumed on next launch).
        if (::gssv.isInitialized) {
            gssv.detach()
            if (sessionEnded) gssv.forgetSession()
        }
        renderer.release()
        eglBase.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "XboxTvStream"
        private const val STATS_TAG = "XboxTvStats"
        private const val DOUBLE_TAP_MS = 320L
        const val EXTRA_TITLE_ID = "titleId"
        const val EXTRA_TITLE_NAME = "titleName"

        fun intent(context: Context, titleId: String, name: String) =
            Intent(context, StreamActivity::class.java)
                .putExtra(EXTRA_TITLE_ID, titleId)
                .putExtra(EXTRA_TITLE_NAME, name)
    }
}
