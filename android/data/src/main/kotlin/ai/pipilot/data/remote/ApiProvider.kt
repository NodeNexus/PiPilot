package ai.pipilot.data.remote

import ai.pipilot.domain.repository.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Builds the authenticated HTTP stack for whichever Pi is currently paired.
 * The base URL is the Tailscale Serve HTTPS origin, e.g. https://pi.tailnet.ts.net:7443
 */
class ApiProvider(private val sessions: SessionManager, val baseClient: OkHttpClient) {
    val client: OkHttpClient = baseClient.newBuilder()
        .addInterceptor(sessions.authInterceptor)
        .authenticator(sessions.authenticator)
        .build()

    @Volatile private var cached: Pair<String, PiPilotApi>? = null

    fun api(baseUrl: String? = sessions.session.value?.baseUrl): PiPilotApi {
        val url = baseUrl ?: throw ApiException(401, "NOT_PAIRED", "This phone is not paired with a Pi")
        cached?.let { (u, api) -> if (u == url) return api }
        val api = Retrofit.Builder()
            .baseUrl(url.trimEnd('/') + "/api/v1/")
            .client(client)
            .addConverterFactory(PiJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(PiPilotApi::class.java)
        cached = url to api
        return api
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/** Runs an API call, unwrapping the `{ok,data}` envelope and mapping failures to [ApiException]. */
suspend fun <T> unwrap(block: suspend () -> Envelope<T>): T = unwrapWithMeta(block).first

suspend fun <T> unwrapWithMeta(block: suspend () -> Envelope<T>): Pair<T, JsonObject?> {
    val env = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        throw parseHttpError(e.code(), e.response()?.errorBody()?.string())
    } catch (e: ApiException) {
        throw e
    } catch (e: IOException) {
        // The session interceptor wraps its ApiException in an IOException so OkHttp does not crash the app.
        throw (e.cause as? ApiException) ?: ApiException.network(e)
    } catch (e: kotlinx.serialization.SerializationException) {
        throw ApiException(200, "BAD_RESPONSE", "Unexpected response from the agent: ${e.message?.take(160)}")
    }
    if (!env.ok) {
        val err = env.error ?: ErrorBody()
        throw ApiException(200, err.code, err.message, err.requestId)
    }
    @Suppress("UNCHECKED_CAST")
    return (env.data as T) to env.meta
}

fun parseHttpError(status: Int, body: String?): ApiException {
    val err = runCatching { PiJson.decodeFromString(Envelope.serializer(JsonObject.serializer()), body ?: "").error }.getOrNull()
    val fallback = when (status) {
        401 -> "Not signed in"
        403 -> "Not allowed for this device's role"
        404 -> "Not found"
        409 -> "Conflict"
        423 -> "Locked"
        429 -> "Too many requests; slow down"
        503 -> "Temporarily unavailable"
        else -> "Request failed (HTTP $status)"
    }
    return ApiException(status, err?.code ?: "HTTP_$status", err?.message ?: fallback, err?.requestId)
}
