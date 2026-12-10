package ai.pipilot.data

import ai.pipilot.data.remote.Envelope
import ai.pipilot.data.remote.PiJson
import ai.pipilot.domain.model.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Parses real agent responses (recorded by agent/scripts/export-contract-fixtures.js)
 * into the app's models. A field rename or type change on either side fails here.
 */
class ContractTest {
    private fun <T> parse(name: String, ser: KSerializer<T>): T {
        val text = javaClass.classLoader!!.getResource("contract/$name.json")?.readText() ?: error("missing fixture $name")
        val env = PiJson.decodeFromString(Envelope.serializer(ser), text)
        assertTrue("$name ok", env.ok)
        return env.data!!
    }
    private fun <T> list(name: String, ser: KSerializer<T>) = parse(name, ListSerializer(ser))

    @Test fun auth() {
        val pair = parse("auth_pair", TokenBundle.serializer())
        assertEquals("operator", pair.device!!.role)
        assertEquals(900L, pair.accessTokenExpiresIn)
        assertTrue(pair.refreshToken.contains('.'))
        val me = parse("auth_me", Me.serializer())
        assertTrue(me.can("terminal:use"))
        assertEquals(2, list("auth_devices", PairedDevice.serializer()).size)
        assertNotNull(list("auth_sessions", SessionInfo.serializer()).first().expiresAt)
        assertTrue(parse("device_key", DeviceKeyStatus.serializer()).signatureRequired)
    }

    @Test fun system() {
        val s = parse("system_snapshot", Snapshot.serializer())
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", s.system!!.board)
        assertEquals(4, s.cpu!!.cores)
        assertEquals(8190513152L, s.memory!!.total)
        assertTrue(s.thermal!!.throttling!!.underVoltageOccurred)
        assertEquals("/", s.storage!!.filesystems.first().mountpoint)
        assertTrue(s.network!!.interfaces.any { it.name == "eth0" })
        assertEquals(52.123, s.summary.tempC!!, 0.001)
        parse("system_overview", Snapshot.serializer())
        val p = parse("system_processes", ProcessList.serializer())
        assertEquals(4242, p.processes.first().pid)
        val h = list("system_history", MetricPoint.serializer())
        assertEquals(25.0, h.first().memPct!!, 0.1)
        assertEquals("ok", parse("health", Health.serializer()).status)
    }

    @Test fun servicesLogsAlerts() {
        val svc = list("services", ServiceEntry.serializer())
        val nginx = svc.first { it.ref == "nginx.service" }
        assertTrue(nginx.protected)
        assertEquals("running", nginx.status!!.normalized)
        assertFalse(svc.first { it.ref == "pipilot-mc.service" }.protected)
        assertTrue(list("services_discover", DiscoveredService.serializer()).first().registered)
        assertEquals("started with token=[REDACTED]", list("logs", LogLine.serializer()).first().message)
        assertEquals("critical", list("alerts", AlertItem.serializer()).first().severity)
        assertTrue(list("alert_rules", AlertRule.serializer()).any { it.metric == "swap_used_pct" })
    }

    @Test fun deploymentsAndApprovals() {
        val d = parse("deployment", Deployment.serializer())
        assertEquals("AWAITING_APPROVAL", d.state)
        assertEquals("minecraft-java", d.appKey)
        assertEquals(3, d.plan!!.checks.size)
        assertEquals(listOf("load 3.40 on 4 cores"), d.plan!!.warnings)
        assertEquals(d.planHash, d.plan!!.planHash)
        assertEquals(1, list("deployments", Deployment.serializer()).size)
        val ev = list("deployment_events", DeploymentEvent.serializer())
        assertEquals("CREATED", ev.first().toState)
        val t = list("deploy_templates", DeploymentTemplate.serializer())
        assertEquals(6, t.size)
        assertTrue((t.first { it.key == "minecraft-java" }.params["properties"] as JsonObject).containsKey("acceptEula"))
        val a = parse("approval", Approval.serializer())
        assertEquals("Deploy Minecraft Java Edition server 1.21.4", a.title)
        assertTrue(a.signing!!.approve.endsWith(":${a.planHash}:approve"))
        val out = parse("approval_decision", ApprovalOutcome.serializer())
        assertEquals("rejected", out.approval.status)
    }

    @Test fun backupsJobsAiSettingsAudit() {
        val job = parse("job_accepted", Job.serializer())
        assertEquals("queued", job.status)
        assertTrue(parse("task", Job.serializer()).done)
        val b = list("backups", Backup.serializer()).first()
        assertEquals("database", b.kind)
        assertEquals(1, b.fileCount)
        assertFalse(parse("backup_restore_plan", RestorePlan.serializer()).overwrites)
        val st = parse("ai_status", AiStatus.serializer())
        assertFalse(st.usable)
        assertEquals("Server health", list("ai_conversations", Conversation.serializer()).first().title)
        val msgs = list("ai_messages", ChatMessage.serializer())
        assertEquals(listOf("text", "tool_call", "tool_result", "approval", "text"), msgs.map { it.kind })
        assertTrue(list("ai_tools", AiTool.serializer()).none { it.name.contains("shell") })
        val settings = parse("settings", SettingsBundle.serializer())
        assertFalse(settings.secrets.llmApiKey.configured)
        assertTrue(settings.settings.containsKey("terminal.enabled"))
        assertTrue(list("audit", AuditEntry.serializer()).isNotEmpty())
    }

    @Test fun errorEnvelopes() {
        val text = javaClass.classLoader!!.getResource("contract/docker_unavailable.json")!!.readText()
        val env = PiJson.decodeFromString(Envelope.serializer(JsonObject.serializer()), text)
        assertFalse(env.ok)
        assertEquals("UNAVAILABLE", env.error!!.code)
    }
}
