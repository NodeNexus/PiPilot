package ai.pipilot.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// ---------------- Auth ----------------

@Serializable
data class DeviceInfo(val id: String, val name: String, val role: String, val capabilities: List<String> = emptyList())

@Serializable
data class TokenBundle(
    val device: DeviceInfo? = null,
    val accessToken: String,
    val accessTokenExpiresIn: Long,
    val refreshToken: String,
    val refreshTokenExpiresAt: Long,
)

@Serializable
data class Me(val deviceId: String, val deviceName: String? = null, val role: String, val capabilities: List<String> = emptyList(), val sessionId: String? = null) {
    fun can(cap: String) = cap in capabilities
}

@Serializable
data class SessionInfo(
    val id: String,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("expires_at") val expiresAt: Long = 0,
    val ip: String? = null,
    @SerialName("user_agent") val userAgent: String? = null,
)

@Serializable
data class PairedDevice(
    val id: String,
    val name: String,
    val platform: String? = null,
    val role: String,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("last_seen_at") val lastSeenAt: Long? = null,
    @SerialName("revoked_at") val revokedAt: Long? = null,
)

@Serializable
data class PairingCode(val code: String, val role: String, val expiresAt: Long)

@Serializable
data class DeviceKeyStatus(val registered: Boolean = false, val signatureRequired: Boolean = true)

// ---------------- Services ----------------

/** Union of systemd / PM2 / Docker status fields; absent ones stay null. */
@Serializable
data class ServiceStatus(
    val unit: String? = null,
    val description: String? = null,
    val activeState: String? = null,
    val subState: String? = null,
    val enabled: String? = null,
    val mainPid: Int? = null,
    val since: String? = null,
    val restarts: Int? = null,
    val result: String? = null,
    val memoryBytes: Long? = null,
    val cpuNsec: Long? = null,
    val unexpectedExit: Boolean? = null,
    // pm2
    val name: String? = null,
    val status: String? = null,
    val pid: Int? = null,
    val cpuPercent: Double? = null,
    val uptimeSince: Long? = null,
    // docker (inspect)
    val state: JsonObject? = null,
    val restartCount: Int? = null,
    val image: String? = null,
) {
    /** Normalised state across service kinds: running | stopped | failed | other. */
    val normalized: String
        get() = when {
            activeState == "active" || status == "online" || dockerStatus == "running" -> "running"
            activeState == "failed" || status == "errored" -> "failed"
            activeState == "inactive" || status == "stopped" || dockerStatus == "exited" || dockerStatus == "created" -> "stopped"
            else -> activeState ?: status ?: dockerStatus ?: "unknown"
        }
    val dockerStatus: String? get() = (state?.get("Status") as? kotlinx.serialization.json.JsonPrimitive)?.content
}

@Serializable
data class ServiceEntry(
    val id: String,
    val kind: String,
    val ref: String,
    val displayName: String? = null,
    val owner: String = "external",
    val protected: Boolean = true,
    val permissions: List<String> = emptyList(),
    val notes: String? = null,
    val status: ServiceStatus? = null,
    val statusError: String? = null,
) {
    val title: String get() = displayName ?: ref
}

@Serializable
data class DiscoveredService(
    val ref: String,
    val registered: Boolean = false,
    val registryId: String? = null,
    val unit: String? = null,
    val name: String? = null,
    val active: String? = null,
    val sub: String? = null,
    val status: String? = null,
    val description: String? = null,
    val image: String? = null,
    val state: String? = null,
)

@Serializable
data class LogLine(val ts: Long? = null, val level: String = "info", val source: String? = null, val message: String)

@Serializable
data class LogSource(val source: String, val description: String, val refs: List<String> = emptyList())

// ---------------- Docker ----------------

@Serializable
data class PortMapping(val ip: String? = null, val privatePort: Int, val publicPort: Int? = null, val type: String = "tcp")

@Serializable
data class ContainerSummary(
    val id: String,
    val shortId: String? = null,
    val name: String,
    val image: String,
    val state: String,
    val status: String? = null,
    val created: Long? = null,
    val ports: List<PortMapping> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
    val registered: Boolean = false,
    val protected: Boolean = true,
    val permissions: List<String> = emptyList(),
) {
    val managedByPipilot: Boolean get() = labels["ai.pipilot.managed"] == "true"
}

@Serializable
data class MountInfo(val type: String? = null, val source: String? = null, val destination: String? = null, val rw: Boolean? = null, val name: String? = null)

@Serializable
data class ContainerResources(val memory: Long = 0, val nanoCpus: Long = 0, val cpuShares: Long = 0)

@Serializable
data class ContainerDetail(
    val id: String,
    val name: String,
    val image: String? = null,
    val created: String? = null,
    val state: JsonObject? = null,
    val restartCount: Int? = null,
    val restartPolicy: JsonObject? = null,
    val mounts: List<MountInfo> = emptyList(),
    val networks: List<String> = emptyList(),
    val resources: ContainerResources? = null,
    val labels: Map<String, String> = emptyMap(),
    val envVarCount: Int = 0,
    val registered: Boolean = false,
    val protected: Boolean = true,
    val permissions: List<String> = emptyList(),
)

@Serializable
data class ContainerStats(
    val cpuPercent: Double? = null,
    val memoryBytes: Long? = null,
    val memoryLimitBytes: Long? = null,
    val netRxBytes: Long? = null,
    val netTxBytes: Long? = null,
    val pids: Int? = null,
)

@Serializable
data class DockerInfo(
    val version: String? = null,
    val apiVersion: String? = null,
    val arch: String? = null,
    val containers: Int = 0,
    val running: Int = 0,
    val images: Int = 0,
    val memTotal: Long? = null,
    val ncpu: Int? = null,
    val storageDriver: String? = null,
)

@Serializable
data class DockerImage(val id: String, val tags: List<String> = emptyList(), val size: Long = 0, val created: Long = 0)

@Serializable
data class DockerVolume(val name: String, val driver: String? = null, val mountpoint: String? = null, val createdAt: String? = null)

// ---------------- Alerts / audit / jobs ----------------

@Serializable
data class AlertItem(
    val id: String,
    @SerialName("rule_id") val ruleId: String? = null,
    val kind: String,
    val severity: String,
    val message: String,
    @SerialName("started_at") val startedAt: Long,
    @SerialName("resolved_at") val resolvedAt: Long? = null,
    @SerialName("acknowledged_at") val acknowledgedAt: Long? = null,
)

@Serializable
data class AlertRule(
    val id: String,
    val metric: String,
    val comparator: String,
    val threshold: Double,
    @SerialName("duration_sec") val durationSec: Int,
    val severity: String,
    val enabled: Int,
)

@Serializable
data class AuditEntry(
    val id: Long,
    val ts: Long,
    @SerialName("actor_type") val actorType: String,
    @SerialName("actor_id") val actorId: String? = null,
    val action: String,
    val resource: String? = null,
    val outcome: String,
    val detail: String? = null,
    val ip: String? = null,
)

@Serializable
data class Job(
    val id: String,
    val kind: String,
    val status: String,
    val payload: JsonObject? = null,
    val result: JsonObject? = null,
    val error: String? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("finished_at") val finishedAt: Long? = null,
) {
    val done: Boolean get() = status in setOf("succeeded", "failed", "cancelled", "interrupted")
}

// ---------------- Files ----------------

@Serializable
data class FileRoot(val name: String, val mode: String, val path: String)

@Serializable
data class FileEntry(val name: String, val path: String, val type: String, val size: Long = 0, val mode: String? = null, val mtime: Double = 0.0) {
    val isDir: Boolean get() = type == "dir"
}

@Serializable
data class DirListing(val root: String, val path: String, val entries: List<FileEntry> = emptyList())

@Serializable
data class FileContent(val path: String, val size: Long, val mtime: Double = 0.0, val sha256: String, val encoding: String, val content: String)

// ---------------- Settings ----------------

@Serializable
data class SettingEntry(val value: kotlinx.serialization.json.JsonElement, val default: kotlinx.serialization.json.JsonElement? = null, val description: String? = null)

@Serializable
data class SecretState(val configured: Boolean = false)

@Serializable
data class SettingsSecrets(val llmApiKey: SecretState = SecretState(), val llmKeys: Map<String, SecretState> = emptyMap())

@Serializable
data class SettingsBundle(val settings: Map<String, SettingEntry> = emptyMap(), val secrets: SettingsSecrets = SettingsSecrets())

@Serializable
data class ProviderConfig(val kind: String = "openai-compatible", val baseUrl: String, val model: String, val temperature: Double = 0.2, val maxSteps: Int = 8)
