package ai.pipilot.core.ui

import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.ApprovalOutcome
import ai.pipilot.domain.repository.ApprovalRepository
import ai.pipilot.domain.repository.userMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Shared approve/reject flow: biometric signature (via the repository's signer), submission,
 * busy flag per approval, and a user-facing result/error message.
 */
class ApprovalController(
    private val repo: ApprovalRepository,
    private val scope: CoroutineScope,
    private val onDone: (ApprovalOutcome) -> Unit = {},
) {
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun dismissMessage() { _message.value = null }

    fun decide(approval: Approval, approve: Boolean) {
        if (approval.id in _busy.value) return
        _busy.value += approval.id
        scope.launch {
            try {
                val out = repo.decide(approval, approve)
                _message.value = when {
                    !approve -> "Rejected. Nothing was changed."
                    out.deployment != null -> "Approved. Deployment ${out.deployment!!.name} is executing."
                    out.job != null -> "Approved. Restore is running as a background task."
                    out.service != null -> "Approved. Action executed."
                    else -> "Approved."
                }
                onDone(out)
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _message.value = e.userMessage()
            } finally {
                _busy.value -= approval.id
            }
        }
    }
}
