package ai.pipilot.data

import ai.pipilot.data.local.StoredSession
import ai.pipilot.data.local.TokenStore
import ai.pipilot.data.remote.ApiProvider
import ai.pipilot.data.remote.SessionManager
import ai.pipilot.data.remote.unwrap
import ai.pipilot.data.repo.RemoteRepositories
import ai.pipilot.domain.repository.ApiException
import ai.pipilot.domain.repository.ConnectionState
import ai.pipilot.domain.repository.RealtimeClient
import ai.pipilot.domain.repository.RealtimeEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MemoryTokenStore(var value: StoredSession? = null) : TokenStore {
    var writes = 0
    override suspend fun read() = value
    override suspend fun write(session: StoredSession?) { writes++; value = session }
}

class NoopRealtime : RealtimeClient {
    override val state = MutableStateFlow(ConnectionState.DISCONNECTED)
    var started = 0
    override fun events(topic: String): Flow<RealtimeEvent> = emptyFlow()
    override val frames: Flow<JsonObject> = emptyFlow()
    override fun send(frame: JsonObject) = false
    override fun start() { started++ }
    override fun stop() {}
}

/** Exercises the real OkHttp/Retrofit stack against an in-process HTTP server. */
class SessionAndApiTest {
    private lateinit var server: MockWebServer
    private lateinit var store: MemoryTokenStore
    private lateinit var sessions: SessionManager
    private lateinit var repos: RemoteRepositories
    private val refreshCalls = AtomicInteger()
    private var now = 1_000_000L
    @Volatile private var validToken = "access-2"
    @Volatile private var refreshStatus = 200

    private fun fixture(name: String) = javaClass.classLoader!!.getResource("contract/$name.json")!!.readText()
    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("content-type", "application/json").body(body).build()

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path.endsWith("/auth/pair") -> json(200, fixture("auth_pair"))
                    path.endsWith("/auth/refresh") -> {
                        refreshCalls.incrementAndGet()
                        Thread.sleep(50)
                        if (refreshStatus != 200) json(refreshStatus, """{"ok":false,"error":{"code":"UNAUTHORIZED","message":"Refresh token reuse detected"}}""")
                        else json(200, """{"ok":true,"data":{"accessToken":"$validToken","accessTokenExpiresIn":900,"refreshToken":"r-2","refreshTokenExpiresAt":9999999999999}}""")
                    }
                    path.endsWith("/health") -> json(200, fixture("health"))
                    path.endsWith("/docker/containers") -> json(503, fixture("docker_unavailable"))
                    path.endsWith("/system/snapshot") ->
                        if (request.headers["Authorization"] == "Bearer $validToken") json(200, fixture("system_snapshot"))
                        else json(401, fixture("error_forbidden"))
                    else -> json(404, """{"ok":false,"error":{"code":"NOT_FOUND","message":"Route not found"}}""")
                }
            }
        }
        server.start()
        store = MemoryTokenStore()
        val client = OkHttpClient()
        sessions = SessionManager(store, client) { now }
        repos = RemoteRepositories(sessions, ApiProvider(sessions, client), NoopRealtime(), null, client)
    }

    @After fun tearDown() { server.close() }

    private val base get() = server.url("/").toString().trimEnd('/')

    private fun seed(access: String = "access-1", expiresIn: Long = 900_000) {
        store.value = StoredSession(base, "dev-1", "Pixel", "owner", access, now + expiresIn, "r-1", now + 86_400_000)
        runBlocking { sessions.load() }
    }

    @Test fun pairingStoresEncryptedSessionAndStartsRealtime() = runBlocking {
        val device = repos.session.pair(base, " abcd-efgh ", "Pixel 9")
        assertEquals("operator", device.role)
        assertEquals(base, store.value!!.baseUrl)
        assertEquals(now + 900_000, store.value!!.accessExpiresAt)
        val req = server.takeRequest()
        assertTrue(req.body!!.utf8().contains("\"code\":\"ABCD-EFGH\""))
        assertEquals(1, (repos.realtime as NoopRealtime).started)
    }

    @Test fun expiredAccessTokenIsRefreshedTransparently() = runBlocking {
        seed("stale-token")
        val snap = repos.system.snapshot() // 401 → authenticator refresh → retry
        assertEquals(4, snap.cpu!!.cores)
        assertEquals(1, refreshCalls.get())
        assertEquals("access-2", store.value!!.accessToken)
        assertEquals("r-2", store.value!!.refreshToken) // rotation persisted
    }

    @Test fun proactiveRefreshShortlyBeforeExpiry() = runBlocking {
        seed("access-1", expiresIn = 30_000) // < 60 s left
        repos.system.snapshot()
        assertEquals(1, refreshCalls.get())
        val first = server.takeRequest()
        assertTrue(first.url.encodedPath.endsWith("/auth/refresh"))
    }

    @Test fun concurrentRequestsShareOneRefresh() = runBlocking {
        seed("stale-token")
        val results = (1..6).map { async(kotlinx.coroutines.Dispatchers.IO) { repos.system.snapshot() } }.awaitAll()
        assertEquals(6, results.size)
        assertEquals(1, refreshCalls.get())
    }

    /** Exceptions that escape onto a thread of their own (an Android app would crash here). */
    private fun <T> collectingUncaught(block: () -> T): Pair<Result<T>, List<Throwable>> {
        val uncaught = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            val result = runCatching(block)
            Thread.sleep(400) // let any worker thread die loudly
            return result to uncaught.toList()
        } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
    }

    @Test fun unreachablePiWithExpiredTokenIsAnErrorNotACrash() {
        seed("stale-token", expiresIn = -5_000) // expired: the interceptor must refresh first
        server.close()                          // the Pi is now unreachable
        val (result, uncaught) = collectingUncaught { runBlocking { repos.system.snapshot() } }
        val err = result.exceptionOrNull()
        assertTrue("expected a network ApiException, got $err", err is ApiException && err.isNetwork)
        assertTrue("must not crash the app: $uncaught", uncaught.isEmpty())
        assertNotNull("tokens stay stored", store.value)
    }

    @Test fun agentErrorDuringRefreshIsAnErrorNotACrash() {
        seed("stale-token", expiresIn = -5_000)
        refreshStatus = 502 // Tailscale Serve answers 502 while the agent is down
        val (result, uncaught) = collectingUncaught { runBlocking { repos.system.snapshot() } }
        assertTrue("expected ApiException, got ${result.exceptionOrNull()}", result.exceptionOrNull() is ApiException)
        assertTrue("must not crash the app: $uncaught", uncaught.isEmpty())
    }

    @Test fun failedRefreshNeverSignsTheUserOut() = runBlocking {
        seed("stale-token")
        refreshStatus = 401
        val err = runCatching { repos.system.snapshot() }.exceptionOrNull()
        assertTrue(err is ApiException && err.status == 401)
        assertNotNull("tokens stay stored", store.value)
        assertNotNull(sessions.session.value)
        assertTrue(sessions.reauthNeeded.value!!.contains("Pair again"))
        assertEquals(1, refreshCalls.get())
        runCatching { repos.system.snapshot() } // inside the back-off window: no second refresh request
        assertEquals(1, refreshCalls.get())
    }

    @Test fun errorEnvelopesBecomeApiExceptions() = runBlocking {
        seed()
        val e = runCatching { repos.docker.containers() }.exceptionOrNull() as ApiException
        assertEquals(503, e.status)
        assertEquals("UNAVAILABLE", e.code)
        assertEquals("Docker is not reachable (ENOENT)", e.message)
        assertNotNull(e.requestId)
    }

    @Test fun networkFailureIsReported() = runBlocking {
        seed()
        server.close()
        val e = runCatching { repos.system.history(0, 1) }.exceptionOrNull() as ApiException
        assertTrue(e.isNetwork)
    }

    @Test fun requestsCarryRequestIdAndBearer() = runBlocking {
        seed("access-2")
        repos.system.snapshot()
        val r = server.takeRequest()
        assertEquals("Bearer access-2", r.headers["Authorization"])
        assertTrue(r.headers["X-Request-Id"]!!.length >= 8)
    }

    @Test fun reachabilityCheckNeedsNoAuth() = runBlocking {
        assertEquals("ok", repos.session.checkReachable(base).status)
        assertNull(server.takeRequest().headers["Authorization"])
    }

    @Test fun urlNormalization() {
        assertEquals("https://pi.tail1234.ts.net:7443", RemoteRepositories.normalize("pi.tail1234.ts.net:7443/"))
        assertEquals("https://pi.tail1234.ts.net:7443", RemoteRepositories.normalize("https://pi.tail1234.ts.net:7443/api/v1"))
        assertEquals("http://10.0.2.2:7310", RemoteRepositories.normalize("http://10.0.2.2:7310"))
        val e = runCatching { RemoteRepositories.normalize("http://192.168.1.20:7310") }.exceptionOrNull() as ApiException
        assertEquals("INSECURE_URL", e.code)
    }

    @Test fun unwrapMapsOkFalse() = runBlocking {
        val e = runCatching {
            unwrap<JsonObject> { ai.pipilot.data.remote.Envelope(ok = false, error = ai.pipilot.data.remote.ErrorBody("AI_STOPPED", "AI emergency stop is active")) }
        }.exceptionOrNull() as ApiException
        assertEquals("AI_STOPPED", e.code)
    }
}
