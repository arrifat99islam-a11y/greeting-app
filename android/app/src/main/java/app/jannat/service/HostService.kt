package app.jannat.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.jannat.JannatApp
import app.jannat.MainActivity
import app.jannat.R
import app.jannat.core.Codes
import app.jannat.net.LinkState
import app.jannat.net.SignalEvent
import app.jannat.net.SignalingClient
import app.jannat.rtc.HostEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val TAG = "HostService"
private const val CHANNEL_ID = "jannat_host"
private const val NOTIFICATION_ID = 4242
private const val PROJECTION_IDLE_TIMEOUT_MS = 10 * 60_000L

/**
 * Owns the whole Host session so it survives the Activity being minimized or destroyed:
 * signaling, the one-way WebRTC publisher, camera / microphone / MediaProjection capture.
 * START_STICKY: if the OS reclaims the process the service is recreated and re-pairs with the
 * same (persisted) code. (A user force-stop or Recent-apps kill by some OEMs is the user's
 * explicit choice; the session resumes the next time the app is opened.)
 */
class HostService : Service(), HostEngine.Listener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = JannatApp.instance
    private val prefs get() = app.prefs

    private lateinit var engine: HostEngine
    private var client: SignalingClient? = null
    private val outbox = Channel<Pair<String, String>>(Channel.UNLIMITED)

    private var currentTypes = 0
    private var projectionRequested = false
    private var unlockJob: Job? = null
    private var projectionIdleJob: Job? = null
    private val sessionJobs = mutableListOf<Job>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var locked = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        engine = HostEngine(this, app.rtc, this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        if (action == ACTION_END) {
            endSession(startId)
            return START_NOT_STICKY
        }
        if (action == ACTION_RESTART) {
            restartWithFreshCode()
            return START_STICKY
        }
        if (intent == null && !prefs.hostActive) {
            // Sticky restart but the user already ended the session.
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_RETRY) {
            client?.retryNow()
            return START_STICKY
        }
        if (action == ACTION_STOP_SCREEN) {
            engine.stopScreen()
            return START_STICKY
        }

        when (action) {
            ACTION_PROJECTION -> {
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION_DATA, Intent::class.java)
                projectionRequested = true
                HostHub.update { it.copy(lastError = null) }
                val types = promote(projection = true)
                if (FgsTypes.has(types, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) && data != null) {
                    beginSession()
                    if (engine.startScreen(data)) {
                        projectionRequested = false
                        HostHub.update { it.copy(fgsLimited = false) }
                    } else {
                        projectionRequested = false
                        promote(projection = false)
                        HostHub.update { it.copy(fgsLimited = true, lastError = "startScreen returned false") }
                    }
                } else {
                    projectionRequested = false
                    HostHub.update { it.copy(fgsLimited = true, lastError = "Missing projection FGS type or data") }
                }
                refreshMedia()
            }
            ACTION_REFRESH -> {
                promote(projection = engine.screenCapturing)
                beginSession()
                if (locked) startMicIfPossible()
                refreshMedia()
                if (locked) sendStatus()
            }
            else -> { // ACTION_START or sticky restart (null intent)
                promote(projection = engine.screenCapturing)
                beginSession()
            }
        }
        return START_STICKY
    }

    // ------------------------------------------------------------------ foreground

    /**
     * Enters / upgrades the foreground state with only the types that are currently legal.
     * Never throws: on any refusal it falls back to the base type and flags the UI.
     */
    private fun promote(projection: Boolean): Int {
        val notification = buildNotification()
        val wanted = FgsTypes.compute(this, projection)
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, wanted)
            currentTypes = wanted
            HostHub.update { it.copy(fgsLimited = false) }
            wanted
        } catch (e: Exception) {
            Log.w(TAG, "startForeground($wanted) refused: ${e.message}; falling back to base type")
                val err = "FGS projection refused: ${e.javaClass.simpleName}: ${e.message}"
            val base = FgsTypes.base()
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, base)
                currentTypes = base
                HostHub.update { it.copy(fgsLimited = true) }
                base
            } catch (e2: Exception) {
                Log.e(TAG, "startForeground(base) refused: ${e2.message}")
                currentTypes = 0
                HostHub.update {
                    it.copy(phase = HostPhase.Failed, message = "Android refused to start the background service: ${e2.message}")
                }
                stopSelf()
                0
            }
        }
    }

    /**
     * For internal state changes only (not onStartCommand, which must always call
     * startForeground). Skipping no-op promotions avoids needless background refusals.
     */
    private fun repromote(projection: Boolean) {
        if (FgsTypes.compute(this, projection) != currentTypes) promote(projection) else refreshNotification()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_host),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.notif_channel_host_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val end = PendingIntent.getService(
            this, 1,
            Intent(this, HostService::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val s = HostHub.state.value
        val live = buildList {
            if (s.cameraLive) add("camera")
            if (s.screenLive) add("screen")
            if (s.micLive) add("microphone")
        }
        val standby = s.screenGranted && !s.screenLive
        val text = when {
            live.isNotEmpty() ->
                "LIVE · sharing ${live.joinToString(", ")}" + if (standby) " · screen on standby" else ""
            standby -> "Screen capture on standby · not sending"
            s.phase == HostPhase.Locked -> "Paired · waiting for permissions"
            s.phase == HostPhase.Failed -> "Pairing failed · retrying"
            s.phase == HostPhase.Waiting -> "Code ${Codes.pretty(s.code)} · waiting for a viewer"
            else -> "Connecting…"
        }
        val stopScreen = PendingIntent.getService(
            this, 2,
            Intent(this, HostService::class.java).setAction(ACTION_STOP_SCREEN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_jannat)
            .setContentTitle("Jannat host")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setColor(if (live.isNotEmpty()) 0xFFFF7B7B.toInt() else 0xFF10E58A.toInt())
            .setContentIntent(open)
            .addAction(0, "End session", end)
            .apply { if (s.screenGranted) addAction(0, "Stop screen", stopScreen) }
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    // ------------------------------------------------------------------ session

    private fun beginSession() {
        if (client != null) return
        val code = prefs.hostCode ?: Codes.generate().also { prefs.hostCode = it }
        prefs.hostActive = true
        HostHub.update { it.copy(phase = HostPhase.Pairing, code = code, message = "", fatal = false) }
        acquireWakeLock()
        registerNetworkCallback()

        val c = SignalingClient(scope, "host", code, prefs.hostPeerId)
        client = c
        while (outbox.tryReceive().isSuccess) { /* drop leftovers of a previous session */ }
        sessionJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { c.events.collect { onEvent(it) } }
        sessionJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { c.link.collect { onLink(it) } }
        sessionJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { c.presence.collect { onPresence(it.viewerOnline) } }
        sessionJobs += scope.launch {
            // One ordered outbound queue: offer always precedes its ICE candidates.
            for ((kind, payload) in outbox) c.send(kind, payload)
        }
        c.start(fresh = true)
    }

    private fun onLink(link: LinkState) {
        when (link) {
            LinkState.Idle, LinkState.Connecting -> HostHub.update {
                if (it.phase == HostPhase.Locked) it else it.copy(phase = HostPhase.Pairing)
            }
            LinkState.Online -> HostHub.update {
                when (it.phase) {
                    HostPhase.Locked -> it.copy(reconnecting = false)
                    else -> it.copy(phase = HostPhase.Waiting, message = "", reconnecting = false, fatal = false)
                }
            }
            is LinkState.Retrying -> HostHub.update {
                if (it.phase == HostPhase.Locked) it.copy(reconnecting = true)
                else it.copy(
                    phase = HostPhase.Failed,
                    message = link.reason,
                    retryAttempt = link.attempt,
                    retryInMs = link.delayMs,
                )
            }
            is LinkState.Fatal -> HostHub.update {
                it.copy(phase = HostPhase.Failed, message = link.message, fatal = true)
            }
        }
        refreshNotification()
    }

    private fun onPresence(viewerOnline: Boolean) {
        if (!locked) return
        if (viewerOnline) {
            unlockJob?.cancel()
            unlockJob = null
        } else if (unlockJob == null) {
            unlockJob = scope.launch {
                delay(25_000)
                viewerLeft()
            }
        }
    }

    private fun onEvent(event: SignalEvent) {
        when (event) {
            is SignalEvent.Welcome -> if (event.viewerOnline && event.paired) lock()
            is SignalEvent.Message -> onMessage(event)
        }
    }

    private fun onMessage(m: SignalEvent.Message) {
        val body = runCatching { JSONObject(m.payload.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        when (m.kind) {
            "peer-joined" -> {
                lock()
                engine.newSession()
                sendStatus()
            }
            "request-offer" -> {
                if (engine.hasPeer) engine.forceIceRestart() else engine.newSession()
                sendStatus()
            }
            "answer" -> engine.onAnswer(body)
            "candidate" -> engine.onRemoteCandidate(body)
            "command" -> onCommand(body)
            "bye" -> viewerLeft()
        }
    }

    /** Viewer commands are control only (camera on/off/switch, screen on/off). */
    private fun onCommand(cmd: JSONObject) {
        if (!locked) return
        when (cmd.optString("cmd")) {
            "camera" -> {
                if (cmd.optBoolean("on")) {
                    if (canUseCamera()) engine.startCamera(cmd.optString("facing", "front") != "back")
                } else {
                    engine.stopCamera()
                }
            }
            "switch-camera" -> if (engine.cameraLive) engine.switchCamera()
            "screen" -> engine.setScreenSending(cmd.optBoolean("on"))
            "status-request" -> Unit
        }
        sendStatus()
    }

    private fun canUseCamera(): Boolean =
        FgsTypes.cameraGranted(this) && FgsTypes.has(currentTypes, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

    private fun startMicIfPossible() {
        if (FgsTypes.micGranted(this) && FgsTypes.has(currentTypes, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)) {
            if (!engine.micLive) engine.startMic()
        }
    }

    private fun lock() {
        unlockJob?.cancel()
        unlockJob = null
        locked = true
        projectionIdleJob?.cancel()
        projectionIdleJob = null
        HostHub.update { it.copy(phase = HostPhase.Locked, message = "", reconnecting = false) }
        // Re-evaluate types now (permissions may have been granted before the viewer arrived).
        repromote(projection = engine.screenCapturing)
        startMicIfPossible()
        refreshMedia()
    }

    /** Viewer said bye (or vanished): stop publishing; the projection stays up for a while. */
    private fun viewerLeft() {
        unlockJob?.cancel()
        unlockJob = null
        locked = false
        engine.releasePeer()
        HostHub.update {
            it.copy(
                phase = HostPhase.Waiting,
                screenGranted = engine.screenCapturing, screenLive = false,
                cameraLive = false, micLive = false,
            )
        }
        repromote(projection = engine.screenCapturing)
        projectionIdleJob?.cancel()
        projectionIdleJob = if (engine.screenCapturing) {
            scope.launch {
                delay(PROJECTION_IDLE_TIMEOUT_MS)
                engine.stopScreen()
            }
        } else {
            null
        }
    }

    private fun sendStatus() {
        val status = JSONObject()
            .put(
                "camera",
                JSONObject().put("granted", FgsTypes.cameraGranted(this))
                    .put("live", engine.cameraLive).put("front", engine.cameraFront),
            )
            .put("screen", JSONObject().put("granted", engine.screenCapturing).put("live", engine.screenSending))
            .put("mic", JSONObject().put("granted", FgsTypes.micGranted(this)).put("live", engine.micLive))
        outbox.trySend("status" to status.toString())
    }

    private fun refreshMedia() {
        HostHub.update {
            it.copy(
                screenGranted = engine.screenCapturing,
                screenLive = engine.screenSending,
                cameraLive = engine.cameraLive,
                cameraFront = engine.cameraFront,
                micLive = engine.micLive,
            )
        }
        refreshNotification()
    }

    // ------------------------------------------------------------------ HostEngine.Listener

    override fun onSignal(kind: String, payload: String) {
        outbox.trySend(kind to payload)
    }

    override fun onMediaChanged() {
        scope.launch {
            val projectionNow = engine.screenCapturing
            if (projectionNow != projectionRequested) {
                projectionRequested = projectionNow
                repromote(projection = projectionNow)
            }
            refreshMedia()
            if (locked) sendStatus()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        engine.onConfigurationChanged()
    }

    // ------------------------------------------------------------------ network / power

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    client?.retryNow()
                    if (locked) engine.restartIceIfNotConnected()
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jannat:host").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseResources() {
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ------------------------------------------------------------------ end

    /**
     * "Generate a new code" after a fatal pairing error. The UI already stored the new code in
     * prefs; the old room (if it exists) is closed and a fresh session starts in one step.
     */
    private fun cancelSessionJobs() {
        sessionJobs.forEach { it.cancel() }
        sessionJobs.clear()
    }

    private fun restartWithFreshCode() {
        val old = client
        client = null
        cancelSessionJobs()
        locked = false
        unlockJob?.cancel()
        unlockJob = null
        projectionIdleJob?.cancel()
        projectionIdleJob = null
        engine.releaseAll()
        projectionRequested = false
        if (old != null) app.appScope.launch { old.close(sendBye = true) }
        promote(projection = false)
        beginSession()
    }

    /** Explicit restart: tells the viewer, deletes the room (the old code stops existing). */
    private fun endSession(startId: Int) {
        val c = client
        client = null
        cancelSessionJobs()
        locked = false
        unlockJob?.cancel()
        projectionIdleJob?.cancel()
        prefs.hostCode = null
        prefs.hostActive = false
        engine.releaseAll()
        releaseResources()
        HostHub.set(HostUiState())
        if (c != null) app.appScope.launch { c.close(sendBye = true) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        releaseResources()
        engine.releaseAll()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.jannat.action.START"
        const val ACTION_REFRESH = "app.jannat.action.REFRESH"
        const val ACTION_PROJECTION = "app.jannat.action.PROJECTION"
        const val ACTION_END = "app.jannat.action.END"
        const val ACTION_RETRY = "app.jannat.action.RETRY"
        const val ACTION_RESTART = "app.jannat.action.RESTART"
        const val ACTION_STOP_SCREEN = "app.jannat.action.STOP_SCREEN"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private fun intent(context: Context, action: String) =
            Intent(context, HostService::class.java).setAction(action)

        /** "Host" tapped: generate the permanent code (once) and start the session. */
        fun start(context: Context) {
            val prefs = JannatApp.instance.prefs
            val code = prefs.hostCode ?: Codes.generate().also { prefs.hostCode = it }
            prefs.hostActive = true
            HostHub.set(HostUiState(phase = HostPhase.Pairing, code = code))
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        /** Re-attach after the app was reopened (or the process was recreated). */
        fun resumeIfActive(context: Context) {
            val prefs = JannatApp.instance.prefs
            if (!prefs.hostActive) return
            val code = prefs.hostCode ?: return
            if (HostHub.state.value.phase == HostPhase.Idle) {
                HostHub.set(HostUiState(phase = HostPhase.Pairing, code = code))
            }
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        /** Fatal pairing error (code already in use): switch to a brand-new code atomically. */
        fun restartWithNewCode(context: Context) {
            val prefs = JannatApp.instance.prefs
            val code = Codes.generate()
            prefs.hostCode = code
            prefs.hostActive = true
            HostHub.set(HostUiState(phase = HostPhase.Pairing, code = code))
            ContextCompat.startForegroundService(context, intent(context, ACTION_RESTART))
        }

        /** "Retry now" on the failed/retry pairing state. The service is already foreground. */
        fun retry(context: Context) {
            context.startService(intent(context, ACTION_RETRY))
        }

        /** Call after a runtime permission result so the foreground type mask is upgraded. */
        fun refresh(context: Context) {
            ContextCompat.startForegroundService(context, intent(context, ACTION_REFRESH))
        }

        fun startProjection(context: Context, resultData: Intent) {
            ContextCompat.startForegroundService(
                context,
                intent(context, ACTION_PROJECTION).putExtra(EXTRA_PROJECTION_DATA, resultData),
            )
        }

        fun end(context: Context) {
            // The session is explicitly over: clear local state immediately so the UI leaves Host.
            val prefs = JannatApp.instance.prefs
            prefs.hostCode = null
            prefs.hostActive = false
            HostHub.set(HostUiState())
            context.startService(intent(context, ACTION_END))
        }
    }
}
