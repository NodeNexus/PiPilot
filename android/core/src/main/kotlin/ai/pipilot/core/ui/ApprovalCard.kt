package ai.pipilot.core.ui

import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.Approval
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val SUBJECT_LABEL = mapOf(
    "deployment.execute" to "Deployment",
    "deployment.rollback" to "Rollback",
    "backup.restore" to "Restore",
    "service.action" to "Service action",
    "project.deploy" to "GitHub deploy",
)

/**
 * Human approval of an operation. Approve/Reject trigger the biometric-signed decision
 * through the caller; nothing is executed until the agent verifies the signature.
 */
@Composable
fun ApprovalCard(
    approval: Approval,
    busy: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(approval.id, approval.status) { while (approval.isPending) { now = System.currentTimeMillis(); delay(1000) } }
    val remainingSec = ((approval.expiresAt - now) / 1000).coerceAtLeast(0)
    PiCard(modifier.fillMaxWidth(), onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusPill(SUBJECT_LABEL[approval.subject] ?: approval.subject, Severity.Warning)
            Spacer(Modifier.width(8.dp))
            if (approval.requestedBy == "ai") {
                Icon(Icons.Outlined.SmartToy, null, tint = PiTheme.colors.accent, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Proposed by the assistant", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textSecondary)
            }
            Spacer(Modifier.weight(1f))
            when {
                approval.isPending -> Text(if (remainingSec > 0) "expires in ${Fmt.duration(remainingSec.toDouble())}" else "expired", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
                else -> StatusPill(approval.status, if (approval.status == "consumed" || approval.status == "approved") Severity.Healthy else Severity.Neutral)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(approval.title, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
        approval.summary?.let { s ->
            Spacer(Modifier.height(6.dp))
            for ((k, v) in s) {
                if (k == "title") continue
                val text = when (v) {
                    is JsonPrimitive -> v.content
                    is JsonArray -> v.joinToString("\n") { (it as? JsonPrimitive)?.content ?: it.toString() }
                    is JsonObject -> v.toString()
                    else -> v.toString()
                }
                KeyValueRow(humanize(k), text, mono = k in setOf("version", "engine", "memoryMb", "manifestSha256", "target", "kind", "ref"))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text("Plan ${approval.planHash.take(12)}…", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
        if (approval.isPending && remainingSec > 0) {
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onReject, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Reject") }
                Button(
                    onClick = onApprove, enabled = !busy, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = PiTheme.colors.accent, contentColor = PiTheme.colors.background),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = PiTheme.colors.background)
                    else { Icon(Icons.Outlined.Fingerprint, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Approve") }
                }
            }
        }
    }
}

private fun humanize(key: String): String = when (key) {
    "memoryMb" -> "Memory (MiB)"
    "ports" -> "Network"
    "manifestSha256" -> "Manifest SHA-256"
    "fileCount" -> "Files"
    "sizeBytes" -> "Size (bytes)"
    else -> key.replace(Regex("([a-z])([A-Z])"), "$1 $2").replaceFirstChar { it.uppercase() }
}
