package ai.pipilot.feature.files

import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.DirListing
import ai.pipilot.domain.model.FileContent
import ai.pipilot.domain.model.FileEntry
import ai.pipilot.domain.model.FileRoot
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Joins a directory and a child name into a root-relative path. Pure: unit-tested. */
fun joinPath(dir: String, name: String): String = if (dir.isBlank() || dir == ".") name else "${dir.trimEnd('/')}/$name"
fun parentPath(path: String): String = path.trimEnd('/').substringBeforeLast('/', "")

data class OpenFile(val content: FileContent, val draft: String, val editable: Boolean) { val dirty get() = editable && draft != content.content }

class FilesViewModel(private val repos: Repositories) : ViewModel() {
    private val _roots = MutableStateFlow<Loadable<List<FileRoot>>>(Loadable.Loading)
    val roots: StateFlow<Loadable<List<FileRoot>>> = _roots.asStateFlow()
    private val _root = MutableStateFlow<FileRoot?>(null)
    val root: StateFlow<FileRoot?> = _root.asStateFlow()
    private val _dir = MutableStateFlow<Loadable<DirListing>>(Loadable.Loading)
    val dir: StateFlow<Loadable<DirListing>> = _dir.asStateFlow()
    private val _path = MutableStateFlow("")
    val path: StateFlow<String> = _path.asStateFlow()
    private val _open = MutableStateFlow<OpenFile?>(null)
    val open: StateFlow<OpenFile?> = _open.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init { loadRoots() }

    fun loadRoots() {
        viewModelScope.launch {
            _roots.load { repos.files.roots() }
            if (_root.value == null) _roots.value.valueOrNull?.firstOrNull()?.let { selectRoot(it) }
        }
    }

    fun selectRoot(r: FileRoot) { _root.value = r; navigate("") }

    fun navigate(p: String) {
        val r = _root.value ?: return
        _path.value = p
        viewModelScope.launch { _dir.load { repos.files.list(r.name, p) } }
    }

    fun refresh() = navigate(_path.value)
    fun up() = navigate(parentPath(_path.value))
    val writable: Boolean get() = _root.value?.mode == "rw"

    fun openFile(e: FileEntry) {
        val r = _root.value ?: return
        viewModelScope.launch {
            runCatching { repos.files.read(r.name, e.path) }
                .onSuccess { _open.value = OpenFile(it, it.content, editable = writable && it.encoding == "utf8") }
                .onFailure { _message.value = it.userMessage() }
        }
    }

    fun edit(text: String) { _open.value = _open.value?.copy(draft = text) }
    fun closeFile() { _open.value = null }

    fun save() {
        val r = _root.value ?: return
        val f = _open.value ?: return
        viewModelScope.launch {
            runCatching {
                repos.files.write(r.name, f.content.path, f.draft, f.content.sha256)
                repos.files.read(r.name, f.content.path)
            }.onSuccess { _open.value = OpenFile(it, it.content, f.editable); _message.value = "Saved ${f.content.path}" }
                .onFailure { _message.value = it.userMessage() }
        }
    }

    private fun op(label: String, block: suspend (String) -> Unit) {
        val r = _root.value ?: return
        viewModelScope.launch { runCatching { block(r.name) }.onSuccess { _message.value = label; refresh() }.onFailure { _message.value = it.userMessage() } }
    }

    fun mkdir(name: String) = op("Created $name") { repos.files.mkdir(it, joinPath(_path.value, name)) }
    fun rename(e: FileEntry, newName: String) = op("Renamed to $newName") { repos.files.rename(it, e.path, joinPath(parentPath(e.path), newName)) }
    fun delete(e: FileEntry, confirm: String) = op("Deleted ${e.name}") { repos.files.delete(it, e.path, confirm) }
    fun upload(name: String, bytes: ByteArray) = op("Uploaded $name") { repos.files.upload(it, joinPath(_path.value, name), bytes, overwrite = false) }

    suspend fun download(e: FileEntry): ByteArray? {
        val r = _root.value ?: return null
        return runCatching { repos.files.download(r.name, e.path) }.onFailure { _message.value = it.userMessage() }.getOrNull()
    }

    fun note(m: String) { _message.value = m }
    fun dismiss() { _message.value = null }
}

@Composable
fun FilesScreen(vm: FilesViewModel, onBack: (() -> Unit)? = null) {
    val open by vm.open.collectAsStateWithLifecycle()
    if (open != null) { EditorScreen(vm, open!!); return }
    val roots by vm.roots.collectAsStateWithLifecycle()
    val root by vm.root.collectAsStateWithLifecycle()
    val dir by vm.dir.collectAsStateWithLifecycle()
    val path by vm.path.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var newFolder by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<FileEntry?>(null) }
    var deleting by remember { mutableStateOf<FileEntry?>(null) }
    var downloading by remember { mutableStateOf<FileEntry?>(null) }

    BackHandler(enabled = path.isNotEmpty()) { vm.up() }

    val uploader = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val (name, bytes) = withContext(Dispatchers.IO) {
                val n = ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "upload.bin"
                n to (ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0))
            }
            if (bytes.size > 50 * 1024 * 1024) vm.note("File too large (max 50 MiB)") else vm.upload(name, bytes)
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val e = downloading
        downloading = null
        if (uri != null && e != null) scope.launch {
            val bytes = vm.download(e) ?: return@launch
            withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
            vm.note("Downloaded ${e.name} (${Fmt.bytes(bytes.size)})")
        }
    }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Files", subtitle = root?.let { "${it.name}:/$path" }, onBack = if (path.isNotEmpty()) vm::up else onBack) {
            if (root?.mode == "rw") {
                IconButton(onClick = { newFolder = true }) { Icon(Icons.Outlined.CreateNewFolder, "New folder") }
                IconButton(onClick = { uploader.launch("*/*") }) { Icon(Icons.Outlined.Upload, "Upload") }
            }
        }
    }) { pad ->
        LoadableContent(roots, onRetry = vm::loadRoots, modifier = Modifier.padding(pad)) { rs ->
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    rs.forEach { r -> FilterChip(selected = root?.name == r.name, onClick = { vm.selectRoot(r) }, label = { Text("${r.name}${if (r.mode == "ro") " (read-only)" else ""}") }) }
                }
                msg?.let { ErrorBanner(it, onDismiss = vm::dismiss) }
                if (rs.isEmpty()) { EmptyState("No file roots configured", body = "Add roots to files.roots in the agent config."); return@Column }
                LoadableContent(dir, onRetry = vm::refresh, onRefresh = vm::refresh) { d ->
                    if (d.entries.isEmpty()) EmptyState("Empty folder")
                    else LazyColumn(Modifier.fillMaxSize()) {
                        items(d.entries.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() })), key = { it.path }) { e ->
                            EntryRow(e, writable = root?.mode == "rw",
                                onClick = { if (e.isDir) vm.navigate(e.path) else vm.openFile(e) },
                                onRename = { renaming = e }, onDelete = { deleting = e },
                                onDownload = { downloading = e; saver.launch(e.name) })
                        }
                    }
                }
            }
        }
    }

    if (newFolder) TextPrompt("New folder", "Name", "", onDone = { vm.mkdir(it); newFolder = false }, onDismiss = { newFolder = false })
    renaming?.let { e -> TextPrompt("Rename ${e.name}", "New name", e.name, onDone = { vm.rename(e, it); renaming = null }, onDismiss = { renaming = null }) }
    deleting?.let { e ->
        var typed by remember(e) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = PiTheme.colors.surfaceRaised,
            title = { Text("Delete ${e.name}?") },
            text = {
                Column {
                    Text(if (e.isDir) "The folder and everything in it will be permanently deleted." else "The file will be permanently deleted.", color = PiTheme.colors.textSecondary)
                    OutlinedTextField(typed, { typed = it }, label = { Text("Type ${e.name} to confirm") }, singleLine = true, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { Button(onClick = { vm.delete(e, typed); deleting = null }, enabled = typed == e.name, colors = ButtonDefaults.buttonColors(containerColor = PiTheme.colors.critical)) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } })
    }
}

@Composable
private fun EntryRow(e: FileEntry, writable: Boolean, onClick: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit, onDownload: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (e.isDir) Icons.Outlined.Folder else Icons.Outlined.Description, null, tint = if (e.isDir) PiTheme.colors.accent else PiTheme.colors.textSecondary)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(e.name, color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodyLarge)
            Text(listOfNotNull(if (e.isDir) null else Fmt.bytes(e.size), Fmt.dateTime(e.mtime.toLong()), e.mode).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
        }
        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (!e.isDir) DropdownMenuItem(text = { Text("Download") }, onClick = { menu = false; onDownload() })
            if (writable) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Delete", color = PiTheme.colors.critical) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun TextPrompt(title: String, label: String, initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = PiTheme.colors.surfaceRaised, title = { Text(title) },
        text = { OutlinedTextField(v, { v = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onDone(v.trim()) }, enabled = v.isNotBlank() && !v.contains('/')) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun EditorScreen(vm: FilesViewModel, f: OpenFile) {
    val msg by vm.message.collectAsStateWithLifecycle()
    var confirmClose by remember { mutableStateOf(false) }
    val close = { if (f.dirty) confirmClose = true else vm.closeFile() }
    BackHandler { close() }
    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar(f.content.path.substringAfterLast('/'), subtitle = "${Fmt.bytes(f.content.size)} · sha ${f.content.sha256.take(10)}", onBack = close) {
            if (f.editable) IconButton(onClick = vm::save, enabled = f.dirty) { Icon(Icons.Outlined.Save, "Save", tint = if (f.dirty) PiTheme.colors.accent else PiTheme.colors.textMuted) }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 12.dp)) {
            msg?.let { ErrorBanner(it, onDismiss = vm::dismiss) }
            Row(Modifier.padding(vertical = 4.dp)) {
                StatusPill(if (f.editable) (if (f.dirty) "modified" else "editable") else if (f.content.encoding == "utf8") "read-only" else "binary", if (f.dirty) Severity.Warning else Severity.Neutral)
            }
            if (f.content.encoding != "utf8") {
                EmptyState("Binary file", body = "Use Download to save it on this phone.")
            } else {
                BasicTextField(
                    value = f.draft, onValueChange = { if (f.editable) vm.edit(it) }, readOnly = !f.editable,
                    textStyle = MonoStyle.copy(color = PiTheme.colors.textPrimary), cursorBrush = SolidColor(PiTheme.colors.accent),
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                )
            }
        }
    }
    if (confirmClose) AlertDialog(onDismissRequest = { confirmClose = false }, containerColor = PiTheme.colors.surfaceRaised,
        title = { Text("Discard changes?") }, text = { Text("Your edits have not been saved.") },
        confirmButton = { TextButton(onClick = { confirmClose = false; vm.closeFile() }) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("Keep editing") } })
}
