package ai.pipilot.feature.ai

import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.domain.model.AiModel
import ai.pipilot.domain.model.AiModels
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.flow.stateIn
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.ApprovalCard
import ai.pipilot.core.ui.ApprovalController
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.MarkdownText
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AiStatus
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.ChatMessage
import ai.pipilot.domain.model.Conversation
import ai.pipilot.domain.model.string
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.UUID

val SUGGESTIONS = listOf(
    "How healthy is my Pi right now?",
    "Why is memory usage high?",
    "Show recent errors from my services",
    "Is there enough room to run a Minecraft server?",
)

/** One-line availability text for the model picker. Pure: unit-tested. */
fun modelStatusText(m: AiModel, now: Long): String = when {
    !m.enabled -> "disabled"
    !m.keyConfigured && !m.unlimited -> "no API key"
    m.cooldownUntil != null && m.cooldownUntil!! > now -> "cooling down ${((m.cooldownUntil!! - now) / 1000).coerceAtLeast(1)}s"
    m.unlimited -> "unlimited (local)"
    m.availableTokens != null -> "${compactTokens(m.availableTokens!!)} tokens left"
    else -> "tokens not known yet"
}

fun compactTokens(n: Long): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 1_000 -> "%.1fk".format(n / 1_000.0)
    else -> n.toString()
}

const val AUTO_MODEL = "auto"

class AiViewModel(private val repos: Repositories) : ViewModel() {
    private val _models = MutableStateFlow(AiModels())
    val models: StateFlow<AiModels> = _models.asStateFlow()
    private val _selectedModel = MutableStateFlow<String?>(null)
    /** The user's choice ("auto" or a model id); until they pick one it follows the Pi's default. */
    val selectedModel: StateFlow<String> = kotlinx.coroutines.flow.combine(_selectedModel, _models) { sel, m ->
        (sel ?: m.defaultModel).takeIf { it == AUTO_MODEL || m.models.any { x -> x.id == it } } ?: AUTO_MODEL
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, AUTO_MODEL)
    private val _status = MutableStateFlow<Loadable<AiStatus>>(Loadable.Loading)
    val status: StateFlow<Loadable<AiStatus>> = _status.asStateFlow()
    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    private val _current = MutableStateFlow<Conversation?>(null)
    val current: StateFlow<Conversation?> = _current.asStateFlow()
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    private val _live = MutableStateFlow(LiveTask())
    val live: StateFlow<LiveTask> = _live.asStateFlow()
    private val _approvals = MutableStateFlow<Map<String, Approval>>(emptyMap())
    val approvals: StateFlow<Map<String, Approval>> = _approvals.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()
    val approvalController = ApprovalController(repos.approvals, viewModelScope) { out -> _approvals.value += (out.approval.id to out.approval) }

    init {
        refresh()
        viewModelScope.launch {
            repos.ai.stream().collect { ev ->
                val data = ev.data as? JsonObject ?: return@collect
                val evType = (data["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (evType == "emergency-stop") refreshStatus()
                if (evType == "task" || evType == "model") refreshModels()
                val conv = _current.value ?: return@collect
                val before = _live.value.messagesChanged
                _live.value = reduceStream(_live.value, data, conv.id)
                if (_live.value.messagesChanged != before || (data["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "task") loadMessages(conv.id)
            }
        }
        viewModelScope.launch { repos.approvals.changes().collect { refreshApprovals() } }
    }

    fun refresh() {
        refreshStatus()
        viewModelScope.launch { runCatching { repos.ai.conversations() }.onSuccess { _conversations.value = it }.onFailure { _error.value = it.userMessage() } }
    }

    private fun refreshStatus() {
        viewModelScope.launch { _status.load { repos.ai.status() } }
        refreshModels()
    }

    fun refreshModels() { viewModelScope.launch { runCatching { repos.ai.models() }.onSuccess { _models.value = it } } }

    fun selectModel(id: String) { _selectedModel.value = id }

    fun open(c: Conversation) {
        _current.value = c
        _messages.value = emptyList()
        _live.value = LiveTask()
        loadMessages(c.id)
    }

    fun close() { _current.value = null; refresh() }

    fun newConversation(firstMessage: String? = null) {
        viewModelScope.launch {
            runCatching { repos.ai.createConversation(null) }
                .onSuccess { c -> open(c); if (firstMessage != null) send(firstMessage) }
                .onFailure { _error.value = it.userMessage() }
        }
    }

    fun archive(c: Conversation) {
        viewModelScope.launch { runCatching { repos.ai.archive(c.id) }.onSuccess { refresh() }.onFailure { _error.value = it.userMessage() } }
    }

    private fun loadMessages(id: String) {
        viewModelScope.launch {
            runCatching { repos.ai.messages(id) }.onSuccess { page ->
                if (_current.value?.id != id) return@onSuccess
                _messages.value = page.messages
                page.activeTask?.let { t -> if (_live.value.taskId != t.id || _live.value.status == null) _live.value = _live.value.copy(taskId = t.id, status = t.status) }
                if (page.activeTask == null && _live.value.running) _live.value = _live.value.copy(status = "completed", text = "")
                refreshApprovals()
            }.onFailure { _error.value = it.userMessage() }
        }
    }

    private fun refreshApprovals() {
        val ids = _messages.value.filter { it.kind == "approval" }.mapNotNull { it.metadata?.string("approvalId") }
        ids.forEach { id -> viewModelScope.launch { runCatching { repos.approvals.get(id) }.onSuccess { a -> _approvals.value += (id to a) } } }
    }

    fun send(text: String) {
        val conv = _current.value ?: return
        val content = text.trim()
        if (content.isEmpty() || _sending.value) return
        _sending.value = true
        viewModelScope.launch {
            runCatching { repos.ai.send(conv.id, content, UUID.randomUUID().toString(), selectedModel.value) }
                .onSuccess { t -> _live.value = LiveTask(taskId = t.id, status = t.status, messagesChanged = _live.value.messagesChanged); loadMessages(conv.id) }
                .onFailure { _error.value = it.userMessage() }
            _sending.value = false
            refreshModels()
        }
    }

    fun cancel() {
        val id = _live.value.taskId ?: return
        viewModelScope.launch { runCatching { repos.ai.cancel(id) }.onFailure { _error.value = it.userMessage() } }
    }

    fun retry(taskId: String) {
        viewModelScope.launch {
            runCatching { repos.ai.retry(taskId) }.onSuccess { t -> _live.value = LiveTask(taskId = t.id, status = t.status) }.onFailure { _error.value = it.userMessage() }
        }
    }

    fun dismiss() { _error.value = null }
}

@Composable
fun AiScreen(vm: AiViewModel, onBack: (() -> Unit)? = null) {
    val current by vm.current.collectAsStateWithLifecycle()
    if (current != null) { ChatScreen(vm, current!!); return }
    val status by vm.status.collectAsStateWithLifecycle()
    val convs by vm.conversations.collectAsStateWithLifecycle()
    val err by vm.error.collectAsStateWithLifecycle()
    Scaffold(
        containerColor = PiTheme.colors.background,
        topBar = { PiTopBar("Assistant", subtitle = status.valueOrNull?.provider?.model, onBack = onBack) },
        floatingActionButton = {
            if (status.valueOrNull?.usable == true) ExtendedFloatingActionButton(onClick = { vm.newConversation() }, icon = { Icon(Icons.Outlined.Add, null) }, text = { Text("New chat") },
                containerColor = PiTheme.colors.accent, contentColor = PiTheme.colors.background)
        },
    ) { pad ->
        LoadableContent(status, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { st ->
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    err?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm::dismiss) }
                    if (!st.usable) PiCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        StatusPill(when { st.emergencyStop -> "Emergency stop engaged"; !st.enabled -> "Disabled"; else -> "Not configured" }, Severity.Warning)
                        Text(
                            when {
                                st.emergencyStop -> "An owner must clear the emergency stop in Settings before the assistant can run."
                                !st.enabled -> "AI conversations are turned off in Settings."
                                else -> "Add an OpenAI-compatible provider and API key in Settings → AI assistant. The key is stored only on the Pi."
                            }, color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                if (st.usable && convs.isEmpty()) item {
                    Column(Modifier.padding(top = 24.dp)) {
                        Text("Ask about your Pi", style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                        Text("The assistant reads live telemetry and logs through audited, read-only tools. Changes are only proposed: you approve them with your fingerprint.",
                            style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(vertical = 8.dp))
                        SUGGESTIONS.forEach { s -> AssistChip(onClick = { vm.newConversation(s) }, label = { Text(s) }) }
                    }
                }
                items(convs, key = { it.id }) { c ->
                    PiCard(Modifier.fillMaxWidth(), onClick = { vm.open(c) }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(c.title, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary, maxLines = 1)
                                Text(Fmt.ago(c.updatedAt), style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
                            }
                            IconButton(onClick = { vm.archive(c) }) { Icon(Icons.Outlined.Archive, "Archive", tint = PiTheme.colors.textMuted) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatScreen(vm: AiViewModel, conv: Conversation) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val approvals by vm.approvals.collectAsStateWithLifecycle()
    val err by vm.error.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val busy by vm.approvalController.busy.collectAsStateWithLifecycle()
    val amsg by vm.approvalController.message.collectAsStateWithLifecycle()
    val models by vm.models.collectAsStateWithLifecycle()
    val selectedModel by vm.selectedModel.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    BackHandler { vm.close() }
    val visible = messages.filter { it.role != "tool" && !(it.kind == "tool_call" && it.content.isNullOrBlank()) || it.kind == "approval" }
    val itemCount = visible.size + (if (live.running) 1 else 0)
    LaunchedEffect(itemCount, live.text.length) { if (itemCount > 0) listState.scrollToItem(itemCount - 1) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar(conv.title, subtitle = if (live.running) "working…" else null, onBack = vm::close) {
            if (live.running) IconButton(onClick = vm::cancel) { Icon(Icons.Outlined.Stop, "Stop", tint = PiTheme.colors.critical) }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            err?.let { ErrorBanner(it, Modifier.padding(8.dp), onDismiss = vm::dismiss) }
            amsg?.let { ErrorBanner(it, Modifier.padding(8.dp), onDismiss = vm.approvalController::dismissMessage) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp), state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.isEmpty() && !live.running) item { EmptyState("Start the conversation", body = "Try: \"${SUGGESTIONS.first()}\"") }
                items(visible, key = { it.id }) { m ->
                    when {
                        m.kind == "approval" -> {
                            val id = m.metadata?.string("approvalId")
                            val a = id?.let { approvals[it] }
                            if (a != null) ApprovalCard(a, a.id in busy, { vm.approvalController.decide(a, true) }, { vm.approvalController.decide(a, false) })
                            else PiCard(Modifier.fillMaxWidth()) { Text("Approval request ${id?.take(8) ?: ""}…", color = PiTheme.colors.textSecondary) }
                        }
                        m.role == "user" -> Bubble(m.content ?: "", user = true)
                        m.kind == "error" -> ErrorBubble(m) { m.metadata?.string("taskId")?.let(vm::retry) }
                        else -> {
                            val calls = (m.metadata?.get("toolCalls") as? JsonArray)?.mapNotNull { (it as? JsonObject)?.string("name") }.orEmpty()
                            Column {
                                if (!m.content.isNullOrBlank()) Bubble(m.content!!, user = false)
                                (m.metadata?.get("model") as? JsonObject)?.string("label")?.let { Text("via $it", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(start = 6.dp, top = 2.dp)) }
                                if (calls.isNotEmpty()) ToolLine(calls.joinToString { toolLabel(it) })
                            }
                        }
                    }
                }
                if (live.running) item(key = "live") { LiveBubble(live) }
            }
            ModelPicker(models, selectedModel, enabled = !live.running, onSelect = vm::selectModel, modifier = Modifier.padding(start = 12.dp, top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Ask about your Pi…") }, maxLines = 5, enabled = !live.running)
                IconButton(onClick = { vm.send(input); input = "" }, enabled = input.isNotBlank() && !sending && !live.running) {
                    if (sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(Icons.AutoMirrored.Outlined.Send, "Send", tint = if (input.isNotBlank()) PiTheme.colors.accent else PiTheme.colors.textMuted)
                }
            }
        }
    }
}

@Composable
private fun Bubble(text: String, user: Boolean) {
    Box(Modifier.fillMaxWidth(), contentAlignment = if (user) Alignment.CenterEnd else Alignment.CenterStart) {
        Box(
            Modifier.widthIn(max = 340.dp).clip(RoundedCornerShape(14.dp))
                .background(if (user) PiTheme.colors.accentBlue.copy(alpha = 0.22f) else PiTheme.colors.surface).padding(12.dp),
        ) {
            if (user) Text(text, color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodyMedium) else MarkdownText(text)
        }
    }
}

@Composable
private fun ToolLine(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, top = 2.dp)) {
        Icon(Icons.Outlined.Build, null, tint = PiTheme.colors.textMuted, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
    }
}

@Composable
private fun ErrorBubble(m: ChatMessage, onRetry: () -> Unit) {
    PiCard(Modifier.fillMaxWidth()) {
        StatusPill("failed", Severity.Critical)
        Text(m.content ?: "The assistant could not finish.", color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        if (m.metadata?.string("taskId") != null) TextButton(onClick = onRetry) { Text("Retry") }
    }
}

@Composable
private fun LiveBubble(live: LiveTask) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        if (live.tools.isNotEmpty()) {
            Column(Modifier.clickable { expanded = !expanded }) {
                live.tools.let { if (expanded) it else it.takeLast(2) }.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                        if (t.status == "running") CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
                        else StatusPill(t.status, when (t.status) { "succeeded" -> Severity.Healthy; "denied", "rejected" -> Severity.Warning; else -> Severity.Critical })
                        Spacer(Modifier.width(6.dp))
                        Text(toolLabel(t.name) + (t.durationMs?.let { " · ${it} ms" } ?: ""), style = MonoStyle, color = PiTheme.colors.textSecondary)
                    }
                }
            }
        }
        if (live.text.isNotEmpty()) Bubble(live.text + " ▍", user = false)
        else Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(6.dp)) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = PiTheme.colors.accent)
            Spacer(Modifier.width(8.dp))
            Text(if (live.status == "queued") "Queued…" else "Thinking…", color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Model switch in the chat box: Auto (most tokens available) or a specific model, with live availability. */
@Composable
fun ModelPicker(models: AiModels, selected: String, enabled: Boolean, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    if (models.models.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val now = System.currentTimeMillis()
    val current = models.models.firstOrNull { it.id == selected }
    val c = PiTheme.colors
    Box(modifier) {
        Row(
            Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).background(c.surface).clickable(enabled = enabled) { open = true }.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.SmartToy, null, tint = c.accent, modifier = Modifier.size(14.dp))
            Text("  Model: ${if (selected == AUTO_MODEL) "Auto" else current?.label ?: selected}", style = MaterialTheme.typography.labelMedium, color = if (enabled) c.textPrimary else c.textMuted)
            Icon(Icons.Outlined.ArrowDropDown, null, tint = c.textSecondary, modifier = Modifier.size(16.dp))
        }
        DropdownMenu(open, { open = false }, containerColor = c.surface) {
            DropdownMenuItem(
                text = { Column { Text("Auto", color = c.textPrimary); Text("Uses the model with the most tokens available", style = MaterialTheme.typography.labelSmall, color = c.textMuted) } },
                trailingIcon = { if (selected == AUTO_MODEL) Icon(Icons.Outlined.Check, null, tint = c.accent) },
                onClick = { onSelect(AUTO_MODEL); open = false },
            )
            models.models.forEach { m ->
                DropdownMenuItem(
                    enabled = m.usable,
                    text = { Column { Text(m.label, color = if (m.usable) c.textPrimary else c.textMuted); Text("${m.model} · ${modelStatusText(m, now)}", style = MaterialTheme.typography.labelSmall, color = c.textMuted) } },
                    trailingIcon = { if (selected == m.id) Icon(Icons.Outlined.Check, null, tint = c.accent) },
                    onClick = { onSelect(m.id); open = false },
                )
            }
        }
    }
}
