package ai.pipilot.data.realtime

import ai.pipilot.data.remote.PiJson
import ai.pipilot.data.remote.SessionManager
import ai.pipilot.domain.repository.ConnectionState
import ai.pipilot.domain.repository.RealtimeClient
import ai.pipilot.domain.repository.RealtimeEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * WebSocket client for `/api/v1/ws`.
 *  - Topic subscriptions are reference-counted by collectors of [events].
 *  - After any reconnect it re-subscribes with `resume` = last seen seq per topic, so the
 *    agent replays missed events (or sends `resync`, surfaced as an event with `{"resync":true}`).
 *  - Close code 4001 (token expired/revoked) → refresh the token, then reconnect.
 *  - Exponential backoff 1 s → 30 s while started.
 */
class WsRealtimeClient(
    private val sessions: SessionManager,
    private val client: OkHttpClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : RealtimeClient {
    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val bus = MutableSharedFlow<RealtimeEvent>(extraBufferCapacity = 512)
    private val _frames = MutableSharedFlow<JsonObject>(extraBufferCapacity = 512)
    override val frames: Flow<JsonObject> = _frames.asSharedFlow()

    private val refCounts = ConcurrentHashMap<String, Int>()
    private val lastSeq = ConcurrentHashMap<String, Long>()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var started = false
    private var loop: Job? = null
    private var attempt = 0

    override fun events(topic: String): Flow<RealtimeEvent> = bus
        .filter { it.topic == topic }
        .onStart {
            val n = refCounts.merge(topic, 1, Int::plus) ?: 1
            if (n == 1) sendSubscribe(listOf(topic))
        }
        .onCompletion {
            val n = refCounts.compute(topic) { _, v -> if (v == null || v <= 1) null else v - 1 }
            if (n == null) socket?.send(frame("unsubscribe", listOf(topic)))
        }

    override fun send(frame: JsonObject): Boolean = socket?.send(frame.toString()) ?: false

    override fun start() {
        if (started) return
        started = true
        connect()
    }

    override fun stop() {
        started = false
        loop?.cancel()
        socket?.close(1000, "app in background")
        socket = null
        _state.value = ConnectionState.DISCONNECTED
    }

    private fun frame(op: String, topics: List<String>, withResume: Boolean = false) = buildJsonObject {
        put("op", op)
        putJsonArray("topics") { topics.forEach { add(JsonPrimitive(it)) } }
        if (withResume) putJsonObject("resume") { topics.forEach { t -> lastSeq[t]?.let { put(t, it) } } }
    }.toString()

    private fun sendSubscribe(topics: List<String>) {
        socket?.send(frame("subscribe", topics, withResume = true))
    }

    private fun connect() {
        loop?.cancel()
        loop = scope.launch {
            val token = runCatching { sessions.accessToken() }.getOrNull()
            val base = sessions.session.value?.baseUrl
            if (token == null || base == null) { _state.value = ConnectionState.DISCONNECTED; return@launch }
            _state.value = if (attempt == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING
            val url = base.trimEnd('/').replaceFirst("http", "ws") + "/api/v1/ws"
            val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
            socket = client.newWebSocket(req, Listener(token))
        }
    }

    private fun scheduleReconnect(refreshFirst: String?) {
        if (!started) return
        socket = null
        _state.value = ConnectionState.RECONNECTING
        loop?.cancel()
        loop = scope.launch {
            if (refreshFirst != null) runCatching { sessions.refresh(refreshFirst) }
            val wait = min(30_000L, 1_000L shl min(attempt, 5))
            attempt++
            delay(wait)
            if (started) connect()
        }
    }

    private inner class Listener(private val token: String) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            attempt = 0
            _state.value = ConnectionState.CONNECTED
            val topics = refCounts.keys.toList()
            if (topics.isNotEmpty()) webSocket.send(frame("subscribe", topics, withResume = true))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = runCatching { PiJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            when (msg["op"]?.jsonPrimitive?.content) {
                "event" -> {
                    val topic = msg["topic"]?.jsonPrimitive?.content ?: return
                    if (msg.containsKey("stream")) { _frames.tryEmit(msg); return } // per-client log stream
                    val seq = msg["seq"]?.jsonPrimitive?.longOrNull ?: 0
                    lastSeq[topic] = seq
                    bus.tryEmit(RealtimeEvent(topic, seq, msg["ts"]?.jsonPrimitive?.longOrNull ?: 0, msg["data"] ?: JsonObject(emptyMap())))
                }
                "resync" -> {
                    val topic = msg["topic"]?.jsonPrimitive?.content ?: return
                    lastSeq[topic] = msg["seq"]?.jsonPrimitive?.longOrNull ?: 0
                    bus.tryEmit(RealtimeEvent(topic, lastSeq[topic] ?: 0, System.currentTimeMillis(), buildJsonObject { put("resync", true) }))
                }
                "subscribed" -> msg["seqs"]?.jsonObject?.forEach { (t, v) -> lastSeq.putIfAbsent(t, v.jsonPrimitive.longOrNull ?: 0) }
                else -> _frames.tryEmit(msg)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (socket !== webSocket && socket != null) return
            if (code == 1000 && !started) return
            scheduleReconnect(if (code == 4001) token else null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socket !== webSocket && socket != null) return
            scheduleReconnect(if (response?.code == 401) token else null)
        }
    }
}
