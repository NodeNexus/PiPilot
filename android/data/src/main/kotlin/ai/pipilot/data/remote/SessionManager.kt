package ai.pipilot.data.remote

import ai.pipilot.data.local.StoredSession
import ai.pipilot.data.local.TokenStore
import ai.pipilot.domain.model.TokenBundle
import ai.pipilot.domain.repository.ApiException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.util.UUID

/**
 * Owns the current session and token refresh.
 *  - access tokens are attached by [authInterceptor] and refreshed proactively shortly before expiry;
 *  - a 401 triggers one single-flight refresh via [authenticator];
 *  - the app NEVER signs itself out: if the Pi refuses a refresh the stored session is kept, requests fail
 *    with 401, and [reauthNeeded] tells the UI to offer "Pair again". Only the user (Settings → Sign out,
 *    or that button) clears tokens. This also means a transient or mistaken 401/403 cannot destroy a good session.
 */
class SessionManager(
    private val store: TokenStore,
    private val bareClient: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _session = MutableStateFlow<StoredSession?>(null)
    val session: StateFlow<StoredSession?> = _session.asStateFlow()
    // replay = 1: the UI may only start collecting after the session already ended.
    private val _ended = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 4)
    val sessionEnded: SharedFlow<String> = _ended.asSharedFlow()
    private val mutex = Mutex()
    private val _reauth = MutableStateFlow<String?>(null)
    /** Non-null when the Pi refused to refresh this session; cleared by a successful refresh or re-pairing. */
    val reauthNeeded: StateFlow<String?> = _reauth.asStateFlow()
    @Volatile private var deniedAt = 0L

    suspend fun load() { _session.value = store.read() }

    suspend fun adopt(baseUrl: String, bundle: TokenBundle) {
        val prev = _session.value
        val device = bundle.device
        val s = StoredSession(
            baseUrl = baseUrl,
            deviceId = device?.id ?: prev?.deviceId ?: "",
            deviceName = device?.name ?: prev?.deviceName ?: "",
            role = device?.role ?: prev?.role ?: "viewer",
            accessToken = bundle.accessToken,
            accessExpiresAt = clock() + bundle.accessTokenExpiresIn * 1000,
            refreshToken = bundle.refreshToken,
            refreshExpiresAt = bundle.refreshTokenExpiresAt,
            // A token refresh keeps what we know about the local network; pairing with another Pi starts clean.
            lanUrls = prev?.takeIf { it.baseUrl == baseUrl }?.lanUrls.orEmpty(),
            lanPin = prev?.takeIf { it.baseUrl == baseUrl }?.lanPin,
        )
        store.write(s)
        _session.value = s
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        _ended.resetReplayCache()
        _reauth.value = null; deniedAt = 0L
    }

    suspend fun setLan(urls: List<String>, pin: String?) = mutex.withLock {
        val s = _session.value ?: return@withLock
        if (s.lanUrls == urls && s.lanPin == pin) return@withLock
        val next = s.copy(lanUrls = urls, lanPin = pin)
        store.write(next)
        _session.value = next
    }

    suspend fun clear(reason: String?) {
        store.write(null)
        _session.value = null
        if (reason != null) _ended.tryEmit(reason)
    }

    /** Returns a valid access token, refreshing if it expires within 60 s. */
    suspend fun accessToken(): String? {
        val s = _session.value ?: return null
        if (s.accessExpiresAt - clock() > 60_000) return s.accessToken
        return refresh(s.accessToken)
    }

    /**
     * Single-flight refresh. [staleToken] is the token the caller saw: if another caller
     * already refreshed, the new token is returned without a second network call.
     */
    suspend fun refresh(staleToken: String?): String? = mutex.withLock {
        val s = _session.value ?: return null
        if (s.accessToken != staleToken && s.accessExpiresAt - clock() > 60_000) return s.accessToken
        // After a refusal, don't hammer the Pi (a replayed token can trip theft detection): try again after 30 s.
        if (deniedAt != 0L && clock() - deniedAt < DENIED_BACKOFF_MS) return null
        val body = PiJson.encodeToString(RefreshRequest.serializer(), RefreshRequest(s.refreshToken))
        val req = Request.Builder()
            .url(s.baseUrl.trimEnd('/') + "/api/v1/auth/refresh")
            .header("X-Request-Id", UUID.randomUUID().toString())
            .post(body.toRequestBody(JSON))
            .build()
        val res = try { bareClient.newCall(req).execute() } catch (e: IOException) { throw ApiException.network(e) }
        res.use {
            val text = it.body.string()
            if (it.code == 401 || it.code == 403) {
                deniedAt = clock()
                _reauth.value = "The Pi did not accept this phone's session (revoked, expired, or signed out there). Pair again to continue."
                return null
            }
            if (!it.isSuccessful) throw ApiException(it.code, "REFRESH_FAILED", "Token refresh failed (HTTP ${it.code})")
            val env = PiJson.decodeFromString(Envelope.serializer(TokenBundle.serializer()), text)
            adopt(s.baseUrl, env.data ?: throw ApiException(it.code, "REFRESH_FAILED", "Empty refresh response"))
        }
        return _session.value?.accessToken
    }

    val authInterceptor = Interceptor { chain ->
        val original = chain.request()
        if (original.url.encodedPath.endsWith("/auth/pair") || original.url.encodedPath.endsWith("/auth/refresh") || original.url.encodedPath.endsWith("/health")) {
            return@Interceptor chain.proceed(original.newBuilder().header("X-Request-Id", UUID.randomUUID().toString()).build())
        }
        // An OkHttp interceptor may throw only IOException: anything else is re-thrown on OkHttp's own thread and kills
        // the app. An unreachable Pi (or a 5xx/garbled reply to the refresh) must surface as a normal network failure.
        val token = try {
            runBlocking { accessToken() }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: "Could not refresh the session", e)
        }
        val b = original.newBuilder().header("X-Request-Id", UUID.randomUUID().toString())
        if (token != null) b.header("Authorization", "Bearer $token")
        chain.proceed(b.build())
    }

    val authenticator = Authenticator { _: Route?, response: Response ->
        if (response.priorResponse != null) return@Authenticator null // already retried once
        val used = response.request.header("Authorization")?.removePrefix("Bearer ")
        val fresh = runCatching { runBlocking { refresh(used) } }.getOrNull() ?: return@Authenticator null
        response.request.newBuilder().header("Authorization", "Bearer $fresh").build()
    }

    companion object { const val DENIED_BACKOFF_MS = 30_000L; val JSON = "application/json".toMediaType() }
}
