package ai.pipilot.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ---------------- Deployments ----------------

@Serializable
data class PlanCheck(val name: String, val status: String, val detail: String)

@Serializable
data class ResourceEstimate(val memoryMb: Int = 0, val cpus: Double = 0.0, val diskMb: Int = 0)

@Serializable
data class DeploymentPlan(
    val manifest: JsonObject? = null,
    val planHash: String? = null,
    val checks: List<PlanCheck> = emptyList(),
    val estimate: ResourceEstimate? = null,
    val notes: List<String> = emptyList(),
    val deploymentMethod: String? = null,
    val source: String? = null,
    val filesystemChanges: List<String> = emptyList(),
    val networkExposure: String? = null,
    val backupPlan: String? = null,
    val rollbackPlan: String? = null,
    val conflicts: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** Present when planning failed because the version does not exist. */
    val available: List<String> = emptyList(),
)

@Serializable
data class Deployment(
    val id: String,
    val name: String,
    @SerialName("app_key") val appKey: String,
    val version: String? = null,
    val engine: String,
    val state: String,
    val manifest: JsonObject? = null,
    @SerialName("plan_hash") val planHash: String? = null,
    @SerialName("previous_deployment_id") val previousDeploymentId: String? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
    @SerialName("completed_at") val completedAt: Long? = null,
    val plan: DeploymentPlan? = null,
    val result: JsonObject? = null,
    val error: String? = null,
    @SerialName("job_id") val jobId: String? = null,
    val note: String? = null,
) {
    val isTerminal: Boolean get() = state in TERMINAL_STATES
    val isActive: Boolean get() = state in setOf("INSPECTING", "PLANNING", "VALIDATING", "EXECUTING", "VERIFYING", "ROLLING_BACK")

    companion object {
        val TERMINAL_STATES = setOf("COMPLETED", "CANCELLED", "ROLLED_BACK", "FAILED", "AWAITING_MANUAL_RECOVERY")
        /** Ordered pipeline used for the progress stepper. */
        val PIPELINE = listOf("CREATED", "INSPECTING", "PLANNING", "VALIDATING", "AWAITING_APPROVAL", "EXECUTING", "VERIFYING", "COMPLETED")
    }
}

@Serializable
data class DeploymentEvent(
    val id: Long,
    @SerialName("deployment_id") val deploymentId: String,
    val seq: Int,
    @SerialName("from_state") val fromState: String? = null,
    @SerialName("to_state") val toState: String? = null,
    val message: String? = null,
    val data: JsonElement? = null,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
data class DeploymentTemplate(
    val key: String,
    val name: String,
    val description: String,
    val engines: List<String>,
    val category: String,
    /** JSON Schema (draft 2020-12) of the template parameters. */
    val params: JsonObject,
)

@Serializable
data class VersionCheck(
    val exists: Boolean,
    val version: String? = null,
    val image: String? = null,
    val digest: String? = null,
    val javaMajor: Int? = null,
    val message: String? = null,
    val available: List<String> = emptyList(),
)

// ---------------- Approvals ----------------

@Serializable
data class SigningPayloads(val approve: String, val reject: String)

@Serializable
data class Approval(
    val id: String,
    @SerialName("task_id") val taskId: String? = null,
    @SerialName("deployment_id") val deploymentId: String? = null,
    @SerialName("target_id") val targetId: String? = null,
    val subject: String,
    @SerialName("plan_hash") val planHash: String,
    val status: String,
    @SerialName("requested_at") val requestedAt: Long,
    @SerialName("expires_at") val expiresAt: Long,
    @SerialName("decided_at") val decidedAt: Long? = null,
    @SerialName("decided_by") val decidedBy: String? = null,
    val reason: String? = null,
    val summary: JsonObject? = null,
    @SerialName("requested_by") val requestedBy: String? = null,
    val requiredCapability: String? = null,
    val signing: SigningPayloads? = null,
) {
    val title: String get() = summary?.string("title") ?: subject
    val isPending: Boolean get() = status == "pending"
}

@Serializable
data class ApprovalOutcome(val approval: Approval, val deployment: Deployment? = null, val job: Job? = null, val service: JsonObject? = null)

// ---------------- Backups ----------------

@Serializable
data class Backup(
    val id: String,
    val kind: String,
    val source: String? = null,
    @SerialName("size_bytes") val sizeBytes: Long? = null,
    val sha256: String? = null,
    val status: String,
    val error: String? = null,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("verified_at") val verifiedAt: Long? = null,
    @SerialName("retention_until") val retentionUntil: Long? = null,
    val label: String? = null,
    @SerialName("deployment_id") val deploymentId: String? = null,
    @SerialName("file_count") val fileCount: Int? = null,
    val directory: String? = null,
)

@Serializable
data class RestorePlan(
    val backupId: String,
    val kind: String,
    val manifestSha256: String? = null,
    val fileCount: Int = 0,
    val sizeBytes: Long? = null,
    val target: String,
    val steps: List<String> = emptyList(),
    val overwrites: Boolean = false,
)

// ---------------- AI ----------------

@Serializable
data class ProviderInfo(val kind: String, val baseUrl: String, val model: String)

@Serializable
data class AiStatus(val enabled: Boolean, val emergencyStop: Boolean, val providerConfigured: Boolean, val provider: ProviderInfo? = null) {
    val usable: Boolean get() = enabled && !emergencyStop && providerConfigured
}

/** One selectable model with live availability (never contains key material). `availableTokens` null = unknown. */
@Serializable
data class AiModel(
    val id: String,
    val label: String,
    val model: String,
    val host: String = "",
    val enabled: Boolean = true,
    val usable: Boolean = false,
    val keyConfigured: Boolean = false,
    val availableTokens: Long? = null,
    val unlimited: Boolean = false,
    val remainingRequests: Long? = null,
    val usedToday: Long = 0,
    val dailyTokens: Long? = null,
    val cooldownUntil: Long? = null,
    val lastError: String? = null,
)

@Serializable
data class AiModels(val defaultModel: String = "auto", val models: List<AiModel> = emptyList())

@Serializable
data class Conversation(
    val id: String,
    @SerialName("device_id") val deviceId: String? = null,
    val title: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("last_task_id") val lastTaskId: String? = null,
)

@Serializable
data class ChatMessage(
    val id: String,
    @SerialName("conversation_id") val conversationId: String,
    val role: String,
    val kind: String = "text",
    val content: String? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val metadata: JsonObject? = null,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
data class ToolExecution(
    val id: String,
    @SerialName("tool_name") val toolName: String,
    val status: String,
    val error: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("approval_id") val approvalId: String? = null,
)

@Serializable
data class AiTask(
    val id: String,
    @SerialName("conversation_id") val conversationId: String,
    val status: String,
    val error: String? = null,
    val toolExecutions: List<ToolExecution> = emptyList(),
) {
    val running: Boolean get() = status == "queued" || status == "running"
}

@Serializable
data class AiTool(val name: String, val kind: String, val capability: String, val description: String)

@Serializable
data class ActiveTask(val id: String, val status: String)

/** Envelope for `GET /ai/conversations/{id}/messages`: the list + any task still running. */
data class MessagePage(val messages: List<ChatMessage>, val activeTask: ActiveTask?)

// ---------------- helpers ----------------

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** An APK published on the Pi's in-app update channel (GET /updates/android). */
@kotlinx.serialization.Serializable
data class AppUpdate(
    val appId: String,
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val size: Long,
    val notes: String = "",
    val publishedAt: Long = 0,
)

@kotlinx.serialization.Serializable
data class UpdateChannel(val latest: AppUpdate? = null)
