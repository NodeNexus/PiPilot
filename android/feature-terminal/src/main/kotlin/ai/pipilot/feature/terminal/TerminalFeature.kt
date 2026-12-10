package ai.pipilot.feature.terminal

import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.domain.repository.ConnectionState
import ai.pipilot.domain.repository.Repositories
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID

sealed interface TermStatus {
    data object Idle : TermStatus
    data object Opening : TermStatus
    data class Open(val sessionId: String, val idleTimeoutSec: Int?) : TermStatus
    data class Closed(val reason: String) : TermStatus
}

class TerminalViewModel(private val repos: Repositories) : ViewModel() {
    val emulator = TerminalEmulator(80, 24)
    private val _version = MutableStateFlow(0)
    /** Bumped on every screen change; the UI re-reads [emulator]. */
    val version: StateFlow<Int> = _version.asStateFlow()
    private val _status = MutableStateFlow<TermStatus>(TermStatus.Idle)
    val status: StateFlow<TermStatus> = _status.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    val connection: StateFlow<ConnectionState> = repos.realtime.state
    private var openRef: String? = null
    private var size = 80 to 24

    init {
        viewModelScope.launch {
            repos.realtime.frames.collect { f ->
                val op = (f["op"] as? JsonPrimitive)?.contentOrNull
                val sid = (f["sessionId"] as? JsonPrimitive)?.contentOrNull
                val current = (_status.value as? TermStatus.Open)?.sessionId
                when (op) {
                    "terminal.opened" -> if (_status.value == TermStatus.Opening) {
                        _status.value = TermStatus.Open(sid ?: return@collect, (f["idleTimeoutSec"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull())
                    }
                    "terminal.output" -> if (sid == current) {
                        val data = (f["data"] as? JsonPrimitive)?.contentOrNull ?: return@collect
                        emulator.feed(Base64.getDecoder().decode(data))
                        _version.value++
                    }
                    "terminal.exit" -> if (sid == current) _status.value = TermStatus.Closed((f["reason"] as? JsonPrimitive)?.contentOrNull ?: "closed")
                    "error" -> {
                        val ref = (f["ref"] as? JsonPrimitive)?.contentOrNull
                        if (ref != null && ref == openRef) {
                            _status.value = TermStatus.Idle
                            _error.value = (f["message"] as? JsonPrimitive)?.contentOrNull ?: "Could not open the terminal"
                        }
                    }
                }
            }
        }
        // A dropped WebSocket ends the server-side session.
        viewModelScope.launch {
            repos.realtime.state.collect { s -> if (s != ConnectionState.CONNECTED && _status.value is TermStatus.Open) _status.value = TermStatus.Closed("connection lost") }
        }
    }

    fun open() {
        if (_status.value == TermStatus.Opening || _status.value is TermStatus.Open) return
        val ref = UUID.randomUUID().toString()
        openRef = ref
        _error.value = null
        _status.value = TermStatus.Opening
        val ok = repos.realtime.send(buildJsonObject { put("op", "terminal.open"); put("id", ref); put("cols", size.first); put("rows", size.second) })
        if (!ok) { _status.value = TermStatus.Idle; _error.value = "Not connected to the Pi" }
    }

    fun input(text: String) {
        val s = _status.value as? TermStatus.Open ?: return
        val b64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        repos.realtime.send(buildJsonObject { put("op", "terminal.input"); put("sessionId", s.sessionId); put("data", b64) })
    }

    fun resize(cols: Int, rows: Int) {
        if (cols to rows == size) return
        size = cols to rows
        emulator.resize(cols, rows)
        _version.value++
        val s = _status.value as? TermStatus.Open ?: return
        repos.realtime.send(buildJsonObject { put("op", "terminal.resize"); put("sessionId", s.sessionId); put("cols", cols); put("rows", rows) })
    }

    fun close() {
        val s = _status.value as? TermStatus.Open ?: return
        repos.realtime.send(buildJsonObject { put("op", "terminal.close"); put("sessionId", s.sessionId) })
    }

    fun dismiss() { _error.value = null }
    override fun onCleared() { close() }
}

private const val SENTINEL = "​"

@Composable
fun TerminalScreen(vm: TerminalViewModel, onBack: (() -> Unit)? = null) {
    val status by vm.status.collectAsStateWithLifecycle()
    val err by vm.error.collectAsStateWithLifecycle()
    val version by vm.version.collectAsStateWithLifecycle()
    var ctrl by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(1))) }
    val focus = remember { FocusRequester() }
    val fontSize = 11.sp
    val measurer = rememberTextMeasurer()
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = fontSize, lineHeight = 14.sp)
    val density = LocalDensity.current

    fun send(s: String) {
        if (ctrl && s.length == 1 && s[0].isLetter()) { vm.input(Keys.ctrl(s[0])); ctrl = false } else vm.input(s)
    }

    Scaffold(containerColor = ai.pipilot.core.designsystem.PiTheme.colors.console, topBar = {
        PiTopBar("Terminal", subtitle = when (val s = status) {
            is TermStatus.Open -> vm.emulator.title ?: "pipilot@pi · idle timeout ${s.idleTimeoutSec ?: "?"} s"
            TermStatus.Opening -> "opening…"
            is TermStatus.Closed -> "closed: ${s.reason}"
            TermStatus.Idle -> "not connected"
        }, onBack = onBack) {
            when (status) {
                is TermStatus.Open -> TextButton(onClick = vm::close) { Text("Close", color = PiTheme.colors.critical) }
                is TermStatus.Closed, TermStatus.Idle -> TextButton(onClick = vm::open) { Text("Open") }
                else -> {}
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            err?.let { ErrorBanner(it, Modifier.padding(8.dp), onDismiss = vm::dismiss) }
            if (status == TermStatus.Idle && err == null) {
                EmptyState("Owner-only shell", body = "Runs as the unprivileged pipilot user inside the agent's sandbox (no root, read-only system). Sessions are audited and close when idle. Enable it in Settings first.",
                    action = { Button(onClick = vm::open) { Text("Open terminal") } })
                return@Column
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().background(ai.pipilot.core.designsystem.PiTheme.colors.console).padding(4.dp).clickable { focus.requestFocus() }) {
                val glyph = remember(fontSize) { measurer.measure("M", style) }
                val cw = with(density) { glyph.size.width.toDp() }
                val ch = with(density) { 14.sp.toDp() }
                val cols = (maxWidth / cw).toInt().coerceIn(20, 300)
                val rows = (maxHeight / ch).toInt().coerceIn(5, 200)
                LaunchedEffect(cols, rows) { vm.resize(cols, rows) }
                val lines = remember(version) { renderLines(vm.emulator) }
                Column(Modifier.horizontalScroll(rememberScrollState())) {
                    lines.forEach { Text(it, style = style, softWrap = false, maxLines = 1) }
                }
            }
            if (status is TermStatus.Open) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    KeyButton("Ctrl", active = ctrl) { ctrl = !ctrl }
                    listOf("Esc" to Keys.ESC, "Tab" to Keys.TAB, "^C" to Keys.CTRL_C, "^D" to Keys.CTRL_D, "^Z" to Keys.CTRL_Z, "^L" to Keys.CTRL_L,
                        "←" to Keys.LEFT, "↑" to Keys.UP, "↓" to Keys.DOWN, "→" to Keys.RIGHT, "Home" to Keys.HOME, "End" to Keys.END, "PgUp" to Keys.PGUP, "PgDn" to Keys.PGDN, "|" to "|", "~" to "~", "/" to "/", "-" to "-")
                        .forEach { (label, seq) -> KeyButton(label) { vm.input(seq); focus.requestFocus() } }
                }
                BasicTextField(
                    value = field,
                    onValueChange = { v ->
                        val t = v.text
                        when {
                            t.isEmpty() -> send("\u007f") // backspace on the sentinel
                            t.length > SENTINEL.length -> t.removePrefix(SENTINEL).replace("\n", "\r").let(::send)
                        }
                        field = TextFieldValue(SENTINEL, TextRange(1))
                    },
                    textStyle = TextStyle(color = Color.Transparent), cursorBrush = SolidColor(Color.Transparent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Send, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSend = { vm.input("\r") }),
                    modifier = Modifier.fillMaxWidth().height(1.dp).focusRequester(focus),
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else if (status is TermStatus.Closed) {
                Row(Modifier.padding(8.dp)) { StatusPill("session ended", Severity.Neutral) }
            }
        }
    }
}

@Composable
private fun KeyButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    Text(
        label, color = if (active) PiTheme.colors.background else PiTheme.colors.textPrimary, style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.background(if (active) PiTheme.colors.accent else PiTheme.colors.surfaceRaised).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp).size(width = 28.dp, height = 18.dp),
    )
}

/** Converts the emulator screen into styled lines (cursor drawn as an inverse cell). */
fun renderLines(emu: TerminalEmulator): List<AnnotatedString> = emu.lines().mapIndexed { y, row ->
    buildAnnotatedString {
        var x = 0
        while (x < row.size) {
            val cell = row[x]
            val isCursor = emu.cursorVisible && y == emu.cursorY && x == emu.cursorX
            var fg = Color(if (cell.fg >= 0) TerminalEmulator.color(cell.fg) else 0xFFE6E9EF)
            var bg = if (cell.bg >= 0) Color(TerminalEmulator.color(cell.bg)) else Color.Transparent
            if (cell.inverse xor isCursor) { val t = fg; fg = if (bg == Color.Transparent) ai.pipilot.core.designsystem.PiColors().console else bg; bg = t }
            withStyle(SpanStyle(color = fg, background = bg, fontWeight = if (cell.bold) FontWeight.Bold else null)) { append(cell.ch) }
            x++
        }
    }
}
