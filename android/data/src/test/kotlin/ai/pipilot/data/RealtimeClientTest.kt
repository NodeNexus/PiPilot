package ai.pipilot.data

import ai.pipilot.data.local.StoredSession
import ai.pipilot.data.realtime.WsRealtimeClient
import ai.pipilot.data.remote.SessionManager
import ai.pipilot.domain.repository.ConnectionState
import ai.pipilot.domain.repository.RealtimeEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RealtimeClientTest {
    private lateinit var server: MockWebServer
    private val serverSockets = LinkedBlockingQueue<WebSocket>()
    private val allSockets = java.util.concurrent.CopyOnWriteArrayList<WebSocket>()
    private val received = LinkedBlockingQueue<String>()
    private val upgrades = LinkedBlockingQueue<String>() // Authorization header per upgrade
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var client: WsRealtimeClient

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath.endsWith("/auth/refresh") -> MockResponse.Builder().code(200).addHeader("content-type", "application/json")
                    .body("""{"ok":true,"data":{"accessToken":"fresh","accessTokenExpiresIn":900,"refreshToken":"r2","refreshTokenExpiresAt":9999999999999}}""").build()
                request.url.encodedPath.endsWith("/api/v1/ws") -> {
                    upgrades.add(request.headers["Authorization"] ?: "")
                    MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { allSockets.add(webSocket); serverSockets.add(webSocket) }
                        override fun onMessage(webSocket: WebSocket, text: String) { received.add(text) }
                    }).build()
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
        val store = MemoryTokenStore(StoredSession(server.url("/").toString().trimEnd('/'), "d", "p", "owner", "first", System.currentTimeMillis() + 600_000, "r1", Long.MAX_VALUE))
        val http = OkHttpClient()
        val sessions = SessionManager(store, http)
        runBlocking { sessions.load() }
        client = WsRealtimeClient(sessions, http, scope)
    }

    @After fun tearDown() {
        client.stop()
        scope.cancel()
        allSockets.forEach { runCatching { it.close(1001, null) } }
        Thread.sleep(200)
        // MockWebServer may time out draining upgraded connections; that is a test-harness detail.
        runCatching { server.close() }
    }

    private fun next(): String = received.poll(5, TimeUnit.SECONDS) ?: error("no frame from client")

    @Test fun subscribesReceivesAndResumesAfterTokenExpiry() = runBlocking {
        val events = Channel<RealtimeEvent>(Channel.UNLIMITED)
        val job = scope.launch { client.events("system.metrics").collect { events.send(it) } }
        client.start()
        withTimeout(5000) { client.state.first { it == ConnectionState.CONNECTED } }
        assertEquals("Bearer first", upgrades.poll(5, TimeUnit.SECONDS))
        val ws1 = serverSockets.poll(5, TimeUnit.SECONDS)!!
        assertTrue(next().contains("\"op\":\"subscribe\""))

        ws1.send("""{"op":"event","topic":"system.metrics","seq":7,"ts":1,"data":{"ts":1,"summary":{"cpuPercent":12.5}}}""")
        val ev = withTimeout(5000) { events.receive() }
        assertEquals(7L, ev.seq)

        // Agent closes with 4001 (token expired): client refreshes, reconnects, resumes from seq 7.
        ws1.close(4001, "Access token expired")
        val auth2 = upgrades.poll(10, TimeUnit.SECONDS)
        assertEquals("Bearer fresh", auth2)
        // The first connect may subscribe twice (collector start and socket open race), so skip any leftover of that.
        val resubscribe = generateSequence { received.poll(5, TimeUnit.SECONDS) }.first { it.contains("subscribe") && !it.contains("\"resume\":{}") }
        assertTrue(resubscribe, resubscribe.contains("\"resume\":{\"system.metrics\":7}"))

        // Resync from the agent is surfaced so screens reload.
        val ws2 = serverSockets.poll(5, TimeUnit.SECONDS)!!
        ws2.send("""{"op":"resync","topic":"system.metrics","seq":300}""")
        val resync = withTimeout(5000) { events.receive() }
        assertTrue(resync.data.toString().contains("resync"))
        job.cancel()
    }

    @Test fun lastCollectorUnsubscribes() = runBlocking {
        client.start()
        withTimeout(5000) { client.state.first { it == ConnectionState.CONNECTED } }
        serverSockets.poll(5, TimeUnit.SECONDS)
        val job = scope.launch { client.events("ai.stream").collect {} }
        assertTrue(next().contains("ai.stream"))
        job.cancel()
        assertTrue(next().contains("\"op\":\"unsubscribe\""))
    }
}
