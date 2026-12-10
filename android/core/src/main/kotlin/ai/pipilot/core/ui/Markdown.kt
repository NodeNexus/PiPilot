package ai.pipilot.core.ui

import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.PiTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** Blocks of the small Markdown subset the assistant uses. */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Bullet(val text: String, val ordered: Int? = null) : MdBlock
    data class Code(val code: String, val lang: String?) : MdBlock
    data class Quote(val text: String) : MdBlock
}

/** Parses headings, lists, fenced code, quotes and paragraphs. Pure: unit-tested. */
fun parseMarkdown(src: String): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    val lines = src.replace("\r\n", "\n").split('\n')
    var i = 0
    val para = StringBuilder()
    fun flush() { if (para.isNotBlank()) out += MdBlock.Paragraph(para.toString().trim()); para.clear() }
    while (i < lines.size) {
        val line = lines[i]
        val t = line.trimStart()
        when {
            t.startsWith("```") -> {
                flush()
                val lang = t.removePrefix("```").trim().ifEmpty { null }
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) { code.appendLine(lines[i]); i++ }
                out += MdBlock.Code(code.toString().trimEnd('\n'), lang)
            }
            Regex("^#{1,6} ").containsMatchIn(t) -> { flush(); val level = t.takeWhile { it == '#' }.length; out += MdBlock.Heading(level, t.drop(level).trim()) }
            Regex("^[-*+] ").containsMatchIn(t) -> { flush(); out += MdBlock.Bullet(t.drop(2).trim()) }
            Regex("^\\d+[.)] ").containsMatchIn(t) -> { flush(); val n = t.takeWhile { it.isDigit() }; out += MdBlock.Bullet(t.drop(n.length + 2).trim(), n.toInt()) }
            t.startsWith("> ") -> { flush(); out += MdBlock.Quote(t.drop(2)) }
            t.isBlank() -> flush()
            else -> { if (para.isNotEmpty()) para.append(' '); para.append(t) }
        }
        i++
    }
    flush()
    return out
}

/** Inline: **bold**, *italic*, `code`. */
fun inlineMarkdown(text: String, codeColor: Color, codeBg: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) && text.indexOf("**", i + 2) > i -> {
                val end = text.indexOf("**", i + 2)
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(text.substring(i + 2, end)) }
                i = end + 2
            }
            text[i] == '`' && text.indexOf('`', i + 1) > i -> {
                val end = text.indexOf('`', i + 1)
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = codeColor, background = codeBg)) { append(text.substring(i + 1, end)) }
                i = end + 1
            }
            (text[i] == '*' || text[i] == '_') && i + 1 < text.length && text[i + 1] != ' ' && text.indexOf(text[i], i + 1) > i + 1 -> {
                val end = text.indexOf(text[i], i + 1)
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text.substring(i + 1, end)) }
                i = end + 1
            }
            else -> { append(text[i]); i++ }
        }
    }
}

@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier) {
    val blocks = remember(markdown) { parseMarkdown(markdown) }
    val c = PiTheme.colors
    SelectionContainer {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (b in blocks) when (b) {
                is MdBlock.Heading -> Text(
                    inlineMarkdown(b.text, c.accent, c.surfaceRaised),
                    style = if (b.level <= 2) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    color = c.textPrimary, modifier = Modifier.padding(top = 4.dp),
                )
                is MdBlock.Paragraph -> Text(inlineMarkdown(b.text, c.accent, c.surfaceRaised), style = MaterialTheme.typography.bodyMedium, color = c.textPrimary)
                is MdBlock.Bullet -> Row {
                    Text(if (b.ordered != null) "${b.ordered}. " else "•  ", color = c.accent, style = MaterialTheme.typography.bodyMedium)
                    Text(inlineMarkdown(b.text, c.accent, c.surfaceRaised), style = MaterialTheme.typography.bodyMedium, color = c.textPrimary)
                }
                is MdBlock.Quote -> Text(inlineMarkdown(b.text, c.accent, c.surfaceRaised), style = MaterialTheme.typography.bodyMedium, color = c.textSecondary, modifier = Modifier.padding(start = 8.dp))
                is MdBlock.Code -> Text(
                    b.code, style = MonoStyle, color = c.textPrimary,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.background)
                        .horizontalScroll(rememberScrollState()).padding(10.dp),
                )
            }
        }
    }
}
