package ai.pipilot.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// ---------------- GitHub quick deploy + quick tunnels ----------------

/** Whether a GitHub token is stored on the Pi. The token itself is write-only and never returned. */
@Serializable
data class GithubStatus(val connected: Boolean = false, val login: String? = null, val error: String? = null)

@Serializable
data class GithubRepo(
    val fullName: String,
    val private: Boolean = false,
    val description: String? = null,
    val defaultBranch: String = "main",
    val pushedAt: String? = null,
    val language: String? = null,
)

/** A Cloudflare quick tunnel: anonymous, public, random URL that changes each time it starts. */
@Serializable
data class Tunnel(
    val id: String,
    val projectId: String,
    val url: String? = null,
    val status: String,
    val error: String? = null,
    val startedAt: Long = 0,
    val stoppedAt: Long? = null,
) {
    val isLive: Boolean get() = status == "active" && url != null
    val isStarting: Boolean get() = status == "starting"
}

@Serializable
data class Project(
    val id: String,
    val repo: String,
    val ref: String,
    val sha: String,
    val kind: String,
    val state: String,
    val port: Int? = null,
    val wantTunnel: Boolean = true,
    val error: String? = null,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val startedAt: Long? = null,
    val plan: JsonObject? = null,
    val tunnel: Tunnel? = null,
    val lastTunnel: Tunnel? = null,
) {
    val shortSha: String get() = sha.take(7)
    val isRunning: Boolean get() = state == "RUNNING"
    val isBusy: Boolean get() = state == "DEPLOYING"
    val needsApproval: Boolean get() = state == "PLANNED"
}

@Serializable
data class ProjectPlanResult(val project: Project, val approvalId: String, val planHash: String)
