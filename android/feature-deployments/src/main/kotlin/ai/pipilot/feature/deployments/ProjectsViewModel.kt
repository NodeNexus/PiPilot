package ai.pipilot.feature.deployments

import ai.pipilot.core.ui.ApprovalController
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.load
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.GithubRepo
import ai.pipilot.domain.model.GithubStatus
import ai.pipilot.domain.model.Project
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** True for a "owner/name" GitHub repository (the agent re-validates; this only spares a round trip). */
fun isRepoName(s: String): Boolean = Regex("^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$").matches(s.trim())

/** Accepts "owner/name", or a pasted github.com URL (with or without .git / trailing path). */
fun parseRepoInput(raw: String): String {
    val t = raw.trim().removeSuffix("/")
    val m = Regex("^(?:https?://)?(?:www[.])?github[.]com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:[.]git)?(?:/.*)?$").find(t)
    return if (m != null) "${m.groupValues[1]}/${m.groupValues[2]}" else t
}

/** The "pending approval for this project", if any. */
fun List<Approval>.forProject(p: Project): Approval? = firstOrNull { it.subject == "project.deploy" && it.targetId == p.id && it.isPending }

class ProjectsViewModel(private val repos: Repositories) : ViewModel() {
    private val _github = MutableStateFlow<GithubStatus?>(null)
    val github: StateFlow<GithubStatus?> = _github.asStateFlow()
    private val _repos = MutableStateFlow<Loadable<List<GithubRepo>>>(Loadable.Loading)
    val githubRepos: StateFlow<Loadable<List<GithubRepo>>> = _repos.asStateFlow()
    private val _projects = MutableStateFlow<Loadable<List<Project>>>(Loadable.Loading)
    val projects: StateFlow<Loadable<List<Project>>> = _projects.asStateFlow()
    private val _pending = MutableStateFlow<List<Approval>>(emptyList())
    val pending: StateFlow<List<Approval>> = _pending.asStateFlow()
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    /** Project ids (or "plan" / "github") with an operation in flight. */
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _logs = MutableStateFlow<Pair<String, List<String>>?>(null)
    val logs: StateFlow<Pair<String, List<String>>?> = _logs.asStateFlow()
    val approvalController = ApprovalController(repos.approvals, viewModelScope) { refresh() }

    init {
        refresh()
        viewModelScope.launch { repos.projects.changes().collect { refreshProjects() } }
        viewModelScope.launch { repos.approvals.changes().collect { refreshPending() } }
    }

    fun refresh() { refreshGithub(); refreshProjects(); refreshPending() }

    private fun refreshGithub() {
        viewModelScope.launch {
            runCatching { repos.projects.githubStatus() }
                .onSuccess { _github.value = it; if (it.connected && _repos.value !is Loadable.Ready) loadRepos() }
                .onFailure { _message.value = it.userMessage() }
        }
    }
    private fun refreshProjects() { viewModelScope.launch { _projects.load { repos.projects.list() } } }
    private fun refreshPending() { viewModelScope.launch { runCatching { repos.approvals.list("pending") }.onSuccess { l -> _pending.value = l.filter { it.subject == "project.deploy" } } } }

    fun loadRepos() { viewModelScope.launch { _repos.load { repos.projects.githubRepos() } } }

    private fun run(key: String, done: String? = null, block: suspend () -> Unit) {
        if (key in _busy.value) return
        _busy.value = _busy.value + key
        viewModelScope.launch {
            runCatching { block() }.onSuccess { done?.let { m -> _message.value = m } }.onFailure { _message.value = it.userMessage() }
            _busy.value = _busy.value - key
            refreshProjects(); refreshPending()
        }
    }

    fun connect(token: String) {
        if (token.isBlank()) { _message.value = "Paste a GitHub personal access token first"; return }
        run("github", "GitHub connected") { _github.value = repos.projects.connectGithub(token); loadRepos() }
    }
    fun disconnect() = run("github", "GitHub disconnected") { repos.projects.disconnectGithub(); _github.value = GithubStatus(false); _repos.value = Loadable.Loading }

    /** Fetch + inspect the commit on the Pi, then ask for approval. Nothing runs yet. */
    fun plan(repoInput: String, ref: String, tunnel: Boolean, onPlanned: () -> Unit = {}) {
        val repo = parseRepoInput(repoInput)
        if (!isRepoName(repo)) { _message.value = "Enter the repository as owner/name or paste its GitHub URL"; return }
        run("plan", "Plan ready: review and approve it below") { repos.projects.plan(repo, ref.trim().ifBlank { null }, tunnel); onPlanned() }
    }

    fun start(p: Project) = run(p.id) { repos.projects.start(p.id) }
    fun stop(p: Project) = run(p.id, "${p.repo} stopped") { repos.projects.stop(p.id) }
    fun cancelPlan(p: Project) = run(p.id, "Plan cancelled") { repos.projects.cancelPlan(p.id) }
    fun remove(p: Project) = run(p.id, "${p.repo} removed") { repos.projects.remove(p.id) }
    fun openTunnel(p: Project) = run(p.id, "Public link ready") { repos.projects.openTunnel(p.id) }
    fun stopTunnel(p: Project) = run(p.id, "Public link closed") { p.tunnel?.let { repos.projects.stopTunnel(it.id) } }
    fun showLogs(p: Project) { viewModelScope.launch { runCatching { repos.projects.logs(p.id) }.onSuccess { _logs.value = p.id to it }.onFailure { _message.value = it.userMessage() } } }
    fun hideLogs() { _logs.value = null }
    fun dismiss() { _message.value = null }
}
