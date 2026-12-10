package ai.pipilot.core.ui

import ai.pipilot.core.designsystem.ErrorState
import ai.pipilot.core.designsystem.LoadingState
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.domain.repository.userMessage
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Data that is loading, failed, or ready. `refreshing` keeps the old data visible while reloading. */
sealed interface Loadable<out T> {
    data object Loading : Loadable<Nothing>
    data class Failed(val message: String) : Loadable<Nothing>
    data class Ready<T>(val data: T, val refreshing: Boolean = false) : Loadable<T>

    val valueOrNull: T? get() = (this as? Ready<T>)?.data
}

/** Runs [block] and stores its result in this flow, keeping the previous data while refreshing. */
suspend fun <T> MutableStateFlow<Loadable<T>>.load(block: suspend () -> T) {
    update { cur -> if (cur is Loadable.Ready) cur.copy(refreshing = true) else Loadable.Loading }
    value = try {
        Loadable.Ready(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        val prev = value
        if (prev is Loadable.Ready) prev.copy(refreshing = false) else Loadable.Failed(e.userMessage())
    }
}

/** Factory for ViewModels with constructor parameters (manual DI, no Hilt). */
inline fun <reified VM : ViewModel> vmFactory(crossinline create: () -> VM): ViewModelProvider.Factory =
    object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = create() as T
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> LoadableContent(
    state: Loadable<T>,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onRefresh: (() -> Unit)? = null,
    content: @Composable BoxScope.(T) -> Unit,
) {
    when (state) {
        Loadable.Loading -> LoadingState(modifier.fillMaxSize())
        is Loadable.Failed -> ErrorState(state.message, modifier.fillMaxSize(), onRetry)
        is Loadable.Ready -> if (onRefresh != null) {
            PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = onRefresh, modifier = modifier.fillMaxSize()) { content(state.data) }
        } else Box(modifier.fillMaxSize()) { content(state.data) }
    }
}

/** Consistent colouring of the many state strings the agent reports. */
object StateStyle {
    fun forService(normalized: String): Severity = when (normalized) {
        "running" -> Severity.Healthy
        "failed" -> Severity.Critical
        "stopped" -> Severity.Neutral
        else -> Severity.Warning
    }

    fun forContainer(state: String): Severity = when (state) {
        "running" -> Severity.Healthy
        "restarting", "paused" -> Severity.Warning
        "dead" -> Severity.Critical
        else -> Severity.Neutral
    }

    fun forDeployment(state: String): Severity = when (state) {
        "COMPLETED" -> Severity.Healthy
        "FAILED", "AWAITING_MANUAL_RECOVERY" -> Severity.Critical
        "AWAITING_APPROVAL" -> Severity.Warning
        "CANCELLED", "ROLLED_BACK" -> Severity.Neutral
        else -> Severity.Info
    }

    fun forAlert(severity: String): Severity = when (severity) {
        "critical" -> Severity.Critical
        "warning" -> Severity.Warning
        else -> Severity.Info
    }

    fun forCheck(status: String): Severity = when (status) {
        "pass" -> Severity.Healthy
        "warn" -> Severity.Warning
        "fail" -> Severity.Critical
        else -> Severity.Neutral
    }

    fun forBackup(status: String): Severity = when (status) {
        "verified" -> Severity.Healthy
        "completed" -> Severity.Info
        "running" -> Severity.Info
        "corrupt", "failed" -> Severity.Critical
        else -> Severity.Neutral
    }
}

/** Human label for a deployment state. */
fun deploymentStateLabel(state: String): String = when (state) {
    "AWAITING_APPROVAL" -> "Awaiting approval"
    "AWAITING_MANUAL_RECOVERY" -> "Needs manual recovery"
    "ROLLED_BACK" -> "Rolled back"
    "ROLLING_BACK" -> "Rolling back"
    else -> state.lowercase().replaceFirstChar { it.uppercase() }
}

/** [load] for optional panels (dialogs, detail views) whose state is null when closed. */
suspend fun <T> MutableStateFlow<Loadable<T>?>.loadOptional(block: suspend () -> T) {
    value = Loadable.Loading
    value = try {
        Loadable.Ready(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        Loadable.Failed(e.userMessage())
    }
}
