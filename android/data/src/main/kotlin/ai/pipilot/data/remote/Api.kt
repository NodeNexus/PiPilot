package ai.pipilot.data.remote

import ai.pipilot.domain.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.http.*

/** Shared JSON configuration: tolerant of new server fields, strict about types. */
val PiJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

@Serializable
data class ErrorBody(val code: String = "ERROR", val message: String = "Request failed", val requestId: String? = null)

@Serializable
data class Envelope<T>(val ok: Boolean, val data: T? = null, val error: ErrorBody? = null, val meta: JsonObject? = null)

@Serializable data class PairRequest(val code: String, val deviceName: String, val platform: String = "android")
@Serializable data class RefreshRequest(val refreshToken: String)
@Serializable data class ActionRequest(val action: String)
@Serializable data class RegisterServiceRequest(val kind: String, val ref: String, val owner: String, val permissions: List<String>, val protected: Boolean)
@Serializable data class PlanRequest(val template: String, val engine: String, val params: JsonObject)
@Serializable data class DecisionRequest(val decision: String, val planHash: String, val signature: String?, val reason: String? = null)
@Serializable data class DeviceKeyRequest(val publicKey: String)
@Serializable data class BackupRequest(val kind: String, val deploymentId: String? = null, val label: String? = null)
@Serializable data class TitleRequest(val title: String? = null)
@Serializable data class ProjectRequest(val repo: String, val ref: String? = null, val tunnel: Boolean = true)
@Serializable data class ProjectLogs(val lines: List<String> = emptyList())
@Serializable data class ContentRequest(val content: String, val model: String? = null)
@Serializable data class ActiveRequest(val active: Boolean)
@Serializable data class ValueRequest(val value: JsonElement)
@Serializable data class SecretRequest(val value: String)
@Serializable data class RoleRequest(val role: String)
@Serializable data class RuleRequest(val threshold: Double, val durationSec: Int, val severity: String, val enabled: Boolean)
@Serializable data class WriteFileRequest(val root: String, val path: String, val content: String, val encoding: String = "utf8", val expectedSha256: String? = null, val createOnly: Boolean = false)
@Serializable data class LocationRequest(val root: String, val path: String)
@Serializable data class RenameRequest(val root: String, val from: String, val to: String)
@Serializable data class DeleteFileRequest(val root: String, val path: String, val confirm: String)
@Serializable data class Flag(val revoked: Boolean? = null, val acknowledged: Boolean? = null, val archived: Boolean? = null, val removed: Boolean? = null, val loggedOut: Boolean? = null, val registered: Boolean? = null, val configured: Boolean? = null)
@Serializable data class KeyValue(val key: String, val value: JsonElement? = null)
@Serializable data class EmergencyResult(val emergencyStop: Boolean, val cancelledTasks: Int = 0)

/** PiPilot Agent REST API v1 (see docs/API.md and docs/openapi.json). */
interface PiPilotApi {
    // auth
    @GET("health") suspend fun health(): Envelope<Health>
    @POST("auth/pair") suspend fun pair(@Body body: PairRequest): Envelope<TokenBundle>
    @POST("auth/refresh") suspend fun refresh(@Body body: RefreshRequest): Envelope<TokenBundle>
    @POST("auth/logout") suspend fun logout(): Envelope<Flag>
    @GET("auth/me") suspend fun me(): Envelope<Me>
    @GET("auth/sessions") suspend fun sessions(): Envelope<List<SessionInfo>>
    @DELETE("auth/sessions/{id}") suspend fun revokeSession(@Path("id") id: String): Envelope<Flag>
    @GET("auth/devices") suspend fun devices(): Envelope<List<PairedDevice>>
    @DELETE("auth/devices/{id}") suspend fun revokeDevice(@Path("id") id: String): Envelope<Flag>
    @POST("auth/pairing-codes") suspend fun pairingCode(@Body body: RoleRequest): Envelope<PairingCode>
    @GET("auth/device-key") suspend fun deviceKey(): Envelope<DeviceKeyStatus>
    @PUT("auth/device-key") suspend fun registerDeviceKey(@Body body: DeviceKeyRequest): Envelope<Flag>

    // system
    @GET("system/snapshot") suspend fun snapshot(): Envelope<Snapshot>
    @GET("system/metrics/history") suspend fun history(@Query("from") from: Long, @Query("to") to: Long, @Query("limit") limit: Int = 1440): Envelope<List<MetricPoint>>
    @GET("system/processes") suspend fun processes(@Query("sort") sort: String, @Query("limit") limit: Int): Envelope<ProcessList>
    @GET("network/overview") suspend fun network(): Envelope<NetworkOverview>

    // services
    @GET("services") suspend fun services(): Envelope<List<ServiceEntry>>
    @GET("services/{id}") suspend fun service(@Path("id") id: String): Envelope<ServiceEntry>
    @POST("services/{id}/actions") suspend fun serviceAction(@Path("id") id: String, @Body body: ActionRequest, @Header("Idempotency-Key") key: String): Envelope<ServiceEntry>
    @GET("services/{id}/logs") suspend fun serviceLogs(@Path("id") id: String, @Query("lines") lines: Int): Envelope<List<LogLine>>
    @GET("services/discover") suspend fun discover(@Query("kind") kind: String): Envelope<List<DiscoveredService>>
    @POST("services/registry") suspend fun register(@Body body: RegisterServiceRequest): Envelope<ServiceEntry>
    @DELETE("services/registry/{id}") suspend fun unregister(@Path("id") id: String): Envelope<Flag>

    // docker
    @GET("docker/info") suspend fun dockerInfo(): Envelope<DockerInfo>
    @GET("docker/containers") suspend fun containers(): Envelope<List<ContainerSummary>>
    @GET("docker/containers/{ref}") suspend fun container(@Path("ref") ref: String): Envelope<ContainerDetail>
    @GET("docker/containers/{ref}/stats") suspend fun containerStats(@Path("ref") ref: String): Envelope<ContainerStats>
    @GET("docker/containers/{ref}/logs") suspend fun containerLogs(@Path("ref") ref: String, @Query("lines") lines: Int): Envelope<List<LogLine>>
    @POST("docker/containers/{ref}/actions") suspend fun containerAction(@Path("ref") ref: String, @Body body: ActionRequest): Envelope<JsonElement>
    @GET("docker/images") suspend fun images(): Envelope<List<DockerImage>>
    @GET("docker/volumes") suspend fun volumes(): Envelope<List<DockerVolume>>

    // logs
    @GET("logs/sources") suspend fun logSources(): Envelope<List<LogSource>>
    @GET("logs") suspend fun logs(@Query("source") source: String, @Query("ref") ref: String?, @Query("lines") lines: Int, @Query("level") level: String?, @Query("q") q: String?): Envelope<List<LogLine>>

    // files
    @GET("files/roots") suspend fun fileRoots(): Envelope<List<FileRoot>>
    @GET("files/list") suspend fun listDir(@Query("root") root: String, @Query("path") path: String): Envelope<DirListing>
    @GET("files/content") suspend fun readFile(@Query("root") root: String, @Query("path") path: String): Envelope<FileContent>
    @PUT("files/content") suspend fun writeFile(@Body body: WriteFileRequest): Envelope<FileEntry>
    @POST("files/mkdir") suspend fun mkdir(@Body body: LocationRequest): Envelope<FileEntry>
    @POST("files/rename") suspend fun rename(@Body body: RenameRequest): Envelope<FileEntry>
    @HTTP(method = "DELETE", path = "files", hasBody = true) suspend fun deleteFile(@Body body: DeleteFileRequest): Envelope<JsonElement>
    @PUT("files/upload") suspend fun upload(@Query("root") root: String, @Query("path") path: String, @Query("overwrite") overwrite: Boolean, @Body body: RequestBody): Envelope<FileEntry>
    @GET("updates/android") suspend fun updateChannel(): Envelope<ai.pipilot.domain.model.UpdateChannel>
    @Streaming @GET("updates/android/apk") suspend fun updateApk(): ResponseBody
    @Streaming @GET("files/download") suspend fun download(@Query("root") root: String, @Query("path") path: String): ResponseBody

    // deployments & approvals
    @GET("deployments/templates") suspend fun templates(): Envelope<List<DeploymentTemplate>>
    @GET("deployments") suspend fun deployments(@Query("limit") limit: Int = 100): Envelope<List<Deployment>>
    @GET("deployments/{id}") suspend fun deployment(@Path("id") id: String): Envelope<Deployment>
    @GET("deployments/{id}/events") suspend fun deploymentEvents(@Path("id") id: String, @Query("afterSeq") afterSeq: Int): Envelope<List<DeploymentEvent>>
    @POST("deployments") suspend fun plan(@Body body: PlanRequest, @Header("Idempotency-Key") key: String): Envelope<Deployment>
    @POST("deployments/{id}/cancel") suspend fun cancelDeployment(@Path("id") id: String): Envelope<Deployment>
    @POST("deployments/{id}/rollback-request") suspend fun requestRollback(@Path("id") id: String): Envelope<Approval>
    @GET("deployments/version-check") suspend fun versionCheck(@Query("template") template: String, @Query("version") version: String, @Query("image") image: String?): Envelope<VersionCheck>
    @GET("approvals") suspend fun approvals(@Query("status") status: String?): Envelope<List<Approval>>
    @GET("approvals/{id}") suspend fun approval(@Path("id") id: String): Envelope<Approval>
    @POST("approvals/{id}/decision") suspend fun decide(@Path("id") id: String, @Body body: DecisionRequest): Envelope<ApprovalOutcome>

    // backups & tasks
    @GET("backups") suspend fun backups(): Envelope<List<Backup>>
    @POST("backups") suspend fun createBackup(@Body body: BackupRequest, @Header("Idempotency-Key") key: String): Envelope<Job>
    @POST("backups/{id}/verify") suspend fun verifyBackup(@Path("id") id: String): Envelope<Job>
    @GET("backups/{id}/restore-plan") suspend fun restorePlan(@Path("id") id: String): Envelope<RestorePlan>
    @POST("backups/{id}/restore-request") suspend fun requestRestore(@Path("id") id: String): Envelope<Approval>
    @GET("tasks") suspend fun tasks(@Query("status") status: String?): Envelope<List<Job>>
    @GET("tasks/{id}") suspend fun task(@Path("id") id: String): Envelope<Job>
    @POST("tasks/{id}/cancel") suspend fun cancelTask(@Path("id") id: String): Envelope<Job>

    // AI
    @GET("ai/status") suspend fun aiStatus(): Envelope<AiStatus>
    @GET("ai/models") suspend fun aiModels(): Envelope<AiModels>
    @GET("ai/tools") suspend fun aiTools(): Envelope<List<AiTool>>
    @GET("ai/conversations") suspend fun conversations(): Envelope<List<Conversation>>
    @POST("ai/conversations") suspend fun createConversation(@Body body: TitleRequest): Envelope<Conversation>
    @DELETE("ai/conversations/{id}") suspend fun archiveConversation(@Path("id") id: String): Envelope<Flag>
    @GET("ai/conversations/{id}/messages") suspend fun messages(@Path("id") id: String, @Query("after") after: Long): Envelope<List<ChatMessage>>
    @POST("ai/conversations/{id}/messages") suspend fun sendMessage(@Path("id") id: String, @Body body: ContentRequest, @Header("Idempotency-Key") key: String): Envelope<AiTask>
    @GET("ai/tasks/{id}") suspend fun aiTask(@Path("id") id: String): Envelope<AiTask>
    @POST("ai/tasks/{id}/cancel") suspend fun cancelAiTask(@Path("id") id: String): Envelope<AiTask>
    @POST("ai/tasks/{id}/retry") suspend fun retryAiTask(@Path("id") id: String): Envelope<AiTask>
    @POST("ai/emergency-stop") suspend fun emergencyStop(@Body body: ActiveRequest): Envelope<EmergencyResult>

    // alerts, audit, settings
    @GET("notifications/alerts") suspend fun alerts(@Query("open") open: Boolean, @Query("limit") limit: Int = 200): Envelope<List<AlertItem>>
    @POST("notifications/alerts/{id}/ack") suspend fun ackAlert(@Path("id") id: String): Envelope<Flag>
    @GET("notifications/rules") suspend fun rules(): Envelope<List<AlertRule>>
    @PUT("notifications/rules/{id}") suspend fun updateRule(@Path("id") id: String, @Body body: RuleRequest): Envelope<AlertRule>
    @GET("audit") suspend fun audit(@Query("limit") limit: Int, @Query("before") before: Long?): Envelope<List<AuditEntry>>
    @GET("settings") suspend fun settings(): Envelope<SettingsBundle>
    @PUT("settings/{key}") suspend fun setSetting(@Path("key") key: String, @Body body: ValueRequest): Envelope<KeyValue>
    @PUT("settings/secrets/llm-api-key") suspend fun setApiKey(@Body body: SecretRequest): Envelope<Flag>
    @DELETE("settings/secrets/llm-api-key") suspend fun deleteApiKey(): Envelope<Flag>
    @GET("network/lan") suspend fun lanInfo(): Envelope<LanInfo>

    // GitHub quick deploy + quick tunnels
    @GET("github/status") suspend fun githubStatus(): Envelope<GithubStatus>
    @PUT("github/token") suspend fun connectGithub(@Body body: SecretRequest): Envelope<GithubStatus>
    @DELETE("github/token") suspend fun disconnectGithub(): Envelope<Flag>
    @GET("github/repos") suspend fun githubRepos(): Envelope<List<GithubRepo>>
    @GET("projects") suspend fun projects(): Envelope<List<Project>>
    @GET("projects/{id}") suspend fun project(@Path("id") id: String): Envelope<Project>
    @GET("projects/{id}/logs") suspend fun projectLogs(@Path("id") id: String): Envelope<ProjectLogs>
    @POST("projects") suspend fun planProject(@Body body: ProjectRequest): Envelope<ProjectPlanResult>
    @POST("projects/{id}/start") suspend fun startProject(@Path("id") id: String): Envelope<Project>
    @POST("projects/{id}/stop") suspend fun stopProject(@Path("id") id: String): Envelope<Project>
    @POST("projects/{id}/cancel") suspend fun cancelProject(@Path("id") id: String): Envelope<Project>
    @DELETE("projects/{id}") suspend fun removeProject(@Path("id") id: String): Envelope<Flag>
    @POST("projects/{id}/tunnel") suspend fun openTunnel(@Path("id") id: String): Envelope<Tunnel>
    @DELETE("tunnels/{id}") suspend fun stopTunnel(@Path("id") id: String): Envelope<Tunnel>
    @PUT("settings/secrets/llm-key/{id}") suspend fun setModelKey(@Path("id") id: String, @Body body: SecretRequest): Envelope<Flag>
    @DELETE("settings/secrets/llm-key/{id}") suspend fun deleteModelKey(@Path("id") id: String): Envelope<Flag>
}
