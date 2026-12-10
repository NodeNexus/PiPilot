package ai.pipilot.feature.settings

import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun providerUrlRules() {
        assertTrue(validProviderUrl("https://api.openai.com/v1"))
        assertTrue(validProviderUrl("http://127.0.0.1:11434/v1"))
        assertTrue(validProviderUrl("http://localhost:8080"))
        assertFalse(validProviderUrl("http://api.example.com/v1"))
        assertFalse(validProviderUrl("ftp://x"))
        assertFalse(validProviderUrl("https://"))
    }

    @Test fun apiKeyIsSentButNeverKeptInState() = runTest {
        val r = FakeRepositories()
        val vm = SettingsViewModel(r)
        vm.setApiKey("sk-test-1234567890")
        assertEquals("apikey:18", r.calls.single())
        assertFalse(vm.state.value.toString().contains("sk-test"))
        vm.set("terminal.enabled", JsonPrimitive(true))
        vm.emergencyStop(true)
        assertTrue(r.calls.containsAll(listOf("set:terminal.enabled=true", "estop:true")))
    }
}

class ModelSettingsTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun modelIdsAreSlugsAndUnique() {
        assertEquals("groq", slugModelId("Groq", emptySet()))
        assertEquals("groq-2", slugModelId("Groq", setOf("groq")))
        assertEquals("groq-3", slugModelId("Groq!", setOf("groq", "groq-2")))
        assertEquals("open-router-free", slugModelId("  Open Router / Free ", emptySet()))
        assertEquals("model", slugModelId("???", emptySet()))
        assertTrue(slugModelId("x".repeat(80), emptySet()).length <= 32)
    }

    @Test fun addingAModelSavesTheListThenStoresItsKeyWithoutKeepingIt() = runTest {
        val r = FakeRepositories()
        val vm = SettingsViewModel(r)
        val state = (vm.state.value as ai.pipilot.core.ui.Loadable.Ready).data
        vm.addModel(state, "Groq", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b", 200_000L, "gsk_test_0123456789")
        assertEquals(2, r.calls.size)
        assertTrue(r.calls[0].startsWith("set:ai.models=["))
        assertTrue(r.calls[0].contains("\"id\":\"groq\"") && r.calls[0].contains("\"dailyTokens\":200000"))
        assertFalse("key must not be part of the settings value", r.calls[0].contains("gsk_"))
        assertEquals("modelkey:groq:19", r.calls[1])
        assertFalse(vm.state.value.toString().contains("gsk_"))
    }
}
