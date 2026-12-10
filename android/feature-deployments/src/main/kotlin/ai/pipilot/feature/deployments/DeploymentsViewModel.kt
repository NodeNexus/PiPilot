package ai.pipilot.feature.deployments

import ai.pipilot.core.ui.ApprovalController
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.load
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Deployment
import ai.pipilot.domain.model.DeploymentEvent
import ai.pipilot.domain.model.DeploymentTemplate
import ai.pipilot.domain.model.VersionCheck
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Form state for a new deployment. */
data class DeployForm(
    val template: DeploymentTemplate,
    val engine: String,
    val fields: List<FieldSpec>,
    val values: Map<String, String>,
    val errors: Map<String, String> = emptyMap(),
    val versionCheck: VersionCheck? = null,
    val checking: Boolean = false,
    val submitting: Boolean = false,
)

data class DeploymentDetail(val deployment: Deployment, val events: List<DeploymentEvent>, val approvals: List<Approval>)

class DeploymentsViewModel(private val repos: Repositories) : ViewModel() {
    private val _list = MutableStateFlow<Loadable<List<Deployment>>>(Loadable.Loading)
    val list: StateFlow<Loadable<List<Deployment>>> = _list.asStateFlow()
    private val _templates = MutableStateFlow<Loadable<List<DeploymentTemplate>>>(Loadable.Loading)
    val templates: StateFlow<Loadable<List<DeploymentTemplate>>> = _templates.asStateFlow()
    private val _pending = MutableStateFlow<List<Approval>>(emptyList())
    val pending: StateFlow<List<Approval>> = _pending.asStateFlow()
    private val _form = MutableStateFlow<DeployForm?>(null)
    val form: StateFlow<DeployForm?> = _form.asStateFlow()
    private val _selected = MutableStateFlow<String?>(null)
    val selected: StateFlow<String?> = _selected.asStateFlow()
    private val _detail = MutableStateFlow<Loadable<DeploymentDetail>>(Loadable.Loading)
    val detail: StateFlow<Loadable<DeploymentDetail>> = _detail.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    val approvalController = ApprovalController(repos.approvals, viewModelScope) { refresh(); _selected.value?.let(::loadDetail) }

    init {
        refresh()
        viewModelScope.launch { _templates.load { repos.deployments.templates() } }
        viewModelScope.launch {
            merge(repos.deployments.progress(), repos.approvals.changes()).collect { ev ->
                val id = (ev.data as? JsonObject)?.let { (it["deploymentId"] as? JsonPrimitive)?.content }
                refreshList()
                refreshPending()
                val sel = _selected.value
                if (sel != null && (id == null || id == sel)) loadDetail(sel)
            }
        }
    }

    fun refresh() { refreshList(); refreshPending() }
    private fun refreshList() { viewModelScope.launch { _list.load { repos.deployments.list() } } }
    private fun refreshPending() { viewModelScope.launch { runCatching { repos.approvals.list("pending") }.onSuccess { _pending.value = it } } }
    fun reloadTemplates() { viewModelScope.launch { _templates.load { repos.deployments.templates() } } }

    // ---- form ----
    fun startForm(t: DeploymentTemplate) {
        val fields = parseSchema(t.params)
        _form.value = DeployForm(t, t.engines.first(), fields, initialValues(fields))
    }

    fun closeForm() { _form.value = null }
    fun setEngine(e: String) { _form.value = _form.value?.copy(engine = e) }

    fun setValue(key: String, v: String) {
        val f = _form.value ?: return
        val values = f.values + (key to v)
        val spec = f.fields.first { it.key == key }
        val err = validateField(spec, v)
        _form.value = f.copy(values = values, errors = if (err == null) f.errors - key else f.errors + (key to err), versionCheck = if (key == "version") null else f.versionCheck)
    }

    fun checkVersion() {
        val f = _form.value ?: return
        val version = f.values["version"]?.trim().orEmpty()
        if (version.isEmpty()) { _form.value = f.copy(errors = f.errors + ("version" to "Required")); return }
        _form.value = f.copy(checking = true)
        viewModelScope.launch {
            val res = runCatching { repos.deployments.checkVersion(f.template.key, version, null) }
            _form.value = _form.value?.copy(checking = false, versionCheck = res.getOrNull())
            res.onFailure { _message.value = it.userMessage() }
        }
    }

    fun submit() {
        val f = _form.value ?: return
        val errors = validateAll(f.fields, f.values)
        if (errors.isNotEmpty()) { _form.value = f.copy(errors = errors); return }
        _form.value = f.copy(submitting = true)
        viewModelScope.launch {
            runCatching { repos.deployments.plan(f.template.key, f.engine, buildParams(f.fields, f.values)) }
                .onSuccess { d -> _form.value = null; refreshList(); open(d.id) }
                .onFailure { _form.value = _form.value?.copy(submitting = false); _message.value = it.userMessage() }
        }
    }

    // ---- detail ----
    fun open(id: String) { _selected.value = id; _detail.value = Loadable.Loading; loadDetail(id) }
    fun closeDetail() { _selected.value = null }

    private fun loadDetail(id: String) {
        viewModelScope.launch {
            _detail.load {
                val d = repos.deployments.get(id)
                val ev = repos.deployments.events(id)
                val ap = runCatching { repos.approvals.list(null) }.getOrDefault(emptyList()).filter { it.deploymentId == id }
                DeploymentDetail(d, ev, ap)
            }
        }
    }

    private fun op(done: String, block: suspend () -> Unit) {
        viewModelScope.launch { runCatching { block() }.onSuccess { _message.value = done; refresh(); _selected.value?.let(::loadDetail) }.onFailure { _message.value = it.userMessage() } }
    }

    fun cancel(d: Deployment) = op("Deployment cancelled") { repos.deployments.cancel(d.id) }
    fun requestRollback(d: Deployment) = op("Rollback requested: approve it to proceed") { repos.deployments.requestRollback(d.id) }
    fun backupData(d: Deployment) = op("Data backup queued") { repos.backups.create("deployment-data", d.id, "manual") }
    fun dismiss() { _message.value = null }
}
