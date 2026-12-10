package ai.pipilot.data.repo

import ai.pipilot.data.local.CacheDao
import ai.pipilot.data.local.CachedSnapshot
import ai.pipilot.data.remote.*
import ai.pipilot.domain.model.*
import ai.pipilot.domain.repository.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID

/**
 * All repositories, backed by the agent REST API + WebSocket.
 * [signer] is set by the app once an Activity can show the biometric prompt.
 */
class RemoteRepositories(
    private val sessions: SessionManager,
    private val provider: ApiProvider,
    override val realtime: RealtimeClient,
    private val cache: CacheDao?,
    private val bareClient: OkHttpClient,
    var signer: ApprovalSigner? = null,
    private val lanRouter: LanRouter? = null,
) : Repositories {
    private val api get() = provider.api()
    private fun key() = UUID.randomUUID().toString()

    // ---------------- Session ----------------
    override val session = object : SessionRepository {
        override val server: StateFlow<ServerConfig?> = sessions.session
            .map { s -> s?.let { ServerConfig(it.baseUrl, it.deviceId, it.deviceName, it.role) } }
            .stateIn(kotlinx.coroutines.CoroutineScope(Dispatchers.Default), SharingStarted.Eagerly, null)
        override val sessionEnded: Flow<String> = sessions.sessionEnded

        override suspend fun checkReachable(baseUrl: String): Health = unwrap { provider.api(normalize(baseUrl)).health() }

        override suspend fun pair(baseUrl: String, code: String, deviceName: String): DeviceInfo {
            val url = normalize(baseUrl)
            val bundle = unwrap { provider.api(url).pair(PairRequest(code.trim().uppercase(), deviceName.trim())) }
            sessions.adopt(url, bundle)
            realtime.start()
            return bundle.device ?: DeviceInfo("", deviceName, "viewer")
        }

        override suspend fun me(): Me = unwrap { api.me() }

        override val lan: StateFlow<LanAccess> = combine(sessions.session, lanRouter?.via ?: MutableStateFlow(null)) { s, via -> LanAccess(s?.lanUrls.orEmpty(), via) }
            .stateIn(kotlinx.coroutines.CoroutineScope(Dispatchers.Default), SharingStarted.Eagerly, LanAccess())

        override suspend fun refreshLan() {
            val info = unwrap { api.lanInfo() }
            val pin = info.fingerprint?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            when {
                !info.enabled -> sessions.setLan(emptyList(), null)
                info.listening && pin != null && info.urls.isNotEmpty() -> sessions.setLan(info.urls.filter { it.startsWith("https://") }, pin)
                // Enabled but momentarily without an address: keep what we already know.
            }
        }

        override suspend fun logout() {
            runCatching { unwrap { api.logout() } }
            forget()
        }

        override suspend fun forget() {
            realtime.stop()
            sessions.clear(null)
            cache?.clearAlerts()
        }
    }

    // ---------------- System ----------------
    override val system = object : SystemRepository {
        override suspend fun snapshot(): Snapshot {
            val s = try { unwrap { api.snapshot() } } catch (e: ApiException) {
                if (e.isNetwork) cachedSnapshot()?.let { return it }
                throw e
            }
            cache?.putSnapshot(CachedSnapshot(json = PiJson.encodeToString(Snapshot.serializer(), s), ts = s.ts))
            return s
        }
        override suspend fun history(fromMs: Long, toMs: Long) = unwrap { api.history(fromMs, toMs) }
        override suspend fun processes(sort: String, limit: Int) = unwrap { api.processes(sort, limit) }
        override suspend fun network() = unwrap { api.network() }
        override fun liveSnapshots(): Flow<Snapshot> = realtime.events("system.metrics")
            .mapNotNull { ev -> runCatching { PiJson.decodeFromJsonElement(Snapshot.serializer(), ev.data) }.getOrNull() }
    }

    private suspend fun cachedSnapshot(): Snapshot? =
        cache?.snapshot()?.let { runCatching { PiJson.decodeFromString(Snapshot.serializer(), it.json) }.getOrNull() }

    // ---------------- Services ----------------
    override val services = object : ServiceRepository {
        override suspend fun list() = unwrap { api.services() }
        override suspend fun get(id: String) = unwrap { api.service(id) }
        override suspend fun action(id: String, action: String) = unwrap { api.serviceAction(id, ActionRequest(action), key()) }
        override suspend fun logs(id: String, lines: Int) = unwrap { api.serviceLogs(id, lines) }
        override suspend fun discover(kind: String) = unwrap { api.discover(kind) }
        override suspend fun register(kind: String, ref: String, owner: String, permissions: List<String>, protected: Boolean) =
            unwrap { api.register(RegisterServiceRequest(kind, ref, owner, permissions, protected)) }
        override suspend fun unregister(id: String) { unwrap { api.unregister(id) } }
    }

    // ---------------- Docker ----------------
    override val docker = object : DockerRepository {
        override suspend fun info() = unwrap { api.dockerInfo() }
        override suspend fun containers() = unwrap { api.containers() }
        override suspend fun container(ref: String) = unwrap { api.container(ref) }
        override suspend fun stats(ref: String) = unwrap { api.containerStats(ref) }
        override suspend fun logs(ref: String, lines: Int) = unwrap { api.containerLogs(ref, lines) }
        override suspend fun action(ref: String, action: String) { unwrap { api.containerAction(ref, ActionRequest(action)) } }
        override suspend fun images() = unwrap { api.images() }
        override suspend fun volumes() = unwrap { api.volumes() }
    }

    // ---------------- Logs ----------------
    override val logs = object : LogRepository {
        override suspend fun sources() = unwrap { api.logSources() }
        override suspend fun query(source: String, ref: String?, lines: Int, level: String?, q: String?) =
            unwrap { api.logs(source, ref, lines, level, q?.takeIf { it.isNotBlank() }) }

        override fun follow(source: String, ref: String?): Flow<LogLine> = channelFlow {
            val id = "f-" + UUID.randomUUID().toString().take(12)
            realtime.state.first { it == ConnectionState.CONNECTED }
            val job = launchCollect(id)
            realtime.send(buildJsonObject { put("op", "logs.follow"); put("id", id); put("source", source); ref?.let { put("ref", it) } })
            awaitClose {
                job.cancel()
                realtime.send(buildJsonObject { put("op", "logs.stop"); put("id", id) })
            }
        }.buffer(512)

        private fun ProducerScope<LogLine>.launchCollect(id: String) = launch {
            realtime.frames.collect { f ->
                val stream = f["stream"]?.jsonPrimitive?.contentOrNull
                if (stream == id) {
                    f["data"]?.let { d -> runCatching { PiJson.decodeFromJsonElement(LogLine.serializer(), d) }.getOrNull()?.let { send(it) } }
                } else if (f["op"]?.jsonPrimitive?.contentOrNull == "error") {
                    send(LogLine(System.currentTimeMillis(), "error", "pipilot", f["message"]?.jsonPrimitive?.contentOrNull ?: "Log stream error"))
                }
            }
        }
    }

    // ---------------- Files ----------------
    override val files = object : FileRepository {
        override suspend fun roots() = unwrap { api.fileRoots() }
        override suspend fun list(root: String, path: String) = unwrap { api.listDir(root, path) }
        override suspend fun read(root: String, path: String) = unwrap { api.readFile(root, path) }
        override suspend fun write(root: String, path: String, content: String, expectedSha256: String?) =
            unwrap { api.writeFile(WriteFileRequest(root, path, content, expectedSha256 = expectedSha256)) }
        override suspend fun mkdir(root: String, path: String) = unwrap { api.mkdir(LocationRequest(root, path)) }
        override suspend fun rename(root: String, from: String, to: String) = unwrap { api.rename(RenameRequest(root, from, to)) }
        override suspend fun delete(root: String, path: String, confirmName: String) { unwrap { api.deleteFile(DeleteFileRequest(root, path, confirmName)) } }
        override suspend fun upload(root: String, path: String, bytes: ByteArray, overwrite: Boolean) =
            unwrap { api.upload(root, path, overwrite, bytes.toRequestBody("application/octet-stream".toMediaType())) }
        override suspend fun download(root: String, path: String): ByteArray = withContext(Dispatchers.IO) {
            try { api.download(root, path).use { it.bytes() } } catch (e: retrofit2.HttpException) {
                throw parseHttpError(e.code(), e.response()?.errorBody()?.string())
            } catch (e: java.io.IOException) { throw ApiException.network(e) }
        }
    }

    // ---------------- Deployments ----------------
    override val deployments = object : DeploymentRepository {
        override suspend fun templates() = unwrap { api.templates() }
        override suspend fun list() = unwrap { api.deployments() }
        override suspend fun get(id: String) = unwrap { api.deployment(id) }
        override suspend fun events(id: String, afterSeq: Int) = unwrap { api.deploymentEvents(id, afterSeq) }
        override suspend fun plan(template: String, engine: String, params: JsonObject) = unwrap { api.plan(PlanRequest(template, engine, params), key()) }
        override suspend fun cancel(id: String) = unwrap { api.cancelDeployment(id) }
        override suspend fun requestRollback(id: String) = unwrap { api.requestRollback(id) }
        override suspend fun checkVersion(template: String, version: String, image: String?) = unwrap { api.versionCheck(template, version, image) }
        override fun progress() = realtime.events("deployments.progress")
    }

    // ---------------- Approvals ----------------
    override val approvals = object : ApprovalRepository {
        override suspend fun list(status: String?) = unwrap { api.approvals(status) }
        override suspend fun get(id: String) = unwrap { api.approval(id) }

        override suspend fun decide(approval: Approval, approve: Boolean, reason: String?): ApprovalOutcome {
            val decision = if (approve) "approve" else "reject"
            val keyStatus = deviceKeyStatus()
            val signature = if (keyStatus.signatureRequired) {
                val s = signer ?: throw ApiException(0, "NO_SIGNER", "Biometric approval is not available right now")
                if (!keyStatus.registered) registerDeviceKey()
                val payload = (if (approve) approval.signing?.approve else approval.signing?.reject)
                    ?: "pipilot-approval:v1:${approval.id}:${approval.planHash}:$decision"
                s.sign(payload, if (approve) "Approve: ${approval.title}" else "Reject: ${approval.title}")
            } else null
            return unwrap { api.decide(approval.id, DecisionRequest(decision, approval.planHash, signature, reason)) }
        }

        override suspend fun deviceKeyStatus() = unwrap { api.deviceKey() }
        override suspend fun registerDeviceKey() {
            val s = signer ?: throw ApiException(0, "NO_SIGNER", "Biometric approval is not available right now")
            unwrap { api.registerDeviceKey(DeviceKeyRequest(s.publicKeySpkiBase64())) }
        }
        override fun changes() = realtime.events("approvals")
    }

    // ---------------- Backups / jobs ----------------
    override val backups = object : BackupRepository {
        override suspend fun list() = unwrap { api.backups() }
        override suspend fun create(kind: String, deploymentId: String?, label: String?) = unwrap { api.createBackup(BackupRequest(kind, deploymentId, label), key()) }
        override suspend fun verify(id: String) = unwrap { api.verifyBackup(id) }
        override suspend fun restorePlan(id: String) = unwrap { api.restorePlan(id) }
        override suspend fun requestRestore(id: String) = unwrap { api.requestRestore(id) }
    }

    override val jobs = object : JobRepository {
        override suspend fun get(id: String) = unwrap { api.task(id) }
        override suspend fun list(status: String?) = unwrap { api.tasks(status) }
        override suspend fun cancel(id: String) = unwrap { api.cancelTask(id) }
        override fun updates() = realtime.events("tasks.progress")
    }

    // ---------------- AI ----------------
    override val ai = object : AiRepository {
        override suspend fun status() = unwrap { api.aiStatus() }
        override suspend fun conversations() = unwrap { api.conversations() }
        override suspend fun createConversation(title: String?) = unwrap { api.createConversation(TitleRequest(title)) }
        override suspend fun archive(id: String) { unwrap { api.archiveConversation(id) } }
        override suspend fun messages(conversationId: String, after: Long): MessagePage {
            val (list, meta) = unwrapWithMeta { api.messages(conversationId, after) }
            val active = (meta?.get("activeTask") as? JsonObject)?.let { PiJson.decodeFromJsonElement(ActiveTask.serializer(), it) }
            return MessagePage(list, active)
        }
        override suspend fun send(conversationId: String, content: String, idempotencyKey: String, model: String?) = unwrap { api.sendMessage(conversationId, ContentRequest(content, model), idempotencyKey) }
        override suspend fun models() = unwrap { api.aiModels() }
        override suspend fun task(id: String) = unwrap { api.aiTask(id) }
        override suspend fun cancel(taskId: String) = unwrap { api.cancelAiTask(taskId) }
        override suspend fun retry(taskId: String) = unwrap { api.retryAiTask(taskId) }
        override suspend fun emergencyStop(active: Boolean) { unwrap { api.emergencyStop(ActiveRequest(active)) } }
        override suspend fun tools() = unwrap { api.aiTools() }
        override fun stream() = realtime.events("ai.stream")
    }

    // ---------------- Alerts / security / settings ----------------
    override val alerts = object : AlertRepository {
        override suspend fun alerts(openOnly: Boolean) = unwrap { api.alerts(openOnly) }
        override suspend fun acknowledge(id: String) { unwrap { api.ackAlert(id) } }
        override suspend fun rules() = unwrap { api.rules() }
        override suspend fun updateRule(rule: AlertRule) { unwrap { api.updateRule(rule.id, RuleRequest(rule.threshold, rule.durationSec, rule.severity, rule.enabled == 1)) } }
        override fun live() = realtime.events("system.alerts")
    }

    override val security = object : SecurityRepository {
        override suspend fun sessions() = unwrap { api.sessions() }
        override suspend fun revokeSession(id: String) { unwrap { api.revokeSession(id) } }
        override suspend fun devices() = unwrap { api.devices() }
        override suspend fun revokeDevice(id: String) { unwrap { api.revokeDevice(id) } }
        override suspend fun createPairingCode(role: String) = unwrap { api.pairingCode(RoleRequest(role)) }
        override suspend fun audit(limit: Int, before: Long?) = unwrap { api.audit(limit, before) }
    }

    override val settings = object : SettingsRepository {
        override suspend fun get() = unwrap { api.settings() }
        override suspend fun set(key: String, value: JsonElement) { unwrap { api.setSetting(key, ValueRequest(value)) } }
        override suspend fun setApiKey(value: String) { unwrap { api.setApiKey(SecretRequest(value)) } }
        override suspend fun deleteApiKey() { unwrap { api.deleteApiKey() } }
        override suspend fun setModelKey(id: String, value: String) { unwrap { api.setModelKey(id, SecretRequest(value)) } }
        override suspend fun deleteModelKey(id: String) { unwrap { api.deleteModelKey(id) } }
    }

    // ---------------- GitHub quick deploy + quick tunnels ----------------
    override val projects = object : ProjectRepository {
        override suspend fun githubStatus() = unwrap { api.githubStatus() }
        override suspend fun connectGithub(token: String) = unwrap { api.connectGithub(SecretRequest(token.trim())) }
        override suspend fun disconnectGithub() { unwrap { api.disconnectGithub() } }
        override suspend fun githubRepos() = unwrap { api.githubRepos() }
        override suspend fun list() = unwrap { api.projects() }
        override suspend fun get(id: String) = unwrap { api.project(id) }
        override suspend fun plan(repo: String, ref: String?, tunnel: Boolean) = unwrap { api.planProject(ProjectRequest(repo.trim(), ref?.trim()?.ifBlank { null }, tunnel)) }
        override suspend fun start(id: String) = unwrap { api.startProject(id) }
        override suspend fun stop(id: String) = unwrap { api.stopProject(id) }
        override suspend fun cancelPlan(id: String) = unwrap { api.cancelProject(id) }
        override suspend fun remove(id: String) { unwrap { api.removeProject(id) } }
        override suspend fun openTunnel(id: String) = unwrap { api.openTunnel(id) }
        override suspend fun stopTunnel(id: String) = unwrap { api.stopTunnel(id) }
        override suspend fun logs(id: String) = unwrap { api.projectLogs(id) }.lines
        override fun changes() = merge(realtime.events("projects.update"), realtime.events("tunnels.update"))
    }

    // ---------------- In-app updates ----------------
    override val updates = object : UpdateRepository {
        override suspend fun latest() = unwrap { api.updateChannel() }.latest
        override suspend fun download(dest: java.io.File, onProgress: (Long, Long) -> Unit): String = withContext(Dispatchers.IO) {
            try {
                api.updateApk().use { body ->
                    val total = body.contentLength()
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    var done = 0L
                    dest.parentFile?.mkdirs()
                    body.byteStream().use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var lastReport = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                ensureActive()
                                out.write(buf, 0, n); md.update(buf, 0, n); done += n
                                if (done - lastReport >= 256 * 1024) { onProgress(done, total); lastReport = done }
                            }
                        }
                    }
                    onProgress(done, total)
                    md.digest().joinToString("") { "%02x".format(it) }
                }
            } catch (e: retrofit2.HttpException) {
                dest.delete(); throw parseHttpError(e.code(), e.response()?.errorBody()?.string())
            } catch (e: java.io.IOException) { dest.delete(); throw ApiException.network(e) }
        }
    }

    companion object {
        /** Accepts "pi.tailnet.ts.net:7443" or a full URL; defaults to https. Plain http only for loopback/emulator. */
        fun normalize(input: String): String {
            var s = input.trim().trimEnd('/')
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
            s = s.removeSuffix("/api/v1")
            val host = s.substringAfter("://").substringBefore('/').substringBefore(':')
            if (s.startsWith("http://") && host !in setOf("127.0.0.1", "localhost", "10.0.2.2")) {
                throw ApiException(0, "INSECURE_URL", "Use the HTTPS address from Tailscale Serve (plain HTTP is only allowed for local testing)")
            }
            return s
        }
    }
}
