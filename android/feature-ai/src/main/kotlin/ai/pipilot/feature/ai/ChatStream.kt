package ai.pipilot.feature.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

data class ToolActivity(val callId: String, val name: String, val kind: String?, val status: String, val error: String? = null, val durationMs: Long? = null)

/** Live state of the task currently answering in one conversation, built from `ai.stream` events. */
data class LiveTask(
    val taskId: String? = null,
    val status: String? = null,
    val text: String = "",
    val tools: List<ToolActivity> = emptyList(),
    val error: String? = null,
    /** Set when a persisted message arrived: the UI reloads messages from the API. */
    val messagesChanged: Int = 0,
) {
    val running: Boolean get() = status == "queued" || status == "running"
}

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

/**
 * Pure reducer over `ai.stream` event payloads, filtered to one conversation.
 * Event types: task {status,error}, delta {text}, tool {callId,name,kind,status,error,durationMs}, message, emergency-stop.
 */
fun reduceStream(state: LiveTask, ev: JsonObject, conversationId: String): LiveTask {
    val type = ev.s("type") ?: return state
    if (type == "emergency-stop") {
        val active = (ev["active"] as? JsonPrimitive)?.contentOrNull == "true"
        return if (active && state.running) state.copy(status = "cancelled", error = "Emergency stop engaged") else state
    }
    if (ev.s("conversationId") != conversationId) return state
    val taskId = ev.s("taskId")
    // A new task replaces the previous live state.
    val base = if (taskId != null && taskId != state.taskId) LiveTask(taskId = taskId, messagesChanged = state.messagesChanged) else state
    return when (type) {
        "task" -> {
            val st = ev.s("status")
            base.copy(status = st, error = ev.s("error") ?: base.error, text = if (st == "running" && base.status == null) "" else base.text)
        }
        "delta" -> base.copy(text = base.text + (ev.s("text") ?: ""), status = base.status ?: "running")
        "tool" -> {
            val a = ToolActivity(ev.s("callId") ?: "?", ev.s("name") ?: "?", ev.s("kind"), ev.s("status") ?: "running", ev.s("error"), (ev["durationMs"] as? JsonPrimitive)?.longOrNull)
            val tools = if (base.tools.any { it.callId == a.callId }) base.tools.map { if (it.callId == a.callId) a else it } else base.tools + a
            base.copy(tools = tools)
        }
        // A persisted message supersedes the streamed draft text.
        "message" -> base.copy(text = "", messagesChanged = base.messagesChanged + 1)
        else -> base
    }
}

/** Human label for a tool name, e.g. `get_system_status` → "Get system status". */
fun toolLabel(name: String): String = name.replace('_', ' ').replaceFirstChar { it.uppercase() }
