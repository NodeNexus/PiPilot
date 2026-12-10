package ai.pipilot.feature.ai

import ai.pipilot.domain.model.ActiveTask
import ai.pipilot.domain.model.ChatMessage
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private fun ev(type: String, conv: String = "c1", task: String = "t1", block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject =
    buildJsonObject { put("type", type); put("conversationId", conv); put("taskId", task); block() }

class ChatStreamTest {
    @Test fun deltasAccumulateAndPersistedMessageClearsDraft() {
        var s = LiveTask()
        s = reduceStream(s, ev("task") { put("status", "running") }, "c1")
        s = reduceStream(s, ev("delta") { put("text", "CPU is ") }, "c1")
        s = reduceStream(s, ev("delta") { put("text", "12%.") }, "c1")
        assertEquals("CPU is 12%.", s.text); assertTrue(s.running)
        s = reduceStream(s, ev("message"), "c1")
        assertEquals("", s.text); assertEquals(1, s.messagesChanged)
        s = reduceStream(s, ev("task") { put("status", "completed") }, "c1")
        assertFalse(s.running)
    }

    @Test fun toolEventsUpdateInPlace() {
        var s = LiveTask(taskId = "t1", status = "running")
        s = reduceStream(s, ev("tool") { put("callId", "a"); put("name", "get_system_status"); put("status", "running") }, "c1")
        s = reduceStream(s, ev("tool") { put("callId", "a"); put("name", "get_system_status"); put("status", "succeeded"); put("durationMs", 12) }, "c1")
        assertEquals(1, s.tools.size); assertEquals("succeeded", s.tools[0].status); assertEquals(12L, s.tools[0].durationMs)
        assertEquals("Get system status", toolLabel(s.tools[0].name))
    }

    @Test fun otherConversationsAndNewTasksAreHandled() {
        var s = LiveTask(taskId = "t1", status = "running", text = "partial")
        s = reduceStream(s, ev("delta", conv = "other") { put("text", "x") }, "c1")
        assertEquals("partial", s.text)
        s = reduceStream(s, ev("task", task = "t2") { put("status", "queued") }, "c1")
        assertEquals("t2", s.taskId); assertEquals("", s.text)
    }

    @Test fun emergencyStopCancelsRunningTask() {
        val s = reduceStream(LiveTask(taskId = "t1", status = "running"), buildJsonObject { put("type", "emergency-stop"); put("active", true) }, "c1")
        assertEquals("cancelled", s.status); assertFalse(s.running)
    }
}

class AiViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun suggestionCreatesConversationAndSends() = runTest {
        val r = FakeRepositories()
        val vm = AiViewModel(r)
        vm.newConversation("How healthy is my Pi right now?")
        assertEquals("c1", vm.current.value?.id)
        assertTrue(r.calls.contains("send:c1:How healthy is my Pi right now?"))
        assertEquals("user", vm.messages.value.single().role)
        assertTrue(vm.live.value.running)
    }

    @Test fun streamingThenCompletionReloadsMessages() = runTest {
        val r = FakeRepositories()
        val vm = AiViewModel(r)
        vm.newConversation("hi")
        val t = vm.live.value.taskId!!
        r.realtime.emit("ai.stream", ev("delta", task = t) { put("text", "Hello") })
        assertEquals("Hello", vm.live.value.text)
        r.messagesValue["c1"]!! += ChatMessage("m2", "c1", "assistant", content = "Hello there", createdAt = 2)
        r.activeTask = null
        r.realtime.emit("ai.stream", ev("message", task = t))
        r.realtime.emit("ai.stream", ev("task", task = t) { put("status", "completed") })
        assertEquals(listOf("user", "assistant"), vm.messages.value.map { it.role })
        assertFalse(vm.live.value.running)
    }

    @Test fun cancelAndBlankInput() = runTest {
        val r = FakeRepositories()
        val vm = AiViewModel(r)
        vm.newConversation()
        vm.send("   ")
        assertTrue(r.calls.none { it.startsWith("send:") })
        vm.send("go"); vm.cancel()
        assertTrue(r.calls.contains("cancel:t1"))
    }

    @Test fun resumesActiveTaskWhenReopened() = runTest {
        val r = FakeRepositories()
        r.conversationsValue += ai.pipilot.domain.model.Conversation("c9", "dev-1", "old", 1, 1)
        r.activeTask = ActiveTask("t7", "running")
        val vm = AiViewModel(r)
        vm.open(vm.conversations.value.first())
        assertEquals("t7", vm.live.value.taskId); assertTrue(vm.live.value.running)
    }
}

class ModelPickerLogicTest {
    @get:Rule val main = MainDispatcherRule()
    private fun m(id: String, tokens: Long? = null, usable: Boolean = true, cool: Long? = null, unlimited: Boolean = false, key: Boolean = true, enabled: Boolean = true) =
        ai.pipilot.domain.model.AiModel(id, id.uppercase(), "$id-1", "h", enabled = enabled, usable = usable, keyConfigured = key, availableTokens = tokens, unlimited = unlimited, cooldownUntil = cool)

    @Test fun availabilityTextIsHonestAboutWhatIsKnown() {
        assertEquals("12.5k tokens left", modelStatusText(m("a", 12_500), 0))
        assertEquals("1.2M tokens left", modelStatusText(m("a", 1_200_000), 0))
        assertEquals("800 tokens left", modelStatusText(m("a", 800), 0))
        assertEquals("tokens not known yet", modelStatusText(m("a"), 0))
        assertEquals("unlimited (local)", modelStatusText(m("a", unlimited = true), 0))
        assertEquals("no API key", modelStatusText(m("a", key = false), 0))
        assertEquals("disabled", modelStatusText(m("a", enabled = false), 0))
        assertEquals("cooling down 30s", modelStatusText(m("a", cool = 31_000), 1_000))
    }

    @Test fun selectionDefaultsToThePisDefaultAndIsSentWithMessages() = runTest {
        val r = FakeRepositories()
        r.modelsValue = ai.pipilot.domain.model.AiModels("beta", listOf(m("alpha"), m("beta")))
        val vm = AiViewModel(r)
        vm.newConversation()
        assertEquals("beta", vm.selectedModel.value)            // follows the Pi's default until the user picks
        vm.selectModel("alpha")
        vm.send("hello")
        vm.selectModel(AUTO_MODEL)
        // wait for the first send to finish before sending again
        vm.send("again")
        assertEquals(listOf<String?>("alpha"), r.sentModels.take(1))
    }

    @Test fun unknownSelectionFallsBackToAuto() = runTest {
        val r = FakeRepositories()
        r.modelsValue = ai.pipilot.domain.model.AiModels("gone", listOf(m("alpha")))
        val vm = AiViewModel(r)
        assertEquals(AUTO_MODEL, vm.selectedModel.value)
    }
}
