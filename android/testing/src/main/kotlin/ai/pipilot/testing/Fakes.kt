package ai.pipilot.testing

import ai.pipilot.domain.model.*
import ai.pipilot.domain.repository.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File

/** Sets Dispatchers.Main to a test dispatcher (viewModelScope uses Main). */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(val dispatcher: TestDispatcher = UnconfinedTestDispatcher()) : TestWatcher() {
    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)
    override fun finished(description: Description) = Dispatchers.resetMain()
}

/** Contract fixtures exported from the real agent (`agent/scripts/export-contract-fixtures.js`). */
object Fixtures {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }

    private fun file(name: String): File {
        val rel = "data/src/test/resources/contract/$name.json"
        return generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { File(it, rel) }.firstOrNull { it.exists() } ?: error("fixture $name not found")
    }

    /** The `data` member of the agent's `{ok, data}` envelope. */
    fun data(name: String): JsonElement = json.parseToJsonElement(file(name).readText()).jsonObject["data"]!!
    inline fun <reified T> load(name: String): T = json.decodeFromJsonElement(data(name))
}

/** Realtime fake: tests push events with [emit]; frames sent by the app are recorded in [sent]. */
class FakeRealtime : RealtimeClient {
    override val state = MutableStateFlow(ConnectionState.CONNECTED)
    private val bus = MutableSharedFlow<RealtimeEvent>(extraBufferCapacity = 256)
    val framesFlow = MutableSharedFlow<JsonObject>(extraBufferCapacity = 256)
    val sent = mutableListOf<JsonObject>()
    var seq = 0L
    var acceptSends = true

    suspend fun emit(topic: String, data: JsonElement) = bus.emit(RealtimeEvent(topic, ++seq, System.currentTimeMillis(), data))
    override fun events(topic: String): Flow<RealtimeEvent> = bus.filter { it.topic == topic }
    override val frames: Flow<JsonObject> = framesFlow
    override fun send(frame: JsonObject): Boolean { if (acceptSends) sent += frame; return acceptSends }
    override fun start() {}
    override fun stop() {}
}

/**
 * In-memory [Repositories] for ViewModel tests. Every collection is a public var the test can
 * preset; every mutating call is appended to [calls] so tests can assert on what the UI did.
 */
class FakeRepositories : Repositories {
    val calls = mutableListOf<String>()
    var failWith: Throwable? = null
    private fun call(s: String) { calls += s; failWith?.let { throw it } }

    override val realtime = FakeRealtime()

    var snapshotValue = Snapshot(ts = 1, summary = Summary(cpuPercent = 10.0, memUsedPercent = 20.0, tempC = 45.0))
    var historyValue = emptyList<MetricPoint>()
    var alertsValue = emptyList<AlertItem>()
    var approvalsValue = emptyList<Approval>()
    var deploymentsValue = mutableListOf<Deployment>()
    var templatesValue = emptyList<DeploymentTemplate>()
    var eventsValue = emptyList<DeploymentEvent>()
    var versionCheckValue = VersionCheck(exists = true, version = "1.0.0")
    var conversationsValue = mutableListOf<Conversation>()
    var messagesValue = mutableMapOf<String, MutableList<ChatMessage>>()
    var aiStatusValue = AiStatus(enabled = true, emergencyStop = false, providerConfigured = true)
    var activeTask: ActiveTask? = null
    var processesValue = ProcessList()
    var networkValue = NetworkOverview()
    var servicesValue = emptyList<ServiceEntry>()
    var meValue = Me(deviceId = "dev-1", deviceName = "Pixel", role = "owner", capabilities = listOf("devices:manage", "settings:write"))

    override val session = object : SessionRepository {
        override val server: StateFlow<ServerConfig?> = MutableStateFlow(ServerConfig("https://pi.test:7443", "dev-1", "Pixel", "owner"))
        override val sessionEnded: Flow<String> = emptyFlow()
        override suspend fun checkReachable(baseUrl: String) = Health("ok", "1.0.0")
        override suspend fun pair(baseUrl: String, code: String, deviceName: String): DeviceInfo { call("pair:$code"); return DeviceInfo("dev-1", deviceName, "owner") }
        override suspend fun me() = meValue
        override suspend fun logout() = call("logout")
        override suspend fun forget() = call("forget")
        override val lan: StateFlow<LanAccess> get() = lanValue
        override suspend fun refreshLan() = call("lan:refresh")
    }

    override val system = object : SystemRepository {
        override suspend fun snapshot(): Snapshot { failWith?.let { throw it }; return snapshotValue }
        override suspend fun history(fromMs: Long, toMs: Long): List<MetricPoint> { call("history:$fromMs:$toMs"); return historyValue }
        override suspend fun processes(sort: String, limit: Int): ProcessList { calls += "processes:$sort"; return processesValue }
        override suspend fun network() = networkValue
        override fun liveSnapshots(): Flow<Snapshot> = realtime.events("system.metrics").map { Fixtures.json.decodeFromJsonElement(Snapshot.serializer(), it.data) }
    }

    override val services = object : ServiceRepository {
        override suspend fun list() = servicesValue
        override suspend fun get(id: String) = servicesValue.first { it.id == id }
        override suspend fun action(id: String, action: String): ServiceEntry { call("service:$id:$action"); return servicesValue.first { it.id == id } }
        override suspend fun logs(id: String, lines: Int) = emptyList<LogLine>()
        override suspend fun discover(kind: String): List<DiscoveredService> { call("discover:$kind"); return discoveredValue[kind].orEmpty() }
        override suspend fun register(kind: String, ref: String, owner: String, permissions: List<String>, protected: Boolean): ServiceEntry { call("register:$kind:$ref:$protected"); return ServiceEntry("s-new", kind, ref) }
        override suspend fun unregister(id: String) = call("unregister:$id")
    }

    override val docker = object : DockerRepository {
        override suspend fun info() = DockerInfo()
        override suspend fun containers() = emptyList<ContainerSummary>()
        override suspend fun container(ref: String) = ContainerDetail(ref, ref)
        override suspend fun stats(ref: String) = ContainerStats()
        override suspend fun logs(ref: String, lines: Int) = emptyList<LogLine>()
        override suspend fun action(ref: String, action: String) = call("docker:$ref:$action")
        override suspend fun images() = emptyList<DockerImage>()
        override suspend fun volumes() = emptyList<DockerVolume>()
    }

    var logLines = emptyList<LogLine>()
    val followFlow = MutableSharedFlow<LogLine>(extraBufferCapacity = 64)
    override val logs = object : LogRepository {
        override suspend fun sources() = listOf(LogSource("journal", "systemd journal"))
        override suspend fun query(source: String, ref: String?, lines: Int, level: String?, q: String?): List<LogLine> { calls += "logs:$source:$level:$q"; return logLines }
        override fun follow(source: String, ref: String?): Flow<LogLine> { calls += "follow:$source"; return followFlow }
    }

    override val files = object : FileRepository {
        override suspend fun roots() = listOf(FileRoot("data", "rw", "/srv/data"))
        override suspend fun list(root: String, path: String) = DirListing(root, path)
        override suspend fun read(root: String, path: String) = FileContent(path, 2, 0.0, "abc", "utf8", "hi")
        override suspend fun write(root: String, path: String, content: String, expectedSha256: String?): FileEntry { call("write:$path:$expectedSha256"); return FileEntry(path, path, "file") }
        override suspend fun mkdir(root: String, path: String): FileEntry { call("mkdir:$path"); return FileEntry(path, path, "dir") }
        override suspend fun rename(root: String, from: String, to: String): FileEntry { call("rename:$from:$to"); return FileEntry(to, to, "file") }
        override suspend fun delete(root: String, path: String, confirmName: String) = call("delete:$path:$confirmName")
        override suspend fun upload(root: String, path: String, bytes: ByteArray, overwrite: Boolean): FileEntry { call("upload:$path"); return FileEntry(path, path, "file") }
        override suspend fun download(root: String, path: String) = ByteArray(0)
    }

    override val deployments = object : DeploymentRepository {
        override suspend fun templates() = templatesValue
        override suspend fun list() = deploymentsValue.toList()
        override suspend fun get(id: String) = deploymentsValue.first { it.id == id }
        override suspend fun events(id: String, afterSeq: Int) = eventsValue
        override suspend fun plan(template: String, engine: String, params: JsonObject): Deployment {
            call("plan:$template:$engine:$params")
            val d = Deployment(id = "dep-${deploymentsValue.size + 1}", name = "app", appKey = template, engine = engine, state = "CREATED")
            deploymentsValue += d
            return d
        }
        override suspend fun cancel(id: String): Deployment { call("cancel:$id"); return get(id) }
        override suspend fun requestRollback(id: String): Approval { call("rollback:$id"); return approvalsValue.first() }
        override suspend fun checkVersion(template: String, version: String, image: String?): VersionCheck { call("version:$template:$version"); return versionCheckValue }
        override fun progress() = realtime.events("deployments.progress")
    }

    var signerAvailable = true
    override val approvals = object : ApprovalRepository {
        override suspend fun list(status: String?) = approvalsValue.filter { status == null || it.status == status }
        override suspend fun get(id: String) = approvalsValue.first { it.id == id }
        override suspend fun decide(approval: Approval, approve: Boolean, reason: String?): ApprovalOutcome {
            if (!signerAvailable) throw ApiException(0, "NO_SIGNER", "Biometric approval is not available right now")
            call("decide:${approval.id}:$approve")
            val decided = approval.copy(status = if (approve) "consumed" else "rejected")
            approvalsValue = approvalsValue.map { if (it.id == approval.id) decided else it }
            return ApprovalOutcome(decided)
        }
        override suspend fun deviceKeyStatus() = DeviceKeyStatus(registered = true)
        override suspend fun registerDeviceKey() = call("registerKey")
        override fun changes() = realtime.events("approvals")
    }

    override val backups = object : BackupRepository {
        override suspend fun list() = emptyList<Backup>()
        override suspend fun create(kind: String, deploymentId: String?, label: String?): Job { call("backup:$kind:$deploymentId"); return Job("j1", "backup.create", "queued") }
        override suspend fun verify(id: String): Job { call("verify:$id"); return Job("j2", "backup.verify", "queued") }
        override suspend fun restorePlan(id: String) = RestorePlan(id, "database", target = "/var/lib/pipilot")
        override suspend fun requestRestore(id: String): Approval { call("restore:$id"); return approvalsValue.first() }
    }

    override val jobs = object : JobRepository {
        override suspend fun get(id: String) = Job(id, "x", "succeeded")
        override suspend fun list(status: String?) = emptyList<Job>()
        override suspend fun cancel(id: String) = Job(id, "x", "cancelled")
        override fun updates() = realtime.events("tasks.progress")
    }

    private var taskCounter = 0
    /** Model argument of every send() call, in order (null = default). */
    val sentModels = mutableListOf<String?>()
    var modelsValue = AiModels()
    override val ai = object : AiRepository {
        override suspend fun status() = aiStatusValue
        override suspend fun models() = modelsValue
        override suspend fun conversations() = conversationsValue.toList()
        override suspend fun createConversation(title: String?): Conversation {
            call("createConversation")
            val c = Conversation("c${conversationsValue.size + 1}", "dev-1", title ?: "New conversation", 1, 1)
            conversationsValue += c
            return c
        }
        override suspend fun archive(id: String) { call("archive:$id"); conversationsValue.removeAll { it.id == id } }
        override suspend fun messages(conversationId: String, after: Long) = MessagePage(messagesValue[conversationId].orEmpty().toList(), activeTask)
        override suspend fun send(conversationId: String, content: String, idempotencyKey: String, model: String?): AiTask {
            call("send:$conversationId:$content")
            sentModels += model
            messagesValue.getOrPut(conversationId) { mutableListOf() } += ChatMessage("m${System.nanoTime()}", conversationId, "user", content = content, createdAt = 1)
            val t = AiTask("t${++taskCounter}", conversationId, "queued")
            activeTask = ActiveTask(t.id, "queued")
            return t
        }
        override suspend fun task(id: String) = AiTask(id, "c1", "completed")
        override suspend fun cancel(taskId: String): AiTask { call("cancel:$taskId"); return AiTask(taskId, "c1", "cancelled") }
        override suspend fun retry(taskId: String): AiTask { call("retry:$taskId"); return AiTask("t${++taskCounter}", "c1", "queued") }
        override suspend fun emergencyStop(active: Boolean) = call("estop:$active")
        override suspend fun tools() = emptyList<AiTool>()
        override fun stream() = realtime.events("ai.stream")
    }

    override val alerts = object : AlertRepository {
        override suspend fun alerts(openOnly: Boolean) = alertsValue
        override suspend fun acknowledge(id: String) = call("ack:$id")
        override suspend fun rules() = emptyList<AlertRule>()
        override suspend fun updateRule(rule: AlertRule) = call("rule:${rule.id}:${rule.threshold}")
        override fun live() = realtime.events("system.alerts")
    }

    override val security = object : SecurityRepository {
        override suspend fun sessions() = emptyList<SessionInfo>()
        override suspend fun revokeSession(id: String) = call("revokeSession:$id")
        override suspend fun devices() = emptyList<PairedDevice>()
        override suspend fun revokeDevice(id: String) = call("revokeDevice:$id")
        override suspend fun createPairingCode(role: String): PairingCode { call("code:$role"); return PairingCode("ABCD2345", role, Long.MAX_VALUE) }
        override suspend fun audit(limit: Int, before: Long?) = emptyList<AuditEntry>()
    }

    override val settings = object : SettingsRepository {
        override suspend fun get() = SettingsBundle()
        override suspend fun set(key: String, value: JsonElement) = call("set:$key=$value")
        override suspend fun setApiKey(value: String) = call("apikey:${value.length}")
        override suspend fun deleteApiKey() = call("apikey:delete")
        override suspend fun setModelKey(id: String, value: String) = call("modelkey:$id:${value.length}")
        override suspend fun deleteModelKey(id: String) = call("modelkey:delete:$id")
    }

    var latestUpdate: ai.pipilot.domain.model.AppUpdate? = null
    var discoveredValue = mapOf<String, List<DiscoveredService>>()
    val lanValue = MutableStateFlow(LanAccess())
    var githubValue = GithubStatus(connected = false)
    var githubReposValue = emptyList<GithubRepo>()
    var projectsValue = mutableListOf<Project>()
    var tunnelUrl = "https://quiet-river-demo.trycloudflare.com"
    var planFailWith: Throwable? = null
    override val projects = object : ProjectRepository {
        override suspend fun githubStatus() = githubValue.also { call("github:status") }
        override suspend fun connectGithub(token: String): GithubStatus { call("github:connect"); githubValue = GithubStatus(true, "octo"); return githubValue }
        override suspend fun disconnectGithub() { call("github:disconnect"); githubValue = GithubStatus(false) }
        override suspend fun githubRepos() = githubReposValue.also { call("github:repos") }
        override suspend fun list() = projectsValue.toList()
        override suspend fun get(id: String) = projectsValue.first { it.id == id }
        override suspend fun plan(repo: String, ref: String?, tunnel: Boolean): ProjectPlanResult {
            call("project:plan:$repo:${ref ?: ""}:$tunnel")
            planFailWith?.let { throw it }
            val p = Project(id = "p${projectsValue.size + 1}", repo = repo, ref = ref ?: "main", sha = "a".repeat(40), kind = "static", state = "PLANNED", wantTunnel = tunnel)
            projectsValue += p
            return ProjectPlanResult(p, "approval-${p.id}", "b".repeat(64))
        }
        private fun upd(id: String, f: (Project) -> Project): Project { val i = projectsValue.indexOfFirst { it.id == id }; projectsValue[i] = f(projectsValue[i]); return projectsValue[i] }
        override suspend fun start(id: String) = upd(id) { it.copy(state = "RUNNING") }.also { call("project:start:$id") }
        override suspend fun stop(id: String) = upd(id) { it.copy(state = "STOPPED", tunnel = null) }.also { call("project:stop:$id") }
        override suspend fun cancelPlan(id: String) = upd(id) { it.copy(state = "CANCELLED") }.also { call("project:cancel:$id") }
        override suspend fun remove(id: String) { call("project:remove:$id"); projectsValue.removeAll { it.id == id } }
        override suspend fun openTunnel(id: String): Tunnel {
            call("tunnel:open:$id")
            val t = Tunnel("t-$id", id, tunnelUrl, "active")
            upd(id) { it.copy(tunnel = t) }
            return t
        }
        override suspend fun stopTunnel(id: String): Tunnel {
            call("tunnel:stop:$id")
            val p = projectsValue.first { it.tunnel?.id == id }
            upd(p.id) { it.copy(tunnel = null) }
            return Tunnel(id, p.id, null, "stopped")
        }
        override suspend fun logs(id: String) = listOf("server started")
        override fun changes() = kotlinx.coroutines.flow.merge(realtime.events("projects.update"), realtime.events("tunnels.update"))
    }
    /** Bytes served by [updates].download. */
    var updateBytes: ByteArray = ByteArray(0)
    override val updates = object : UpdateRepository {
        override suspend fun latest() = latestUpdate.also { call("updates:latest") }
        override suspend fun download(dest: java.io.File, onProgress: (Long, Long) -> Unit): String {
            call("updates:download")
            dest.parentFile?.mkdirs(); dest.writeBytes(updateBytes)
            onProgress(updateBytes.size.toLong(), updateBytes.size.toLong())
            return java.security.MessageDigest.getInstance("SHA-256").digest(updateBytes).joinToString("") { "%02x".format(it) }
        }
    }
}
