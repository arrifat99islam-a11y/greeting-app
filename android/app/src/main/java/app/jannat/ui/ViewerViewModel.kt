package app.jannat.ui

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.jannat.JannatApp
import app.jannat.core.Codes
import app.jannat.net.LinkState
import app.jannat.net.Presence
import app.jannat.net.SignalEvent
import app.jannat.net.SignalingClient
import app.jannat.rtc.ViewerEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.PeerConnection

enum class ViewerPhase { Idle, Connecting, WaitingHost, Paired, Reconnecting, Failed }

data class Feed(val granted: Boolean = false, val live: Boolean = false, val front: Boolean = true)

data class ViewerUiState(
    val phase: ViewerPhase = ViewerPhase.Idle,
    val code: String = "",
    val message: String = "",
    val retryAttempt: Int = 0,
    val camera: Feed = Feed(),
    val screen: Feed = Feed(),
    val mic: Feed = Feed(),
    val statusKnown: Boolean = false,
    val muted: Boolean = false,
    val ice: PeerConnection.IceConnectionState = PeerConnection.IceConnectionState.NEW,
)

class ViewerViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JannatApp
    private val prefs get() = app.prefs

    val rtc get() = app.rtc

    private val outbox = Channel<Pair<String, String>>(Channel.UNLIMITED)

    private val engine = ViewerEngine(
        app.rtc,
        object : ViewerEngine.Listener {
            override fun onSignal(kind: String, payload: String) {
                outbox.trySend(kind to payload)
            }

            override fun onIceState(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED ||
                    state == PeerConnection.IceConnectionState.DISCONNECTED
                ) {
                    outbox.trySend("request-offer" to "")
                }
            }
        },
    )

    val cameraTrack = engine.camera
    val screenTrack = engine.screen

    private val _state = MutableStateFlow(ViewerUiState(code = prefs.lastViewerCode))
    val state: StateFlow<ViewerUiState> = _state.asStateFlow()

    private var client: SignalingClient? = null
    private var senderJob: Job? = null
    private val sessionJobs = mutableListOf<Job>()
    private var link: LinkState = LinkState.Idle
    private var presence = Presence()
    private var helloCount = 0
    private var wasHostOnline = false
    private var audioRouted = false

    init {
        viewModelScope.launch {
            engine.iceState.collect { ice -> _state.update { it.copy(ice = ice) } }
        }
        // Reopening the app after Android reclaimed the process: re-pair automatically.
        if (prefs.viewerActive && Codes.isValid(prefs.lastViewerCode)) connect(prefs.lastViewerCode)
    }

    fun connect(raw: String) {
        val code = Codes.normalize(raw)
        if (code.length != Codes.LENGTH) {
            _state.update { it.copy(code = code, message = "Enter the full ${Codes.LENGTH}-character code.") }
            return
        }
        teardown(sendBye = false)
        prefs.lastViewerCode = code
        prefs.viewerActive = true
        helloCount = 0
        wasHostOnline = false
        link = LinkState.Idle
        presence = Presence()
        _state.value = ViewerUiState(code = code, phase = ViewerPhase.Connecting)

        val c = SignalingClient(viewModelScope, "viewer", code, prefs.viewerPeerId)
        client = c
        while (outbox.tryReceive().isSuccess) { /* drop leftovers of a previous session */ }
        sessionJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            c.events.collect { onEvent(it) }
        }
        sessionJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            c.link.collect {
                link = it
                recompute()
            }
        }
        sessionJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            c.presence.collect {
                presence = it
                recompute()
            }
        }
        senderJob = viewModelScope.launch {
            for ((kind, payload) in outbox) c.send(kind, payload)
        }
        c.start(fresh = true)
    }

    /** Hard reconnect with the same code (new pairing handshake + new WebRTC session). */
    fun reconnect() {
        val code = _state.value.code.ifBlank { prefs.lastViewerCode }
        if (link is LinkState.Retrying) client?.retryNow()
        connect(code)
    }

    fun disconnect() {
        prefs.viewerActive = false
        teardown(sendBye = true)
        _state.update { ViewerUiState(code = it.code) }
    }

    private fun teardown(sendBye: Boolean) {
        val c = client
        client = null
        senderJob?.cancel()
        senderJob = null
        sessionJobs.forEach { it.cancel() }
        sessionJobs.clear()
        engine.close()
        routeAudio(false)
        if (c != null) app.appScope.launch { c.close(sendBye) }
    }

    // ------------------------------------------------------------------ remote controls

    fun toggleCamera() {
        val on = !_state.value.camera.live
        sendCommand(JSONObject().put("cmd", "camera").put("on", on).put("facing", "front"))
    }

    fun switchCamera() = sendCommand(JSONObject().put("cmd", "switch-camera"))

    fun toggleScreen() {
        val on = !_state.value.screen.live
        sendCommand(JSONObject().put("cmd", "screen").put("on", on))
    }

    fun toggleMute() {
        val muted = !_state.value.muted
        engine.setAudioEnabled(!muted)
        _state.update { it.copy(muted = muted) }
    }

    private fun sendCommand(cmd: JSONObject) {
        outbox.trySend("command" to cmd.toString())
    }

    // ------------------------------------------------------------------ events

    private fun onEvent(event: SignalEvent) {
        when (event) {
            is SignalEvent.Welcome -> {
                helloCount++
                // Re-joined with the same WebRTC session: ask the Host to confirm / ICE-restart it.
                if (helloCount > 1 && _state.value.ice != PeerConnection.IceConnectionState.CONNECTED) {
                    outbox.trySend("request-offer" to "")
                }
            }
            is SignalEvent.Message -> onMessage(event)
        }
    }

    private fun onMessage(m: SignalEvent.Message) {
        val body = runCatching { JSONObject(m.payload.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        when (m.kind) {
            "offer" -> engine.onOffer(body)
            "candidate" -> engine.onCandidate(body)
            "status" -> applyStatus(body)
            "bye" -> _state.update { it.copy(message = "The host ended the session.") }
        }
    }

    private fun applyStatus(s: JSONObject) {
        fun feed(name: String, previous: Feed): Feed {
            val o = s.optJSONObject(name) ?: return previous
            return Feed(o.optBoolean("granted"), o.optBoolean("live"), o.optBoolean("front", true))
        }
        _state.update {
            it.copy(
                camera = feed("camera", it.camera),
                screen = feed("screen", it.screen),
                mic = feed("mic", it.mic),
                statusKnown = true,
            )
        }
    }

    private fun recompute() {
        val phase = when (val l = link) {
            LinkState.Idle -> return
            LinkState.Connecting -> ViewerPhase.Connecting
            LinkState.Online -> if (presence.hostOnline) ViewerPhase.Paired else ViewerPhase.WaitingHost
            is LinkState.Retrying -> ViewerPhase.Reconnecting
            is LinkState.Fatal -> ViewerPhase.Failed
        }
        val hostOnline = presence.hostOnline && link == LinkState.Online
        if (hostOnline && !wasHostOnline && helloCount > 0 && _state.value.ice != PeerConnection.IceConnectionState.CONNECTED) {
            // Host came (back) online after we joined: make sure it offers to us.
            outbox.trySend("request-offer" to "")
        }
        wasHostOnline = hostOnline

        when (val l = link) {
            is LinkState.Fatal -> {
                engine.close()
                routeAudio(false)
                _state.update {
                    it.copy(phase = phase, message = l.message, camera = Feed(), screen = Feed(), mic = Feed(), statusKnown = false)
                }
            }
            is LinkState.Retrying -> _state.update { it.copy(phase = phase, message = l.reason, retryAttempt = l.attempt) }
            else -> _state.update { it.copy(phase = phase, message = if (phase == ViewerPhase.Paired) "" else it.message) }
        }
        routeAudio(phase == ViewerPhase.Paired)
        if (phase == ViewerPhase.WaitingHost) {
            _state.update { it.copy(camera = Feed(), screen = Feed(), mic = Feed(), statusKnown = false) }
        }
    }

    // ------------------------------------------------------------------ audio

    /** Host audio should come out of the loudspeaker, not the earpiece. */
    private fun routeAudio(on: Boolean) {
        if (on == audioRouted) return
        audioRouted = on
        val am = app.getSystemService(AudioManager::class.java)
        if (on) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { am.setCommunicationDevice(it) }
        } else {
            am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    override fun onCleared() {
        teardown(sendBye = false)
        super.onCleared()
    }
}
