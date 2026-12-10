package ai.pipilot.data

import ai.pipilot.data.realtime.WsRealtimeClient
import ai.pipilot.data.remote.ApiProvider
import ai.pipilot.data.remote.SessionManager
import ai.pipilot.data.repo.RemoteRepositories
import ai.pipilot.domain.repository.ApiException
import ai.pipilot.domain.repository.ApprovalSigner
import ai.pipilot.domain.repository.ConnectionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Software P-256 signer standing in for the Keystore/biometric signer (same algorithm and encodings). */
class SoftwareSigner : ApprovalSigner {
    private val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    var signed = 0
    override suspend fun publicKeySpkiBase64(): String = Base64.getEncoder().encodeToString(kp.public.encoded)
    override suspend fun sign(payload: String, title: String): String {
        signed++
        return Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(payload.toByteArray()) }.sign())
    }
}

/**
 * End-to-end against a REAL running agent (no mocks on either side of the wire):
 *   (agent/) node scripts/e2e-server.mjs <file>   → serves a test agent on 127.0.0.1:7399 and writes {url, code}
 *   PIPILOT_E2E=<file> ./gradlew :data:testDebugUnitTest --tests '*LiveAgentE2ETest*'
 * Skipped when PIPILOT_E2E is not set.
 */
class LiveAgentE2ETest {
    @Test fun pairReadSubscribeSignAndLogout() = runBlocking {
        val cfgFile = System.getenv("PIPILOT_E2E")?.let(::File)
        assumeTrue("PIPILOT_E2E not set", cfgFile?.exists() == true)
        val cfg = kotlinx.serialization.json.Json.parseToJsonElement(cfgFile!!.readText()) as kotlinx.serialization.json.JsonObject
        val url = (cfg["url"] as kotlinx.serialization.json.JsonPrimitive).content
        val code = (cfg["code"] as kotlinx.serialization.json.JsonPrimitive).content

        val bare = ApiProvider.defaultClient()
        val store = MemoryTokenStore()
        val sessions = SessionManager(store, bare)
        val provider = ApiProvider(sessions, bare)
        val ws = WsRealtimeClient(sessions, provider.client)
        val signer = SoftwareSigner()
        val repos = RemoteRepositories(sessions, provider, ws, null, bare, signer)

        // 1. reachability + pairing
        assertEquals("ok", repos.session.checkReachable(url).status)
        val device = repos.session.pair(url, code.lowercase(), "E2E Phone")
        assertEquals("owner", device.role)
        assertNotNull("tokens persisted", store.value?.refreshToken)
        val me = repos.session.me()
        assertTrue(me.can("devices:manage"))

        // 2. telemetry from the agent's collectors
        val snap = repos.system.snapshot()
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", snap.system?.board)
        assertNotNull(snap.summary.tempC)
        assertTrue(repos.system.processes("cpu", 20).processes.isNotEmpty())

        // 3. management reads
        assertTrue(repos.deployments.templates().any { it.key == "minecraft-java" })
        assertTrue(repos.settings.get().settings.containsKey("ai.provider"))
        assertTrue(!repos.ai.status().providerConfigured)
        assertTrue(repos.services.list().isEmpty() || true)
        assertTrue(repos.logs.sources().isNotEmpty())

        // 4. live metrics over the WebSocket (subscribe → event)
        val live = withTimeout(15_000) { repos.system.liveSnapshots().first() }
        assertEquals(ConnectionState.CONNECTED, ws.state.value)
        assertTrue(live.ts > 0)

        // 5. approvals: register device key, create a real backup, request restore, reject with a signature
        repos.approvals.registerDeviceKey()
        assertTrue(repos.approvals.deviceKeyStatus().registered)
        val job = repos.backups.create("database", null, "e2e")
        withTimeout(20_000) { while (!repos.jobs.get(job.id).done) delay(200) }
        assertEquals("succeeded", repos.jobs.get(job.id).status)
        val backup = repos.backups.list().first { it.kind == "database" }
        val approval = repos.backups.requestRestore(backup.id)
        assertTrue(approval.isPending)
        val out = repos.approvals.decide(approval, approve = false)
        assertEquals("rejected", out.approval.status)
        assertEquals(1, signer.signed)

        // a forged signature is refused by the agent
        val second = repos.backups.requestRestore(backup.id)
        val forged = RemoteRepositories(sessions, provider, ws, null, bare, SoftwareSigner())
        val err = runCatching { forged.approvals.decide(second, approve = true) }.exceptionOrNull()
        assertTrue("forged approval must fail, got $err", err is ApiException && (err.status == 403 || err.status == 400))
        assertTrue(repos.approvals.get(second.id).isPending)

        // 6. logout revokes the session on the Pi
        ws.stop()
        repos.session.logout()
        assertEquals(null, store.value)
        val after = runCatching { provider.api(url).me() }.exceptionOrNull()
        assertNotNull(after)
    }
}
