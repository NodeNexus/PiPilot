package ai.pipilot.data.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/** The paired Pi's normal address plus its same-network addresses and certificate fingerprint. */
data class LanEndpoint(val primaryUrl: String, val lanUrls: List<String>, val pin: String?)

fun Certificate.sha256Hex(): String = MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }

/**
 * Sends each request to the Pi over whichever route works: the paired (Tailscale) address, or directly over the
 * local network. The LAN certificate is self-signed and trusted only when it is exactly the one whose fingerprint
 * the Pi gave us over an already-trusted connection, so another device at the same IP elsewhere gets nothing:
 * the TLS handshake fails before any request or token is sent.
 */
class LanRouter(private val endpoint: () -> LanEndpoint?, private val lanConnectTimeoutMs: Int = 2000) : Interceptor {
    private val _via = MutableStateFlow<String?>(null)
    /** The LAN address that served the latest request, or null when the normal address did. */
    val via: StateFlow<String?> = _via.asStateFlow()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val ep = endpoint()
        val primary = ep?.primaryUrl?.toHttpUrlOrNull()
        if (ep == null || ep.pin == null || primary == null || !request.url.sameOrigin(primary)) return chain.proceed(request)
        val lans = ep.lanUrls.mapNotNull { it.toHttpUrlOrNull() }.filter { it.isHttps }
        if (lans.isEmpty()) return chain.proceed(request)

        val last = _via.value?.toHttpUrlOrNull()
        val ordered = if (last != null && lans.any { it.sameOrigin(last) }) listOf(last) + primary + lans.filterNot { it.sameOrigin(last) } else listOf(primary) + lans
        var failure: IOException? = null
        for (base in ordered) {
            val isLan = !base.sameOrigin(primary)
            val url = request.url.newBuilder().scheme(base.scheme).host(base.host).port(base.port).build()
            val attempt = if (isLan) chain.withConnectTimeout(lanConnectTimeoutMs, TimeUnit.MILLISECONDS) else chain.withConnectTimeout(5, TimeUnit.SECONDS)
            try {
                val response = attempt.proceed(request.newBuilder().url(url).build())
                _via.value = if (isLan) base.toString() else null
                return response
            } catch (e: IOException) {
                failure = e
                if (chain.call().isCanceled() || !mayRetry(request.method, e)) throw e
            }
        }
        _via.value = null
        throw failure ?: IOException("No route to the Pi")
    }

    /** Reads can always be retried elsewhere; anything else only if it provably never reached a server. */
    private fun mayRetry(method: String, e: IOException): Boolean = method == "GET" || method == "HEAD" ||
        e is UnknownHostException || e is ConnectException || e is NoRouteToHostException ||
        e is SSLHandshakeException || e is SSLPeerUnverifiedException ||
        (e is SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true)

    private fun HttpUrl.sameOrigin(o: HttpUrl) = scheme == o.scheme && host == o.host && port == o.port

    /** Adds the route switching and the pinned-certificate trust to a client. */
    fun install(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()
        val trust = PinnedOrSystemTrust(system) { endpoint()?.pin }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val standard: HostnameVerifier = OkHttpClient().hostnameVerifier
        return builder
            .addInterceptor(this)
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { host, session ->
                val pin = endpoint()?.pin
                val leaf = runCatching { session.peerCertificates.firstOrNull() }.getOrNull()
                (pin != null && leaf?.sha256Hex() == pin) || standard.verify(host, session)
            }
    }
}

/** Normal system trust, plus the one exact certificate the Pi told us about. */
internal class PinnedOrSystemTrust(private val system: X509ExtendedTrustManager, private val pin: () -> String?) : X509ExtendedTrustManager() {
    private fun pinned(chain: Array<out X509Certificate>?): Boolean {
        val expected = pin() ?: return false
        return chain?.firstOrNull()?.sha256Hex() == expected
    }
    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) { if (!pinned(chain)) system.checkServerTrusted(chain, authType) }
    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) { if (!pinned(chain)) system.checkServerTrusted(chain, authType, socket) }
    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) { if (!pinned(chain)) system.checkServerTrusted(chain, authType, engine) }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = system.checkClientTrusted(chain, authType)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = system.checkClientTrusted(chain, authType, socket)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = system.checkClientTrusted(chain, authType, engine)
    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
}
