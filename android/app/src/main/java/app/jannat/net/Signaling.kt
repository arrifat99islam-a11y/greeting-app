package app.jannat.net

import android.os.SystemClock
import android.util.Log
import app.jannat.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

private const val TAG = "Signaling"

/** Exponential backoff with jitter: ~1s, 2s, 4s, 8s, 16s, then 30s. */
object Backoff {
    fun delayMs(attempt: Int): Long {
        val exp = min(5, max(0, attempt - 1))
        val base = min(30_000L, 1_000L shl exp)
        val jitter = Random.nextDouble(0.8, 1.2)
        return (base * jitter).toLong()
    }
}

sealed interface LinkState {
    data object Idle : LinkState
    data object Connecting : LinkState
    data object Online : LinkState
    data class Retrying(val attempt: Int, val delayMs: Long, val reason: String) : LinkState
    data class Fatal(val code: String, val message: String) : LinkState
}

data class Presence(val hostOnline: Boolean = false, val viewerOnline: Boolean = false)

sealed interface SignalEvent {
    /** Result of room registration / join. */
    data class Welcome(val hostOnline: Boolean, val viewerOnline: Boolean, val paired: Boolean) : SignalEvent

    data class Message(val id: Long, val from: String, val kind: String, val payload: String) : SignalEvent
}

class FatalSignalingException(val code: String, message: String) : Exception(message)

private class WsUnavailable : IOException("WebSocket unavailable")

object Net {
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val baseUrl: String get() = BuildConfig.SERVER_URL.trimEnd('/')
    private val json = "application/json; charset=utf-8".toMediaType()

    data class ApiResult(val code: Int, val body: JSONObject?)

    /** GET /api/health must answer {"ok":true}; it also proves Neon PostgreSQL is reachable. */
    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$baseUrl/api/health").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use false
            val text = response.body?.string().orEmpty()
            runCatching { JSONObject(text).optBoolean("ok", false) }.getOrDefault(false)
        }
    }

    suspend fun post(path: String, body: JSONObject): ApiResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl$path")
            .post(body.toString().toRequestBody(json))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            ApiResult(response.code, runCatching { JSONObject(text) }.getOrNull())
        }
    }
}

/**
 * One signaling session (Host or Viewer) against the Vercel + Neon backend.
 *
 *  1. GET  /api/health            – backend + database verification
 *  2. POST /api/signaling/hello   – room registration (host) / join (viewer)
 *  3. stream                      – WebSocket first (wss://…/api/signaling/stream); Vercel
 *                                   serverless cannot upgrade, so it falls back to SSE on the
 *                                   same URL automatically
 *  4. POST /api/signaling/message – SDP offer/answer, ICE candidates, commands, status
 *
 * Any failure is retried forever with exponential backoff; a stream that ends normally
 * (the server rotates it every ~50 s) is resumed instantly from the last message id.
 */
class SignalingClient(
    private val scope: CoroutineScope,
    private val role: String,
    private val room: String,
    private val peerId: String,
) {
    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _presence = MutableStateFlow(Presence())
    val presence: StateFlow<Presence> = _presence.asStateFlow()

    private val _events = MutableSharedFlow<SignalEvent>(extraBufferCapacity = 512)
    val events: SharedFlow<SignalEvent> = _events.asSharedFlow()

    private val inbox = Channel<JSONObject>(Channel.UNLIMITED)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var cursor = 0L
    @Volatile private var frames = 0L
    private var job: Job? = null

    /** [fresh] = no WebRTC session exists yet, so the Host should (re)offer. */
    fun start(fresh: Boolean = true) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Default) { run(fresh) }
    }

    /** Skips the current backoff wait (user pressed Retry, or the network came back). */
    fun retryNow() {
        wake.trySend(Unit)
    }

    suspend fun send(kind: String, payload: String = ""): Boolean {
        val body = JSONObject().put("room", room).put("peerId", peerId).put("kind", kind).put("payload", payload)
        return try {
            val res = Net.post("/api/signaling/message", body)
            if (res.code !in 200..299) Log.w(TAG, "send($kind) -> HTTP ${res.code} ${res.body}")
            res.code in 200..299
        } catch (e: IOException) {
            Log.w(TAG, "send($kind) failed: ${e.message}")
            false
        }
    }

    /** Stops the loop. With [sendBye] the other peer (and, for the host, the room) is told first. */
    suspend fun close(sendBye: Boolean) {
        if (sendBye) {
            withTimeoutOrNull(4_000) { send("bye") }
        }
        job?.cancel()
        job = null
        _link.value = LinkState.Idle
    }

    private suspend fun run(fresh: Boolean) {
        var attempt = 0
        var firstHello = true
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                _link.value = if (attempt == 0) LinkState.Connecting else _link.value
                if (!Net.health()) throw IOException("Backend health check failed")

                val hello = JSONObject()
                    .put("room", room).put("peerId", peerId).put("role", role)
                    .put("fresh", fresh && firstHello)
                val res = Net.post("/api/signaling/hello", hello)
                when {
                    res.code == 404 -> throw FatalSignalingException("room_not_found", "Code not found. Check it and try again.")
                    res.code == 409 -> throw FatalSignalingException("code_in_use", "This code is already hosted by another device.")
                    res.code in 400..499 -> throw FatalSignalingException("bad_request", "Backend rejected the request (HTTP ${res.code}).")
                    res.code !in 200..299 -> throw IOException("Backend error HTTP ${res.code}")
                }
                firstHello = false
                val body = res.body ?: JSONObject()
                val online = if (role == "viewer") body.optBoolean("hostOnline") else body.optBoolean("viewerOnline")
                _presence.value = if (role == "viewer") Presence(hostOnline = online, viewerOnline = true)
                else Presence(hostOnline = true, viewerOnline = online)
                _link.value = LinkState.Online
                _events.tryEmit(
                    SignalEvent.Welcome(
                        hostOnline = role == "host" || online,
                        viewerOnline = role == "viewer" || online,
                        paired = body.optBoolean("paired", role == "viewer"),
                    ),
                )

                val streamStart = SystemClock.elapsedRealtime()
                try {
                    streamLoop()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FatalSignalingException) {
                    throw e
                } catch (e: Exception) {
                    if (SystemClock.elapsedRealtime() - streamStart > 8_000) attempt = 0
                    throw e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FatalSignalingException) {
                Log.w(TAG, "fatal: ${e.code}")
                _link.value = LinkState.Fatal(e.code, e.message.orEmpty())
                return
            } catch (e: Exception) {
                attempt++
                val delayMs = Backoff.delayMs(attempt)
                Log.w(TAG, "retry #$attempt in ${delayMs}ms: ${e.message}")
                _link.value = LinkState.Retrying(attempt, delayMs, e.message ?: e.javaClass.simpleName)
                wake.tryReceive()
                withTimeoutOrNull(delayMs) { wake.receive() }
            }
        }
    }

    // ---------------------------------------------------------------- streaming

    private suspend fun streamLoop() = coroutineScope {
        val consumer = launch { for (frame in inbox) process(frame) }
        try {
            while (true) {
                val began = SystemClock.elapsedRealtime()
                val framesBefore = frames
                if (!wsUnavailable) {
                    try {
                        streamWebSocket()
                    } catch (_: WsUnavailable) {
                        wsUnavailable = true
                        Log.i(TAG, "WebSocket not available on this backend, using HTTPS SSE")
                        continue
                    }
                } else {
                    streamSse()
                }
                if (SystemClock.elapsedRealtime() - began < 1_500 && frames == framesBefore) {
                    throw IOException("Signaling stream closed immediately")
                }
            }
        } finally {
            consumer.cancel()
        }
    }

    private fun streamUrl(scheme: String? = null): String {
        val base = if (scheme == "ws") BuildConfig.WS_URL else "${Net.baseUrl}/api/signaling/stream"
        val httpBase = base.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
        return httpBase.toHttpUrl().newBuilder()
            .addQueryParameter("room", room)
            .addQueryParameter("peerId", peerId)
            .addQueryParameter("role", role)
            .addQueryParameter("after", cursor.toString())
            .build()
            .toString()
    }

    private fun push(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        frames++
        if (obj.optString("type") == "message") cursor = max(cursor, obj.optLong("id"))
        inbox.trySend(obj)
    }

    private fun process(frame: JSONObject) {
        when (frame.optString("type")) {
            "presence" -> _presence.value = Presence(frame.optBoolean("hostOnline"), frame.optBoolean("viewerOnline"))
            "message" -> {
                val kind = frame.optString("kind")
                if (kind == "replaced") {
                    throw FatalSignalingException("replaced", "Another viewer connected with this code.")
                }
                _events.tryEmit(
                    SignalEvent.Message(frame.optLong("id"), frame.optString("from"), kind, frame.optString("payload")),
                )
            }
            "closed" -> {
                if (frame.optString("reason") == "room_closed") {
                    throw FatalSignalingException("room_closed", "The host ended this session.")
                }
                // Another device took over this code; re-joining would just fight over the room.
                throw FatalSignalingException("replaced", "Another device took over this code.")
            }
            "error" -> throw IOException(frame.optString("error", "server_error"))
        }
    }

    private suspend fun streamSse() = coroutineScope {
        val request = Request.Builder()
            .url(streamUrl())
            .header("Accept", "text/event-stream")
            .build()
        val call = Net.http.newCall(request)
        val canceller = launch {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                call.execute().use { response ->
                    if (response.code == 403) {
                        throw FatalSignalingException("replaced", "Another device took over this code.")
                    }
                    if (response.code == 404) {
                        throw IOException("Room not registered (HTTP 404), re-joining")
                    }
                    if (!response.isSuccessful) throw IOException("Stream failed: HTTP ${response.code}")
                    val source = response.body?.source() ?: throw IOException("Empty stream")
                    val data = StringBuilder()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.startsWith(":") -> Unit
                            line.isEmpty() -> {
                                if (data.isNotEmpty()) push(data.toString())
                                data.setLength(0)
                            }
                            line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                        }
                    }
                }
            }
        } finally {
            canceller.cancel()
        }
    }

    private suspend fun streamWebSocket() = suspendCancellableCoroutine<Unit> { cont ->
        var opened = false
        val request = Request.Builder().url(streamUrl("ws")).build()
        val socket = Net.http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                }

                override fun onMessage(webSocket: WebSocket, text: String) = push(text.removePrefix("data:").trim())

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (cont.isActive) cont.resumeWith(Result.success(Unit))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!cont.isActive) return
                    if (opened) cont.resumeWith(Result.failure(IOException(t.message ?: "WebSocket failure")))
                    else cont.resumeWith(Result.failure(WsUnavailable()))
                }
            },
        )
        cont.invokeOnCancellation { socket.cancel() }
    }

    private companion object {
        @Volatile var wsUnavailable = false
    }
}
