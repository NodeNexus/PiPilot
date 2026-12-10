package ai.pipilot.feature.terminal

import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Base64

class TerminalEmulatorTest {
    @Test fun printsWrapsAndScrollsIntoScrollback() {
        val t = TerminalEmulator(5, 2)
        t.feed("abcdefg\r\nxy\r\nz")
        assertEquals(listOf("xy", "z"), (0..1).map(t::lineText))
        assertEquals("abcde", String(t.scrollback.first().map { it.ch }.toCharArray()))
        assertEquals(2, t.scrollback.size)
    }

    @Test fun cursorMovementAndErase() {
        val t = TerminalEmulator(10, 3)
        t.feed("hello\u001b[2;3Hx\u001b[1;1H\u001b[2K")
        assertEquals("", t.lineText(0)); assertEquals("  x", t.lineText(1))
        t.feed("\u001b[2J\u001b[Hok\u001b[3D!")
        assertEquals("!k", t.lineText(0))
    }

    @Test fun sgrColoursIncluding256AndTrueColour() {
        val t = TerminalEmulator(10, 1)
        t.feed("\u001b[1;31mR\u001b[0m\u001b[38;5;208mO\u001b[38;2;0;0;255mB\u001b[7mI")
        val row = t.lines()[0]
        assertEquals(1, row[0].fg); assertTrue(row[0].bold)
        assertEquals(208, row[1].fg); assertFalse(row[1].bold)
        assertEquals(TerminalEmulator.rgbTo256(0, 0, 255), row[2].fg)
        assertTrue(row[3].inverse)
    }

    @Test fun utf8SplitAcrossChunks() {
        val t = TerminalEmulator(10, 1)
        val bytes = "°C ✓".toByteArray(Charsets.UTF_8)
        t.feed(bytes.copyOfRange(0, 1)); t.feed(bytes.copyOfRange(1, bytes.size))
        assertEquals("°C ✓", t.lineText(0))
    }

    @Test fun alternateScreenRestoresMainScreen() {
        val t = TerminalEmulator(10, 2)
        t.feed("shell$ ")
        t.feed("\u001b[?1049h\u001b[Htop")
        assertEquals("top", t.lineText(0))
        t.feed("\u001b[?1049l")
        assertEquals("shell$", t.lineText(0))
    }

    @Test fun scrollRegionAndOscTitle() {
        val t = TerminalEmulator(4, 4)
        t.feed("\u001b]0;pi@host: ~\u0007")
        assertEquals("pi@host: ~", t.title)
        t.feed("a\r\nb\r\nc\r\nd")
        t.feed("\u001b[2;3r\u001b[3;1H\n")  // scroll only rows 2-3
        assertEquals(listOf("a", "c", "", "d"), (0..3).map(t::lineText))
    }

    @Test fun resizeKeepsCursorLine() {
        val t = TerminalEmulator(10, 5)
        t.feed("1\r\n2\r\n3\r\n4\r\n5")
        t.resize(8, 2)
        assertEquals(listOf("4", "5"), (0..1).map(t::lineText)); assertEquals(1, t.cursorY)
    }

    @Test fun ctrlKeys() { assertEquals("\u0003", Keys.ctrl('c')); assertEquals("\u001a", Keys.ctrl('Z')) }
}

class TerminalViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun openInputOutputResizeClose() = runTest {
        val r = FakeRepositories()
        val vm = TerminalViewModel(r)
        vm.resize(100, 30)
        vm.open()
        val open = r.realtime.sent.last()
        assertEquals(JsonPrimitive("terminal.open"), open["op"]); assertEquals(JsonPrimitive(100), open["cols"])
        r.realtime.framesFlow.emit(buildJsonObject { put("op", "terminal.opened"); put("sessionId", "s1"); put("idleTimeoutSec", 900) })
        assertEquals(TermStatus.Open("s1", 900), vm.status.value)
        r.realtime.framesFlow.emit(buildJsonObject { put("op", "terminal.output"); put("sessionId", "s1"); put("data", Base64.getEncoder().encodeToString("pi@pi:~$ ".toByteArray())) })
        r.realtime.framesFlow.emit(buildJsonObject { put("op", "terminal.output"); put("sessionId", "other"); put("data", Base64.getEncoder().encodeToString("x".toByteArray())) })
        assertEquals("pi@pi:~$", vm.emulator.lineText(0))
        vm.input("ls\r")
        val input = r.realtime.sent.last()
        assertEquals("ls\r", String(Base64.getDecoder().decode((input["data"] as JsonPrimitive).content)))
        vm.resize(90, 20)
        assertEquals(JsonPrimitive("terminal.resize"), r.realtime.sent.last()["op"])
        r.realtime.framesFlow.emit(buildJsonObject { put("op", "terminal.exit"); put("sessionId", "s1"); put("reason", "idle timeout") })
        assertEquals(TermStatus.Closed("idle timeout"), vm.status.value)
    }

    @Test fun disabledTerminalErrorIsShown() = runTest {
        val r = FakeRepositories()
        val vm = TerminalViewModel(r)
        vm.open()
        val ref = (r.realtime.sent.last()["id"] as JsonPrimitive).content
        r.realtime.framesFlow.emit(buildJsonObject { put("op", "error"); put("code", "TERMINAL_DISABLED"); put("message", "Terminal is disabled; enable it in Settings → Security"); put("ref", ref) })
        assertEquals(TermStatus.Idle, vm.status.value)
        assertTrue(vm.error.value!!.contains("disabled"))
    }

    @Test fun notConnected() = runTest {
        val r = FakeRepositories().apply { realtime.acceptSends = false }
        val vm = TerminalViewModel(r)
        vm.open()
        assertEquals("Not connected to the Pi", vm.error.value)
    }
}
