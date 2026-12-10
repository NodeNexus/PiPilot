package ai.pipilot.domain.model

import kotlinx.serialization.Serializable

/** What the agent reports at GET /network/lan. */
@Serializable
data class LanInfo(
    val enabled: Boolean = false,
    val listening: Boolean = false,
    val error: String? = null,
    val urls: List<String> = emptyList(),
    val fingerprint: String? = null,
)

/** [urls] empty means same-network access is not set up; [via] is the LAN address in use right now. */
data class LanAccess(val urls: List<String> = emptyList(), val via: String? = null)
