package ai.pipilot.domain.repository

import ai.pipilot.domain.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Error returned by the agent (`{ok:false, error:{code,message}}`) or by the transport. */
class ApiException(val status: Int, val code: String, message: String, val requestId: String? = null) : Exception(message) {
    val isAuth: Boolean get() = status == 401
    val isNetwork: Boolean get() = status == 0
    companion object {
        fun network(cause: Throwable) = ApiException(0, "NETWORK", "Cannot reach the Pi: ${cause.message ?: cause::class.simpleName}")
    }
}

const val OUTDATED_AGENT_MESSAGE = "Your Pi is running an older PiPilot agent that does not have this feature yet. Update the agent on the Pi, then try again."

/** A user-presentable message for any failure. */
fun Throwable.userMessage(): String = when (this) {
    // The agent's unknown-URL reply: the Pi runs an older agent than this app.
    is ApiException -> if (status == 404 && message == "Route not found") OUTDATED_AGENT_MESSAGE else message ?: code
    else -> message ?: this::class.simpleName ?: "Unexpected error"
}

// ---------------- Connection / auth ----------------

data class ServerConfig(val baseUrl: String, val deviceId: String?, val deviceName: String?, val role: String?)

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

interface SessionRepository {
    /** Null until paired. */
    val server: StateFlow<ServerConfig?>
    /** Emits when the session ended (revoked / refresh failed): the UI returns to pairing. */
    val sessionEnded: Flow<String>
    suspend fun checkReachable(baseUrl: String): Health
    suspend fun pair(baseUrl: String, code: String, deviceName: String): DeviceInfo
    suspend fun me(): Me
    suspend fun logout()
    /** Wipes tokens locally even when the Pi is unreachable. */
    suspend fun forget()
    /** Same-network access: what the app knows and which route is in use. */
    val lan: StateFlow<ai.pipilot.domain.model.LanAccess>
    /** Asks the Pi for its local-network address and certificate and remembers them. */
    suspend fun refreshLan()
}

// ---------------- Realtime ----------------

data class RealtimeEvent(val topic: String, val seq: Long, val ts: Long, val data: JsonElement)

interface RealtimeClient {
    val state: StateFlow<ConnectionState>
    /** Hot stream of events for one topic. Subscribes on first collector; resumes after reconnects. */
    fun events(topic: String): Flow<RealtimeEvent>
    /** Direct ops (terminal.*): frames whose `op` is not `event`. */
    val frames: Flow<JsonObject>
    fun send(frame: JsonObject): Boolean
    fun start()
    fun stop()
}

// ---------------- Domain repositories ----------------

interface SystemRepository {
    suspend fun snapshot(): Snapshot
    suspend fun history(fromMs: Long, toMs: Long): List<MetricPoint>
    suspend fun processes(sort: String, limit: Int): ProcessList
    suspend fun network(): NetworkOverview
    fun liveSnapshots(): Flow<Snapshot>
}

interface ServiceRepository {
    suspend fun list(): List<ServiceEntry>
    suspend fun get(id: String): ServiceEntry
    suspend fun action(id: String, action: String): ServiceEntry
    suspend fun logs(id: String, lines: Int): List<LogLine>
    suspend fun discover(kind: String): List<DiscoveredService>
    suspend fun register(kind: String, ref: String, owner: String, permissions: List<String>, protected: Boolean): ServiceEntry
    suspend fun unregister(id: String)
}

interface DockerRepository {
    suspend fun info(): DockerInfo
    suspend fun containers(): List<ContainerSummary>
    suspend fun container(ref: String): ContainerDetail
    suspend fun stats(ref: String): ContainerStats
    suspend fun logs(ref: String, lines: Int): List<LogLine>
    suspend fun action(ref: String, action: String)
    suspend fun images(): List<DockerImage>
    suspend fun volumes(): List<DockerVolume>
}

interface LogRepository {
    suspend fun sources(): List<LogSource>
    suspend fun query(source: String, ref: String?, lines: Int, level: String?, q: String?): List<LogLine>
    /** Live follow over the WebSocket (`logs.follow`). */
    fun follow(source: String, ref: String?): Flow<LogLine>
}

interface FileRepository {
    suspend fun roots(): List<FileRoot>
    suspend fun list(root: String, path: String): DirListing
    suspend fun read(root: String, path: String): FileContent
    suspend fun write(root: String, path: String, content: String, expectedSha256: String?): FileEntry
    suspend fun mkdir(root: String, path: String): FileEntry
    suspend fun rename(root: String, from: String, to: String): FileEntry
    suspend fun delete(root: String, path: String, confirmName: String)
    suspend fun upload(root: String, path: String, bytes: ByteArray, overwrite: Boolean): FileEntry
    suspend fun download(root: String, path: String): ByteArray
}

interface DeploymentRepository {
    suspend fun templates(): List<DeploymentTemplate>
    suspend fun list(): List<Deployment>
    suspend fun get(id: String): Deployment
    suspend fun events(id: String, afterSeq: Int = 0): List<DeploymentEvent>
    suspend fun plan(template: String, engine: String, params: JsonObject): Deployment
    suspend fun cancel(id: String): Deployment
    suspend fun requestRollback(id: String): Approval
    suspend fun checkVersion(template: String, version: String, image: String?): VersionCheck
    fun progress(): Flow<RealtimeEvent>
}

interface ApprovalRepository {
    suspend fun list(status: String? = null): List<Approval>
    suspend fun get(id: String): Approval
    /** Signs the exact payload with the biometric-bound device key, then submits the decision. */
    suspend fun decide(approval: Approval, approve: Boolean, reason: String? = null): ApprovalOutcome
    suspend fun deviceKeyStatus(): DeviceKeyStatus
    suspend fun registerDeviceKey()
    fun changes(): Flow<RealtimeEvent>
}

/** Biometric-bound ECDSA P-256 key (Android Keystore). Implemented in :app (needs an Activity). */
interface ApprovalSigner {
    suspend fun publicKeySpkiBase64(): String
    /** Prompts for biometric/device credential; returns base64 DER signature. */
    suspend fun sign(payload: String, title: String): String
}

interface BackupRepository {
    suspend fun list(): List<Backup>
    suspend fun create(kind: String, deploymentId: String?, label: String?): Job
    suspend fun verify(id: String): Job
    suspend fun restorePlan(id: String): RestorePlan
    suspend fun requestRestore(id: String): Approval
}

interface JobRepository {
    suspend fun get(id: String): Job
    suspend fun list(status: String? = null): List<Job>
    suspend fun cancel(id: String): Job
    fun updates(): Flow<RealtimeEvent>
}

interface AiRepository {
    suspend fun status(): AiStatus
    suspend fun conversations(): List<Conversation>
    suspend fun createConversation(title: String? = null): Conversation
    suspend fun archive(id: String)
    suspend fun messages(conversationId: String, after: Long = 0): MessagePage
    /** [model] = a model id, "auto", or null for the Pi's default. */
    suspend fun send(conversationId: String, content: String, idempotencyKey: String, model: String? = null): AiTask
    suspend fun models(): AiModels
    suspend fun task(id: String): AiTask
    suspend fun cancel(taskId: String): AiTask
    suspend fun retry(taskId: String): AiTask
    suspend fun emergencyStop(active: Boolean)
    suspend fun tools(): List<AiTool>
    fun stream(): Flow<RealtimeEvent>
}

interface AlertRepository {
    suspend fun alerts(openOnly: Boolean): List<AlertItem>
    suspend fun acknowledge(id: String)
    suspend fun rules(): List<AlertRule>
    suspend fun updateRule(rule: AlertRule)
    fun live(): Flow<RealtimeEvent>
}

interface SecurityRepository {
    suspend fun sessions(): List<SessionInfo>
    suspend fun revokeSession(id: String)
    suspend fun devices(): List<PairedDevice>
    suspend fun revokeDevice(id: String)
    suspend fun createPairingCode(role: String): PairingCode
    suspend fun audit(limit: Int, before: Long? = null): List<AuditEntry>
}

interface SettingsRepository {
    suspend fun get(): SettingsBundle
    suspend fun set(key: String, value: JsonElement)
    suspend fun setApiKey(value: String)
    suspend fun deleteApiKey()
    suspend fun setModelKey(id: String, value: String)
    suspend fun deleteModelKey(id: String)
}

/** GitHub connection, repository deploys and quick tunnels. */
interface ProjectRepository {
    suspend fun githubStatus(): GithubStatus
    suspend fun connectGithub(token: String): GithubStatus
    suspend fun disconnectGithub()
    suspend fun githubRepos(): List<GithubRepo>
    suspend fun list(): List<Project>
    suspend fun get(id: String): Project
    /** Fetches the exact commit and inspects it; a human must approve the returned approval before anything runs. */
    suspend fun plan(repo: String, ref: String?, tunnel: Boolean): ProjectPlanResult
    suspend fun start(id: String): Project
    suspend fun stop(id: String): Project
    suspend fun cancelPlan(id: String): Project
    suspend fun remove(id: String)
    suspend fun openTunnel(id: String): Tunnel
    suspend fun stopTunnel(id: String): Tunnel
    suspend fun logs(id: String): List<String>
    fun changes(): Flow<RealtimeEvent>
}

/** In-app update channel hosted by the Pi. */
interface UpdateRepository {
    suspend fun latest(): ai.pipilot.domain.model.AppUpdate?
    /** Streams the APK to [dest]; returns the SHA-256 (hex) of the bytes written. */
    suspend fun download(dest: java.io.File, onProgress: (done: Long, total: Long) -> Unit): String
}

/** Bundle handed to feature screens (manual DI). */
interface Repositories {
    val session: SessionRepository
    val realtime: RealtimeClient
    val system: SystemRepository
    val services: ServiceRepository
    val docker: DockerRepository
    val logs: LogRepository
    val files: FileRepository
    val deployments: DeploymentRepository
    val approvals: ApprovalRepository
    val backups: BackupRepository
    val jobs: JobRepository
    val ai: AiRepository
    val alerts: AlertRepository
    val security: SecurityRepository
    val settings: SettingsRepository
    val updates: UpdateRepository
    val projects: ProjectRepository
}
