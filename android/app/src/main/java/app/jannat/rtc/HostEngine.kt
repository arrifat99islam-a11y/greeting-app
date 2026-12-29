package app.jannat.rtc

import app.jannat.service.HostHub

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import java.util.UUID
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.AudioSource
import org.webrtc.AudioTrack

private const val TAG = "HostEngine"

/**
 * Strictly one-way publisher. The Host peer connection only owns SEND_ONLY transceivers
 * (microphone, camera, screen); there is no renderer, no sink and no onTrack handler, so
 * nothing the Viewer sends can ever be decoded or displayed on the Host.
 */
class HostEngine(
    private val context: Context,
    private val rtc: RtcContext,
    private val listener: Listener,
) {
    interface Listener {
        /** kind = offer | candidate. Delivered in order. */
        fun onSignal(kind: String, payload: String)

        /** Media state changed (feed started/stopped, camera switched, screen stopped by the OS). */
        fun onMediaChanged()
    }

    private val main = Handler(Looper.getMainLooper())

    private var pc: PeerConnection? = null
    private var session = ""
    private var remoteSet = false
    private val pendingCandidates = mutableListOf<IceCandidate>()
    private var audioTx: RtpTransceiver? = null
    private var cameraTx: RtpTransceiver? = null
    private var screenTx: RtpTransceiver? = null
    private var disconnectedCheck: Runnable? = null

    // ---- sources / tracks (survive peer connection rebuilds) ----
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var micProcessed = true
    var micLive = false
        private set

    private var cameraCapturer: CameraVideoCapturer? = null
    private var cameraHelper: SurfaceTextureHelper? = null
    private var cameraSource: VideoSource? = null
    private var cameraTrack: VideoTrack? = null
    var cameraLive = false
        private set
    var cameraFront = true
        private set

    private var screenCapturer: ScreenCapturerAndroid? = null
    private var screenHelper: SurfaceTextureHelper? = null
    private var screenSource: VideoSource? = null
    private var screenTrack: VideoTrack? = null
    private var screenGeneration = 0
    private var contentSize: Pair<Int, Int>? = null
    var screenCapturing = false
        private set
    var screenSending = false
        private set

    // ------------------------------------------------------------------ peer connection

    /** Tears down any previous peer connection and offers a brand-new session to the Viewer. */
    fun newSession(): Boolean {
        closePeer()
        session = UUID.randomUUID().toString().replace("-", "")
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
                Log.i(TAG, "ice: $state")
                main.post { handleIceState(state) }
            }
        }
        val p = rtc.factory.createPeerConnection(rtc.newConfig(), observer) ?: return false
        pc = p
        remoteSet = false
        pendingCandidates.clear()
        audioTx = p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, sendOnly("jannat-mic"))
        cameraTx = p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, sendOnly("jannat-camera"))
        screenTx = p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, sendOnly("jannat-screen"))
        attachTracks()
        createOffer(iceRestart = false)
        return true
    }

    private fun sendOnly(streamId: String) =
        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(streamId))

    private fun handleIceState(state: PeerConnection.IceConnectionState?) {
        disconnectedCheck?.let { main.removeCallbacks(it) }
        disconnectedCheck = null
        when (state) {
            PeerConnection.IceConnectionState.FAILED -> createOffer(iceRestart = true)
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                val check = Runnable { restartIceIfNotConnected() }
                disconnectedCheck = check
                main.postDelayed(check, 4_000)
            }
            else -> Unit
        }
    }

    /** Called on network changes and by the Viewer's `request-offer`. Re-uses the same session. */
    fun restartIceIfNotConnected() {
        val p = pc ?: return
        val state = p.iceConnectionState()
        if (state != PeerConnection.IceConnectionState.CONNECTED && state != PeerConnection.IceConnectionState.COMPLETED) {
            createOffer(iceRestart = true)
        }
    }

    val hasPeer: Boolean get() = pc != null

    fun forceIceRestart() = createOffer(iceRestart = true)

    private fun createOffer(iceRestart: Boolean) {
        val p = pc ?: return
        val constraints = MediaConstraints()
        if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        p.createOffer(
            object : SdpAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    sdp ?: return
                    p.setLocalDescription(
                        object : SdpAdapter() {
                            override fun onSetSuccess() {
                                val mids = JSONObject()
                                    .put("audio", audioTx?.mid ?: "")
                                    .put("camera", cameraTx?.mid ?: "")
                                    .put("screen", screenTx?.mid ?: "")
                                val payload = JSONObject()
                                    .put("session", session)
                                    .put("sdp", sdp.description)
                                    .put("mids", mids)
                                    .put("restart", iceRestart)
                                listener.onSignal("offer", payload.toString())
                            }

                            override fun onSetFailure(error: String?) {
                                Log.w(TAG, "setLocalDescription failed: $error")
                            }
                        },
                        sdp,
                    )
                }

                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createOffer failed: $error")
                }
            },
            constraints,
        )
    }

    fun onAnswer(payload: JSONObject) {
        val p = pc ?: return
        if (payload.optString("session") != session) return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, payload.optString("sdp"))
        p.setRemoteDescription(
            object : SdpAdapter() {
                override fun onSetSuccess() {
                    main.post {
                        remoteSet = true
                        pendingCandidates.forEach { p.addIceCandidate(it) }
                        pendingCandidates.clear()
                    }
                }

                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setRemoteDescription(answer) failed: $error")
                }
            },
            desc,
        )
    }

    fun onRemoteCandidate(payload: JSONObject) {
        val p = pc ?: return
        if (payload.optString("session") != session) return
        val candidate = IceCandidate(
            payload.optString("sdpMid"),
            payload.optInt("sdpMLineIndex"),
            payload.optString("candidate"),
        )
        if (remoteSet) p.addIceCandidate(candidate) else pendingCandidates += candidate
    }

    private fun closePeer() {
        disconnectedCheck?.let { main.removeCallbacks(it) }
        disconnectedCheck = null
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        pc = null
        audioTx = null
        cameraTx = null
        screenTx = null
        remoteSet = false
        pendingCandidates.clear()
    }

    // ------------------------------------------------------------------ tracks

    private fun attachTracks() {
        val systemAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            pc != null && micLive && (screenCapturing || cameraLive)
        // Noise suppression and friends would mangle music, so they are off while mixing.
        if (micLive && micProcessed == systemAudio) buildMic(processed = !systemAudio)
        syncSystemAudio(systemAudio)
        setTrack(audioTx?.sender, if (micLive) audioTrack else null, 64_000)
        setTrack(cameraTx?.sender, if (cameraLive) cameraTrack else null, 1_500_000)
        setTrack(screenTx?.sender, if (screenSending && screenCapturing) screenTrack else null, 2_500_000)
    }

    private fun setTrack(sender: RtpSender?, track: org.webrtc.MediaStreamTrack?, maxBitrate: Int) {
        sender ?: return
        runCatching { sender.setTrack(track, false) }.onFailure { Log.w(TAG, "setTrack failed: ${it.message}") }
        if (track != null) {
            runCatching {
                val params = sender.parameters
                params.encodings.forEach { it.maxBitrateBps = maxBitrate }
                sender.parameters = params
            }
        }
    }

    // ---- system (playback) audio ----

    private fun syncSystemAudio(wanted: Boolean) {
        val projection = screenCapturer?.mediaProjection
        if (wanted && projection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SystemAudioMixer.start(projection, context.getSystemService(AudioManager::class.java))
        } else {
            SystemAudioMixer.stop()
        }
    }

    // ---- microphone ----

    /** (Re)creates the mic track. Swapping it on the sender needs no renegotiation. */
    private fun buildMic(processed: Boolean) {
        val oldTrack = audioTrack
        val oldSource = audioSource
        val constraints = MediaConstraints()
        listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter")
            .forEach { constraints.mandatory.add(MediaConstraints.KeyValuePair(it, processed.toString())) }
        audioSource = rtc.factory.createAudioSource(constraints)
        audioTrack = rtc.factory.createAudioTrack("jannat-mic-track", audioSource)
        micProcessed = processed
        setTrack(audioTx?.sender, if (micLive) audioTrack else null, 64_000)
        runCatching { oldTrack?.dispose() }
        runCatching { oldSource?.dispose() }
    }

    fun startMic() {
        if (audioTrack == null) buildMic(processed = true)
        audioTrack?.setEnabled(true)
        micLive = true
        attachTracks()
        listener.onMediaChanged()
    }

    fun stopMic() {
        micLive = false
        attachTracks()
        audioTrack?.setEnabled(false)
        listener.onMediaChanged()
    }

    // ---- camera ----

    /** Opens the camera (Front or Back). Returns false if no camera could be opened. */
    fun startCamera(front: Boolean): Boolean {
        if (cameraLive) {
            if (front != cameraFront) switchCamera()
            return true
        }
        return try {
            val enumerator = Camera2Enumerator(context)
            val names = enumerator.deviceNames
            val name = names.firstOrNull { enumerator.isFrontFacing(it) == front } ?: names.firstOrNull() ?: return false
            val capturer = enumerator.createCapturer(
                name,
                object : CameraVideoCapturer.CameraEventsHandler {
                    override fun onCameraError(errorDescription: String?) {
                        Log.w(TAG, "camera error: $errorDescription")
                        main.post { stopCamera() }
                    }

                    override fun onCameraDisconnected() {
                        main.post { stopCamera() }
                    }

                    override fun onCameraFreezed(errorDescription: String?) = Unit
                    override fun onCameraOpening(cameraName: String?) = Unit
                    override fun onFirstFrameAvailable() = Unit
                    override fun onCameraClosed() = Unit
                },
            ) ?: return false
            val helper = SurfaceTextureHelper.create("JannatCamera", rtc.eglBase.eglBaseContext)
            val source = rtc.factory.createVideoSource(false)
            capturer.initialize(helper, context, source.capturerObserver)
            capturer.startCapture(1280, 720, 30)
            cameraCapturer = capturer
            cameraHelper = helper
            cameraSource = source
            cameraTrack = rtc.factory.createVideoTrack("jannat-camera-track", source)
            cameraFront = enumerator.isFrontFacing(name)
            cameraLive = true
            attachTracks()
            listener.onMediaChanged()
            true
        } catch (e: Exception) {
            Log.w(TAG, "startCamera failed: ${e.message}")
            stopCamera()
            false
        }
    }

    /** Toggles Front/Back without dropping the track (viewer sees no renegotiation). */
    fun switchCamera() {
        val capturer = cameraCapturer ?: return
        capturer.switchCamera(
            object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    cameraFront = isFrontCamera
                    main.post { listener.onMediaChanged() }
                }

                override fun onCameraSwitchError(errorDescription: String?) {
                    Log.w(TAG, "switchCamera failed: $errorDescription")
                }
            },
        )
    }

    fun stopCamera() {
        val wasLive = cameraLive
        cameraLive = false
        attachTracks()
        runCatching { cameraCapturer?.stopCapture() }
        runCatching { cameraCapturer?.dispose() }
        cameraCapturer = null
        runCatching { cameraTrack?.dispose() }
        cameraTrack = null
        runCatching { cameraSource?.dispose() }
        cameraSource = null
        runCatching { cameraHelper?.dispose() }
        cameraHelper = null
        if (wasLive) listener.onMediaChanged()
    }

    // ---- screen ----

    /** Must be called only after the service entered the mediaProjection foreground type. */
    fun startScreen(permissionData: Intent): Boolean {
        // Silent: a "screen stopped" event here would drop the FGS type we are about to need.
        releaseScreen()
        val generation = ++screenGeneration
        return try {
            val capturer = ScreenCapturerAndroid(
                permissionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        android.util.Log.w(TAG, "MediaProjection.onStop (gen=$generation, cur=$screenGeneration, cap=$screenCapturing)")
                    main.post {
                        if (generation == screenGeneration) {
                            HostHub.update { it.copy(fgsLimited = true, lastError = "MediaProjection stopped by system (gen=$generation)") }
                            stopScreen()
                        }
                    }
                    }

                    // Android 14+: size of the shared app or display, including rotations.
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post {
                            if (generation != screenGeneration) return@post
                            contentSize = width to height
                            onConfigurationChanged()
                        }
                    }
                },
            )
            // Assigned before starting so that a failed start is still fully cleaned up.
            screenCapturer = capturer
            val helper = SurfaceTextureHelper.create("JannatScreen", rtc.eglBase.eglBaseContext)
            screenHelper = helper
            val source = rtc.factory.createVideoSource(true)
            screenSource = source
            capturer.initialize(helper, context, source.capturerObserver)
            val (w, h) = screenSize()
            capturer.startCapture(w, h, 15)
            screenTrack = rtc.factory.createVideoTrack("jannat-screen-track", source)
            screenCapturing = true
            attachTracks()
            listener.onMediaChanged()
            true
        } catch (e: Exception) {
            Log.w(TAG, "startScreen failed: ${e.message}")
            releaseScreen()
            false
        }
    }

    fun setScreenSending(on: Boolean) {
        screenSending = on && screenCapturing
        attachTracks()
        listener.onMediaChanged()
    }

    fun onConfigurationChanged() {
        val capturer = screenCapturer ?: return
        val (w, h) = screenSize()
        runCatching { capturer.changeCaptureFormat(w, h, 15) }
    }

    /** Ends the MediaProjection itself; the next share needs a new consent. */
    fun stopScreen() {
        val was = screenCapturing
        releaseScreen()
        if (was) listener.onMediaChanged()
    }

    private fun releaseScreen() {
        screenGeneration++
        screenCapturing = false
        screenSending = false
        attachTracks()
        runCatching { screenCapturer?.stopCapture() }
        runCatching { screenCapturer?.dispose() }
        screenCapturer = null
        runCatching { screenTrack?.dispose() }
        screenTrack = null
        runCatching { screenSource?.dispose() }
        screenSource = null
        runCatching { screenHelper?.dispose() }
        screenHelper = null
        contentSize = null
    }

    private fun screenSize(): Pair<Int, Int> {
        val (rawW, rawH) = contentSize ?: context.getSystemService(WindowManager::class.java)
            .currentWindowMetrics.bounds.let { it.width() to it.height() }
        val longSide = maxOf(rawW, rawH).toFloat()
        val scale = if (longSide > 1280f) 1280f / longSide else 1f
        val w = ((rawW * scale).toInt() / 2) * 2
        val h = ((rawH * scale).toInt() / 2) * 2
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }

    /** Viewer left: stop sending, mic and camera, but keep the screen projection alive. */
    fun releasePeer() {
        closePeer()
        screenSending = false
        SystemAudioMixer.stop()
        stopCamera()
        micLive = false
        runCatching { audioTrack?.dispose() }
        audioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
    }

    /** Stops everything, including the projection (session ended or replaced). */
    fun releaseAll() {
        releasePeer()
        stopScreen()
    }
}
