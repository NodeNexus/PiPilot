package ai.pipilot.feature.settings

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.domain.model.AlertRule
import ai.pipilot.domain.model.Me
import ai.pipilot.domain.model.SettingsBundle
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.ServerConfig
import ai.pipilot.domain.repository.userMessage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

data class SettingsState(val me: Me, val bundle: SettingsBundle, val rules: List<AlertRule>)

/** Model id from a display name: lowercase [a-z0-9_-], max 32, unique among [taken]. Pure: unit-tested. */
fun slugModelId(label: String, taken: Set<String>): String {
    val base = label.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(28).ifEmpty { "model" }
    if (base !in taken) return base
    var i = 2
    while ("$base-$i" in taken) i++
    return "$base-$i"
}

/** Validates an LLM provider URL the same way the agent does (HTTPS, or HTTP to localhost). Pure: unit-tested. */
fun validProviderUrl(u: String): Boolean = Regex("^https://[^\\s/]+(/\\S*)?$").matches(u) || Regex("^http://(127\\.0\\.0\\.1|localhost)(:\\d+)?(/\\S*)?$").matches(u)

class SettingsViewModel(private val repos: Repositories) : ViewModel() {
    private val _state = MutableStateFlow<Loadable<SettingsState>>(Loadable.Loading)
    val state: StateFlow<Loadable<SettingsState>> = _state.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    val lan = repos.session.lan
    fun checkLan() {
        viewModelScope.launch {
            runCatching { repos.session.refreshLan() }
                .onSuccess { _message.value = if (lan.value.urls.isEmpty()) "Local network access is not enabled on the Pi (run the installer with --with-lan)" else "Local network address saved" }
                .onFailure { _message.value = it.userMessage() }
        }
    }
    val server: StateFlow<ServerConfig?> = repos.session.server

    init { refresh() }

    fun refresh() {
        viewModelScope.launch { _state.load { SettingsState(repos.session.me(), repos.settings.get(), runCatching { repos.alerts.rules() }.getOrDefault(emptyList())) } }
    }

    private fun op(done: String, block: suspend () -> Unit) {
        viewModelScope.launch { runCatching { block() }.onSuccess { _message.value = done; refresh() }.onFailure { _message.value = it.userMessage() } }
    }

    fun set(key: String, value: JsonElement) = op("Saved $key") { repos.settings.set(key, value) }
    fun setApiKey(v: String) = op("API key stored on the Pi (owner-only file, never shown again)") { repos.settings.setApiKey(v) }
    fun deleteApiKey() = op("API key removed") { repos.settings.deleteApiKey() }
    private fun models(s: SettingsState): JsonArray = (s.bundle.settings["ai.models"]?.value as? JsonArray) ?: JsonArray(emptyList())

    /** Adds a model, then stores its key (the Pi only accepts a key for a model that already exists). */
    fun addModel(s: SettingsState, label: String, baseUrl: String, model: String, dailyTokens: Long?, key: String) = op("Model \"$label\" added") {
        val existing = models(s)
        val id = slugModelId(label, existing.mapNotNull { (it as? JsonObject)?.str("id") }.toSet())
        val entry = buildJsonObject {
            put("id", id); put("label", label.trim()); put("baseUrl", baseUrl); put("model", model)
            if (dailyTokens != null) put("dailyTokens", dailyTokens)
            put("enabled", true)
        }
        repos.settings.set("ai.models", JsonArray(existing + entry))
        if (key.isNotBlank()) repos.settings.setModelKey(id, key)
    }
    fun removeModel(s: SettingsState, id: String) = op("Model removed (its key was deleted from the Pi)") {
        repos.settings.set("ai.models", JsonArray(models(s).filter { (it as? JsonObject)?.str("id") != id }))
        if (s.bundle.settings["ai.defaultModel"]?.value.let { (it as? JsonPrimitive)?.content } == id) repos.settings.set("ai.defaultModel", JsonPrimitive("auto"))
    }
    fun setModelEnabled(s: SettingsState, id: String, enabled: Boolean) = op(if (enabled) "Model enabled" else "Model disabled") {
        repos.settings.set("ai.models", JsonArray(models(s).map { m -> if ((m as? JsonObject)?.str("id") == id) JsonObject(m.toMutableMap().also { it["enabled"] = JsonPrimitive(enabled) }) else m }))
    }
    fun setModelKey(id: String, v: String) = op("Key stored on the Pi (owner-only file, never shown again)") { repos.settings.setModelKey(id, v) }
    fun deleteModelKey(id: String) = op("Key removed") { repos.settings.deleteModelKey(id) }
    fun emergencyStop(active: Boolean) = op(if (active) "Emergency stop engaged: all AI activity halted" else "Emergency stop cleared") { repos.ai.emergencyStop(active) }
    fun updateRule(r: AlertRule) = op("Alert rule ${r.metric} updated") { repos.alerts.updateRule(r) }
    fun logout(onDone: () -> Unit) { viewModelScope.launch { runCatching { repos.session.logout() }.onFailure { repos.session.forget() }; onDone() } }
    fun dismiss() { _message.value = null }
}

private fun JsonElement?.bool() = (this as? JsonPrimitive)?.booleanOrNull
private fun JsonElement?.int() = (this as? JsonPrimitive)?.intOrNull
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.content

@Composable
fun SettingsScreen(vm: SettingsViewModel, onSignedOut: () -> Unit, onOpenSecurity: () -> Unit, onBack: (() -> Unit)? = null) {
    val st by vm.state.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val server by vm.server.collectAsStateWithLifecycle()
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = { PiTopBar("Settings", onBack = onBack) }) { pad ->
        LoadableContent(st, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { s ->
            val owner = s.me.can("settings:write")
            val settings = s.bundle.settings
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                msg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm::dismiss) }
                if (!owner) Text("Read-only: only owners can change settings.", color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 8.dp))

                SectionHeader("AI assistant")
                val stop = settings["ai.emergencyStop"]?.value.bool() == true
                PiCard(Modifier.fillMaxWidth()) {
                    ToggleRow("AI conversations", settings["ai.enabled"]?.description, settings["ai.enabled"]?.value.bool() == true, owner) { vm.set("ai.enabled", JsonPrimitive(it)) }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Emergency stop", color = PiTheme.colors.textPrimary)
                            Text("Cancels running AI tasks and blocks new ones.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                        }
                        if (stop) { StatusPill("ENGAGED", Severity.Critical); Spacer(Modifier.width(8.dp)) }
                        if (stop) OutlinedButton(onClick = { vm.emergencyStop(false) }, enabled = owner) { Text("Clear") }
                        else Button(onClick = { confirmStop = true }, colors = ButtonDefaults.buttonColors(containerColor = PiTheme.colors.critical)) { Text("STOP") }
                    }
                }
                ModelsCard(s, owner, vm)
                val models = settings["ai.models"]?.value as? JsonArray
                if (models.isNullOrEmpty()) (settings["ai.provider"]?.value as? JsonObject)?.let { p -> ProviderCard(p, s.bundle.secrets.llmApiKey.configured, owner, vm) }

                SectionHeader("Terminal")
                PiCard(Modifier.fillMaxWidth()) {
                    ToggleRow("Interactive terminal", "Owner-only shell as the unprivileged pipilot user. Off by default.", settings["terminal.enabled"]?.value.bool() == true, owner) { vm.set("terminal.enabled", JsonPrimitive(it)) }
                    NumberSetting("Idle timeout (s)", settings["terminal.idleTimeoutSec"]?.value.int(), 60..7200, owner) { vm.set("terminal.idleTimeoutSec", JsonPrimitive(it)) }
                }

                SectionHeader("Backups")
                PiCard(Modifier.fillMaxWidth()) {
                    ToggleRow("Daily database backup", null, settings["backups.dailyDatabase"]?.value.bool() == true, owner) { vm.set("backups.dailyDatabase", JsonPrimitive(it)) }
                    NumberSetting("Retention (days)", settings["backups.retentionDays"]?.value.int(), 1..365, owner) { vm.set("backups.retentionDays", JsonPrimitive(it)) }
                    NumberSetting("Always keep at least", settings["backups.minKeep"]?.value.int(), 1..100, owner) { vm.set("backups.minKeep", JsonPrimitive(it)) }
                }

                SectionHeader("Resource limits for deployments")
                PiCard(Modifier.fillMaxWidth()) {
                    NumberSetting("Reserve RAM (MiB)", settings["resources.reserveMemoryMb"]?.value.int(), 256..16384, owner) { vm.set("resources.reserveMemoryMb", JsonPrimitive(it)) }
                    NumberSetting("Reserve disk (MiB)", settings["resources.reserveDiskMb"]?.value.int(), 512..1_000_000, owner) { vm.set("resources.reserveDiskMb", JsonPrimitive(it)) }
                    NumberSetting("Max deployment RAM (%)", settings["resources.maxDeploymentMemoryPct"]?.value.int(), 5..80, owner) { vm.set("resources.maxDeploymentMemoryPct", JsonPrimitive(it)) }
                    NumberSetting("Approval lifetime (s)", settings["approvals.ttlSec"]?.value.int(), 60..86_400, owner) { vm.set("approvals.ttlSec", JsonPrimitive(it)) }
                }

                if (s.rules.isNotEmpty()) {
                    SectionHeader("Alert thresholds")
                    PiCard(Modifier.fillMaxWidth()) { s.rules.forEach { r -> RuleRow(r, owner, vm::updateRule) } }
                }

                SectionHeader("Connection")
                PiCard(Modifier.fillMaxWidth()) {
                    KeyValueRow("Pi", server?.baseUrl ?: "—")
                    KeyValueRow("This device", server?.deviceName ?: "—", mono = false)
                    KeyValueRow("Role", s.me.role)
                    val lanAccess by vm.lan.collectAsStateWithLifecycle()
                    KeyValueRow("Local network", lanAccess.urls.firstOrNull()?.removePrefix("https://") ?: "Not set up", mono = lanAccess.urls.isNotEmpty())
                    KeyValueRow("Using now", if (lanAccess.via != null) "Wi-Fi, direct to the Pi" else "Paired address", mono = false)
                    TextButton(onClick = vm::checkLan) { Text("Check local network access") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        OutlinedButton(onClick = onOpenSecurity) { Text("Security center") }
                        OutlinedButton(onClick = { confirmLogout = true }) { Text("Sign out", color = PiTheme.colors.critical) }
                    }
                }

                SectionHeader("About")
                PiCard(Modifier.fillMaxWidth()) {
                    KeyValueRow("App", "PiPilot", mono = false)
                    KeyValueRow("Creator", "Vaishnav Balpande", mono = false)
                }
                Spacer(Modifier.padding(12.dp))
            }
        }
    }
    if (confirmLogout) ConfirmDialog("Sign out of this Pi?", "Tokens are deleted from this phone and the session is revoked. You'll need a new pairing code to reconnect.", "Sign out",
        onConfirm = { confirmLogout = false; vm.logout(onSignedOut) }, onDismiss = { confirmLogout = false })
    if (confirmStop) ConfirmDialog("Engage emergency stop?", "Every running AI task is cancelled and the assistant cannot act until an owner clears the stop.", "Stop AI",
        onConfirm = { confirmStop = false; vm.emergencyStop(true) }, onDismiss = { confirmStop = false })
}

@Composable
private fun ToggleRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, color = PiTheme.colors.textPrimary)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted) }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun NumberSetting(label: String, value: Int?, range: IntRange, enabled: Boolean, onSave: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value?.toString() ?: "") }
    val parsed = text.toIntOrNull()
    val valid = parsed != null && parsed in range
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(label, color = PiTheme.colors.textSecondary, modifier = Modifier.weight(1f))
        OutlinedTextField(text, { text = it.filter(Char::isDigit) }, singleLine = true, enabled = enabled, isError = text.isNotEmpty() && !valid,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(120.dp))
        TextButton(onClick = { onSave(parsed!!) }, enabled = enabled && valid && parsed != value) { Text("Save") }
    }
}

@Composable
private fun ModelsCard(s: SettingsState, owner: Boolean, vm: SettingsViewModel) {
    val c = PiTheme.colors
    val models = (s.bundle.settings["ai.models"]?.value as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val default = (s.bundle.settings["ai.defaultModel"]?.value as? JsonPrimitive)?.content ?: "auto"
    var adding by remember { mutableStateOf(false) }
    var keyFor by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    PiCard(Modifier.fillMaxWidth()) {
        Text("AI models", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
        Text("Add several models, each with its own API key. In the chat box you can switch between them or choose Auto, which uses the model with the most tokens available and moves on to the next one when a model is rate limited.", style = MaterialTheme.typography.bodySmall, color = c.textMuted, modifier = Modifier.padding(vertical = 4.dp))
        if (models.isEmpty()) Text("No models added yet. The single provider below (if configured) is used.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        models.forEach { m ->
            val id = m.str("id") ?: return@forEach
            val keyOk = s.bundle.secrets.llmKeys[id]?.configured == true
            val enabled = (m["enabled"] as? JsonPrimitive)?.booleanOrNull != false
            Column(Modifier.padding(vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.str("label") ?: id, color = c.textPrimary)
                        Text("${m.str("model")} · ${m.str("baseUrl")?.removePrefix("https://")?.substringBefore('/')}" + ((m["dailyTokens"] as? JsonPrimitive)?.content?.let { " · budget $it/day" } ?: ""), style = MaterialTheme.typography.bodySmall, color = c.textMuted)
                    }
                    StatusPill(if (keyOk) "key set" else "no key", if (keyOk) Severity.Healthy else Severity.Warning)
                    Switch(checked = enabled, onCheckedChange = { vm.setModelEnabled(s, id, it) }, enabled = owner, modifier = Modifier.padding(start = 8.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { keyFor = id }, enabled = owner) { Text(if (keyOk) "Replace key" else "Set key") }
                    if (keyOk) TextButton(onClick = { vm.deleteModelKey(id) }, enabled = owner) { Text("Remove key") }
                    TextButton(onClick = { removing = id }, enabled = owner) { Text("Delete model", color = c.critical) }
                }
            }
            HorizontalDivider(color = c.outlineSubtle)
        }
        if (models.isNotEmpty()) {
            Text("DEFAULT IN CHAT", style = MaterialTheme.typography.labelMedium, color = c.textMuted, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (listOf("auto" to "Auto") + models.mapNotNull { m -> m.str("id")?.let { it to (m.str("label") ?: it) } }).forEach { (id, label) ->
                    FilterChip(selected = default == id, onClick = { vm.set("ai.defaultModel", JsonPrimitive(id)) }, label = { Text(label) }, enabled = owner)
                }
            }
        }
        Button(onClick = { adding = true }, enabled = owner && models.size < 12, modifier = Modifier.padding(top = 10.dp)) { Text("Add model") }
    }
    if (adding) AddModelDialog(onDismiss = { adding = false }) { label, url, model, budget, key -> vm.addModel(s, label, url, model, budget, key); adding = false }
    keyFor?.let { id ->
        var key by remember(id) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { keyFor = null }, containerColor = c.surface, title = { Text("API key for ${models.firstOrNull { it.str("id") == id }?.str("label") ?: id}") },
            text = {
                OutlinedTextField(key, { key = it.trim() }, label = { Text("Paste key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
            },
            confirmButton = { Button(onClick = { vm.setModelKey(id, key); keyFor = null }, enabled = key.length >= 8) { Text("Store key") } },
            dismissButton = { TextButton(onClick = { keyFor = null }) { Text("Cancel") } })
    }
    removing?.let { id ->
        ConfirmDialog("Delete model?", "This removes the model and deletes its API key from the Pi.", "Delete", onConfirm = { vm.removeModel(s, id); removing = null }, onDismiss = { removing = null })
    }
}

@Composable
private fun AddModelDialog(onDismiss: () -> Unit, onAdd: (label: String, baseUrl: String, model: String, dailyTokens: Long?, key: String) -> Unit) {
    var label by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    var model by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    val urlOk = validProviderUrl(url)
    val budgetOk = budget.isEmpty() || (budget.toLongOrNull()?.let { it in 1000..1_000_000_000 } == true)
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = PiTheme.colors.surface, title = { Text("Add AI model") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(label, { label = it }, label = { Text("Name (e.g. Groq)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(url, { url = it.trim() }, label = { Text("Base URL") }, singleLine = true, isError = !urlOk, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(if (urlOk) "OpenAI-compatible, e.g. https://api.groq.com/openai/v1" else "Must be HTTPS (HTTP only for localhost)") })
                OutlinedTextField(model, { model = it.trim() }, label = { Text("Model name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(budget, { budget = it.filter(Char::isDigit) }, label = { Text("Daily token budget (optional)") }, singleLine = true, isError = !budgetOk, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Helps Auto when the provider doesn't report tokens left") })
                OutlinedTextField(key, { key = it.trim() }, label = { Text("API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { Button(onClick = { onAdd(label.trim(), url, model, budget.toLongOrNull(), key) }, enabled = label.isNotBlank() && urlOk && model.isNotBlank() && budgetOk && key.length >= 8) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ProviderCard(p: JsonObject, keyConfigured: Boolean, owner: Boolean, vm: SettingsViewModel) {
    var baseUrl by remember(p) { mutableStateOf(p.str("baseUrl") ?: "") }
    var model by remember(p) { mutableStateOf(p.str("model") ?: "") }
    var temp by remember(p) { mutableStateOf(((p["temperature"] as? JsonPrimitive)?.doubleOrNull ?: 0.2).toString()) }
    var steps by remember(p) { mutableStateOf(((p["maxSteps"] as? JsonPrimitive)?.intOrNull ?: 8).toString()) }
    var apiKey by remember { mutableStateOf("") }
    val urlOk = validProviderUrl(baseUrl)
    val tempOk = temp.toDoubleOrNull()?.let { it in 0.0..2.0 } == true
    val stepsOk = steps.toIntOrNull()?.let { it in 1..16 } == true
    PiCard(Modifier.fillMaxWidth()) {
        Text("Provider (OpenAI-compatible)", style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
        OutlinedTextField(baseUrl, { baseUrl = it.trim() }, label = { Text("Base URL") }, singleLine = true, enabled = owner, isError = !urlOk, modifier = Modifier.fillMaxWidth(),
            supportingText = { if (!urlOk) Text("Must be HTTPS (HTTP only for localhost)") })
        OutlinedTextField(model, { model = it.trim() }, label = { Text("Model") }, singleLine = true, enabled = owner, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(temp, { temp = it }, label = { Text("Temperature") }, singleLine = true, enabled = owner, isError = !tempOk, modifier = Modifier.weight(1f))
            OutlinedTextField(steps, { steps = it.filter(Char::isDigit) }, label = { Text("Max tool steps") }, singleLine = true, enabled = owner, isError = !stepsOk, modifier = Modifier.weight(1f))
        }
        Button(
            onClick = {
                vm.set("ai.provider", buildJsonObject {
                    put("kind", "openai-compatible"); put("baseUrl", baseUrl); put("model", model)
                    put("temperature", temp.toDouble()); put("maxSteps", steps.toInt())
                })
            },
            enabled = owner && urlOk && tempOk && stepsOk && model.isNotBlank(), modifier = Modifier.padding(top = 6.dp),
        ) { Text("Save provider") }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
            Text("API key", color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f))
            StatusPill(if (keyConfigured) "configured" else "missing", if (keyConfigured) Severity.Healthy else Severity.Warning)
        }
        Text("Stored only on the Pi, in a file only the PiPilot service can read (mode 0600). It is never sent back to this app or written to the database or logs.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
        OutlinedTextField(apiKey, { apiKey = it.trim() }, label = { Text(if (keyConfigured) "Replace key" else "Paste key") }, singleLine = true, enabled = owner,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.setApiKey(apiKey); apiKey = "" }, enabled = owner && apiKey.length >= 8) { Text("Store key") }
            if (keyConfigured) OutlinedButton(onClick = vm::deleteApiKey, enabled = owner) { Text("Remove key") }
        }
    }
}

@Composable
private fun RuleRow(r: AlertRule, owner: Boolean, onSave: (AlertRule) -> Unit) {
    var threshold by remember(r) { mutableStateOf(r.threshold.toString()) }
    var duration by remember(r) { mutableStateOf(r.durationSec.toString()) }
    val t = threshold.toDoubleOrNull()
    val d = duration.toIntOrNull()
    Column(Modifier.padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${r.metric} ${r.comparator}", color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f))
            StatusPill(r.severity, if (r.severity == "critical") Severity.Critical else Severity.Warning)
            Switch(checked = r.enabled == 1, onCheckedChange = { onSave(r.copy(enabled = if (it) 1 else 0)) }, enabled = owner, modifier = Modifier.padding(start = 8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(threshold, { threshold = it }, label = { Text("Threshold") }, singleLine = true, enabled = owner, modifier = Modifier.weight(1f))
            OutlinedTextField(duration, { duration = it.filter(Char::isDigit) }, label = { Text("For (s)") }, singleLine = true, enabled = owner, modifier = Modifier.weight(1f))
            TextButton(onClick = { onSave(r.copy(threshold = t!!, durationSec = d!!)) }, enabled = owner && t != null && d != null && (t != r.threshold || d != r.durationSec)) { Text("Save") }
        }
    }
}
