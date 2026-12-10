package ai.pipilot.data

import ai.pipilot.data.remote.LanEndpoint
import ai.pipilot.data.remote.LanRouter
import ai.pipilot.data.remote.sha256Hex
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** A real TLS server with a freshly generated self-signed certificate, standing in for the Pi's LAN listener. */
class LanRouterTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private lateinit var pin: String

    // A name that cannot resolve: what the Tailscale address looks like with Tailscale off.
    private val primary = "https://pi.invalid:7443"

    @Before fun start() {
        val file = File(tmp.root, "lan.p12")
        val pass = "throwaway"
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val p = ProcessBuilder(keytool, "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1", "-alias", "lan", "-dname", "CN=pipilot", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", pass, "-keypass", pass).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { out }
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, pass.toCharArray()) } }
        pin = store.getCertificate("lan").sha256Hex()
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, pass.toCharArray()) }
        server.useHttps(SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }.socketFactory)
        server.start()
    }

    @After fun stop() { server.close() }

    private fun lanUrl() = "https://127.0.0.1:${server.port}"
    private fun client(router: LanRouter) = router.install(OkHttpClient.Builder()).build()

    @Test fun reachesThePiOverTheLanWhenTheNormalAddressIsUnreachable() {
        server.enqueue(MockResponse.Builder().body("one").build())
        server.enqueue(MockResponse.Builder().body("two").build())
        val router = LanRouter({ LanEndpoint(primary, listOf(lanUrl()), pin) })
        val c = client(router)
        assertEquals("one", c.newCall(Request.Builder().url("$primary/api/v1/health?x=1").build()).execute().use { it.body.string() })
        assertNotNull(router.via.value)
        // A write also works once the LAN route is known, and path and body are preserved.
        c.newCall(Request.Builder().url("$primary/api/v1/thing").post("{}".toRequestBody("application/json".toMediaType())).build()).execute().close()
        assertEquals("/api/v1/health?x=1", server.takeRequest().target)
        assertEquals("/api/v1/thing", server.takeRequest().target)
    }

    @Test fun aDifferentCertificateAtThatAddressGetsNothing() {
        val router = LanRouter({ LanEndpoint(primary, listOf(lanUrl()), "0".repeat(64)) })
        assertThrows(IOException::class.java) { client(router).newCall(Request.Builder().url("$primary/api/v1/health").header("Authorization", "Bearer secret").build()).execute() }
        assertEquals(0, server.requestCount)
        assertNull(router.via.value)
    }

    @Test fun otherHostsAreNeverRedirectedToThePi() {
        val router = LanRouter({ LanEndpoint(primary, listOf(lanUrl()), pin) })
        assertThrows(IOException::class.java) { client(router).newCall(Request.Builder().url("https://other.invalid/api").build()).execute() }
        assertEquals(0, server.requestCount)
    }

    @Test fun withoutAKnownCertificateTheSelfSignedServerIsRejected() {
        val router = LanRouter({ LanEndpoint(primary, emptyList(), null) })
        assertThrows(IOException::class.java) { client(router).newCall(Request.Builder().url("${lanUrl()}/api/v1/health").build()).execute() }
        assertEquals(0, server.requestCount)
    }
}
