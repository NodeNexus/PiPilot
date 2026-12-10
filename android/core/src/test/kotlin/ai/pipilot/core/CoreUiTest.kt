package ai.pipilot.core

import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.MdBlock
import ai.pipilot.core.ui.load
import ai.pipilot.core.ui.parseMarkdown
import ai.pipilot.core.ui.loadOptional
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.repository.ApiException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    @Test fun parsesHeadingsListsCodeAndParagraphs() {
        val md = """
            # Status
            The Pi is **healthy**.
            CPU is fine.

            - memory 41%
            * temp `52°C`
            2) second step
            > note

            ```bash
            systemctl status nginx
              indented
            ```
        """.trimIndent()
        val b = parseMarkdown(md)
        assertEquals(MdBlock.Heading(1, "Status"), b[0])
        assertEquals(MdBlock.Paragraph("The Pi is **healthy**. CPU is fine."), b[1])
        assertEquals(MdBlock.Bullet("memory 41%"), b[2])
        assertEquals(MdBlock.Bullet("temp `52°C`"), b[3])
        assertEquals(MdBlock.Bullet("second step", 2), b[4])
        assertEquals(MdBlock.Quote("note"), b[5])
        assertEquals(MdBlock.Code("systemctl status nginx\n  indented", "bash"), b[6])
        assertEquals(7, b.size)
    }

    @Test fun unterminatedFenceKeepsRemainingLines() {
        val b = parseMarkdown("```\nline1\nline2")
        assertEquals(listOf(MdBlock.Code("line1\nline2", null)), b)
    }

    @Test fun crlfAndBlankInput() {
        assertTrue(parseMarkdown("").isEmpty())
        assertEquals(listOf(MdBlock.Paragraph("a b")), parseMarkdown("a\r\nb\r\n"))
    }
}

class LoadableTest {
    @Test fun loadSuccessThenFailureKeepsOldData() = runTest {
        val f = MutableStateFlow<Loadable<Int>>(Loadable.Loading)
        f.load { 1 }
        assertEquals(Loadable.Ready(1), f.value)
        f.load { throw ApiException(500, "X", "boom") }
        assertEquals(Loadable.Ready(1, refreshing = false), f.value)
    }

    @Test fun firstFailureShowsMessage() = runTest {
        val f = MutableStateFlow<Loadable<Int>>(Loadable.Loading)
        f.load { throw ApiException(0, "NETWORK", "Cannot reach the Pi: timeout") }
        assertEquals(Loadable.Failed("Cannot reach the Pi: timeout"), f.value)
    }

    @Test fun optionalPanels() = runTest {
        val f = MutableStateFlow<Loadable<String>?>(null)
        f.loadOptional { "x" }
        assertEquals(Loadable.Ready("x"), f.value)
        f.loadOptional { error("nope") }
        assertEquals(Loadable.Failed("nope"), f.value)
    }
}

class FormatTest {
    @Test fun missingDataIsNeverZero() {
        assertEquals("—", Fmt.pct(null)); assertEquals("—", Fmt.bytes(null)); assertEquals("—", Fmt.temp(null))
    }
    @Test fun units() {
        assertEquals("512 B", Fmt.bytes(512)); assertEquals("1.5 KiB", Fmt.bytes(1536)); assertEquals("3.8 GiB", Fmt.bytes(4_080_218_931L))
        assertEquals("8.0 Mb/s", Fmt.rate(1_000_000.0)); assertEquals("2d 3h", Fmt.duration(2 * 86400.0 + 3 * 3600)); assertEquals("41%", Fmt.pct(41.2))
    }
}
