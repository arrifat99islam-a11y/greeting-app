package app.jannat.rtc

import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

private const val TAG = "ViewerEngine"

/** Receive-only peer: answers the Host's offer and exposes the incoming tracks. */
class ViewerEngine(
    private val rtc: RtcContext,
    private val listener: Listener,
) {
    interface Listener {
        fun onSignal(kind: String, payload: String)
        fun onIceState(state: PeerConnection.IceConnectionState)
    }

    private val main = Handler(Looper.getMainLooper())

    private var pc: PeerConnection? = null
    private var session = ""
    private var remoteSet = false
    private val pending = mutableListOf<IceCandidate>()
    private var mids: JSONObject = JSONObject()
    private var videoOrder = 0
    private var disconnectedCheck: Runnable? = null

    private val _camera = MutableStateFlow<VideoTrack?>(null)
    val camera: StateFlow<VideoTrack?> = _camera.asStateFlow()

    private val _screen = MutableStateFlow<VideoTrack?>(null)
    val screen: StateFlow<VideoTrack?> = _screen.asStateFlow()

    private val _audio = MutableStateFlow<AudioTrack?>(null)
    val audio: StateFlow<AudioTrack?> = _audio.asStateFlow()

    private val _ice = MutableStateFlow(PeerConnection.IceConnectionState.NEW)
    val iceState: StateFlow<PeerConnection.IceConnectionState> = _ice.asStateFlow()

    @Volatile private var audioEnabled = true

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        _audio.value?.setEnabled(enabled)
    }

    fun onOffer(payload: JSONObject) {
        val newSession = payload.optString("session")
        if (pc == null || newSession != session) {
            closePeer()
            session = newSession
            if (!createPeer()) return
        }
        mids = payload.optJSONObject("mids") ?: JSONObject()
        val p = pc ?: return
        val offer = SessionDescription(SessionDescription.Type.OFFER, payload.optString("sdp"))
        p.setRemoteDescription(
            object : SdpAdapter() {
                override fun onSetSuccess() {
                    main.post {
                        remoteSet = true
                        pending.forEach { p.addIceCandidate(it) }
                        pending.clear()
                    }
                    p.createAnswer(
                        object : SdpAdapter() {
                            override fun onCreateSuccess(sdp: SessionDescription?) {
                                sdp ?: return
                                p.setLocalDescription(
                                    object : SdpAdapter() {
                                        override fun onSetSuccess() {
                                            val body = JSONObject().put("session", session).put("sdp", sdp.description)
                                            listener.onSignal("answer", body.toString())
                                        }

                                        override fun onSetFailure(error: String?) {
                                            Log.w(TAG, "setLocalDescription(answer) failed: $error")
                                        }
                                    },
                                    sdp,
                                )
                            }

                            override fun onCreateFailure(error: String?) {
                                Log.w(TAG, "createAnswer failed: $error")
                            }
                        },
                        MediaConstraints(),
                    )
                }

                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setRemoteDescription(offer) failed: $error")
                }
            },
            offer,
        )
    }

    fun onCandidate(payload: JSONObject) {
        val p = pc ?: return
        if (payload.optString("session") != session) return
        val candidate = IceCandidate(
            payload.optString("sdpMid"),
            payload.optInt("sdpMLineIndex"),
            payload.optString("candidate"),
        )
        if (remoteSet) p.addIceCandidate(candidate) else pending += candidate
    }

    private fun createPeer(): Boolean {
        val observer = object : PcObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val json = JSONObject()
                    .put("session", session)
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    .put("candidate", candidate.sdp)
                listener.onSignal("candidate", json.toString())
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                state ?: return
                main.post { handleIce(state) }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val t = transceiver ?: return
                main.post { handleTrack(t) }
            }
        }
        val p = rtc.factory.createPeerConnection(rtc.newConfig(), observer) ?: return false
        pc = p
        remoteSet = false
        pending.clear()
        videoOrder = 0
        return true
    }

    private fun handleTrack(transceiver: RtpTransceiver) {
        val track = transceiver.receiver.track() ?: return
        when (track) {
            is AudioTrack -> {
                track.setEnabled(audioEnabled)
                _audio.value = track
            }
            is VideoTrack -> {
                val mid = transceiver.mid.orEmpty()
                val screenMid = mids.optString("screen")
                val cameraMid = mids.optString("camera")
                val isScreen = when {
                    mid.isNotEmpty() && mid == screenMid -> true
                    mid.isNotEmpty() && mid == cameraMid -> false
                    else -> videoOrder++ == 1 // fallback: 2nd video m-line is the screen
                }
                if (isScreen) _screen.value = track else _camera.value = track
            }
        }
    }

    private fun handleIce(state: PeerConnection.IceConnectionState) {
        _ice.value = state
        disconnectedCheck?.let { main.removeCallbacks(it) }
        disconnectedCheck = null
        when (state) {
            PeerConnection.IceConnectionState.FAILED -> listener.onIceState(state)
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                val check = Runnable {
                    if (_ice.value == PeerConnection.IceConnectionState.DISCONNECTED) listener.onIceState(state)
                }
                disconnectedCheck = check
                main.postDelayed(check, 5_000)
            }
            else -> listener.onIceState(state)
        }
    }

    private fun closePeer() {
        disconnectedCheck?.let { main.removeCallbacks(it) }
        disconnectedCheck = null
        _camera.value = null
        _screen.value = null
        _audio.value = null
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        pc = null
        remoteSet = false
        pending.clear()
        _ice.value = PeerConnection.IceConnectionState.NEW
    }

    fun close() = closePeer()
}
