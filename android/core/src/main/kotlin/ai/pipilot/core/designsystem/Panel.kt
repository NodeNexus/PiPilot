package ai.pipilot.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Titled panel: caps heading + optional trailing control, a rule, then the body. The standard container for dashboard sections. */
@Composable
fun Panel(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    PiCard(modifier, onClick = onClick, padding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = PiDims.panelPadding, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.weight(1f), maxLines = 1)
            trailing?.invoke()
        }
        HorizontalDivider(color = PiTheme.colors.outlineSubtle)
        Column(Modifier.fillMaxWidth().padding(PiDims.panelPadding), content = content)
    }
}

/** Page title block: title, optional subtitle and trailing actions. Used under the shell header. */
@Composable
fun PageHeader(title: String, modifier: Modifier = Modifier, subtitle: String? = null, actions: @Composable () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = PiTheme.colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

/** One labelled resource line: label, value, and a usage bar coloured by severity. */
@Composable
fun ResourceBar(label: String, value: String, fraction: Float?, severity: Severity, modifier: Modifier = Modifier, detail: String? = null) {
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MonoStyle, color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MonoStyle, color = if (severity == Severity.Neutral || severity == Severity.Healthy) PiTheme.colors.textSecondary else severity.color())
        }
        Spacer(Modifier.height(4.dp))
        LinearMeter(fraction ?: 0f, if (fraction == null) Severity.Neutral else severity)
        if (detail != null) Text(detail, style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Alias with the design-spec name: rectangular status badge. */
@Composable
fun StatusBadge(text: String, severity: Severity, modifier: Modifier = Modifier) = StatusPill(text, severity, modifier)

// ---- Data tables -------------------------------------------------------------------------------

/** Column definition for [TableHeader] / [TableRow]: weight is shared so header and cells align. */
data class Col(val title: String, val weight: Float = 1f)

@Composable
fun TableHeader(cols: List<Col>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().background(PiTheme.colors.backgroundAlt)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
            cols.forEach { Text(it.title.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textMuted, modifier = Modifier.weight(it.weight), maxLines = 1) }
        }
        HorizontalDivider(color = PiTheme.colors.outline)
    }
}

/** Compact table row (min 36dp) with a hairline separator; click optional. */
@Composable
fun TableRow(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Start, content = content,
        )
        HorizontalDivider(color = PiTheme.colors.outlineSubtle)
    }
}

/** A text cell for [TableRow]; pass the same weight as the matching [Col]. */
@Composable
fun RowScope.Cell(text: String, weight: Float = 1f, mono: Boolean = false, color: androidx.compose.ui.graphics.Color = PiTheme.colors.textPrimary) {
    Text(text, style = if (mono) MonoStyle else MaterialTheme.typography.bodyMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(weight).padding(end = 6.dp))
}

/** Right-aligned small fixed gap helper used between header chips. */
@Composable
fun HGap(w: Int = 8) = Spacer(Modifier.width(w.dp))
