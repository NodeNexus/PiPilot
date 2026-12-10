package ai.pipilot.core.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class Severity { Healthy, Warning, Critical, Info, Neutral }

@Composable
fun Severity.color(): Color = when (this) {
    Severity.Healthy -> PiTheme.colors.healthy
    Severity.Warning -> PiTheme.colors.warning
    Severity.Critical -> PiTheme.colors.critical
    Severity.Info -> PiTheme.colors.info
    Severity.Neutral -> PiTheme.colors.textMuted
}

/** Severity for a percentage with warning/critical thresholds. */
fun severityFor(value: Double?, warn: Double, crit: Double): Severity = when {
    value == null -> Severity.Neutral
    value >= crit -> Severity.Critical
    value >= warn -> Severity.Warning
    else -> Severity.Healthy
}

@Composable
fun PiCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: PaddingValues = PaddingValues(PiDims.panelPadding),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(PiDims.radiusMd)
    Column(
        modifier
            .clip(shape)
            .background(PiTheme.colors.surface)
            .border(1.dp, PiTheme.colors.outlineSubtle, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding),
        content = content,
    )
}

@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
    androidx.compose.material3.HorizontalDivider(color = PiTheme.colors.outlineSubtle, modifier = Modifier.padding(bottom = 6.dp))
}

@Composable
fun StatusDot(severity: Severity, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    Box(modifier.size(size).clip(CircleShape).background(severity.color()))
}

@Composable
fun StatusPill(text: String, severity: Severity, modifier: Modifier = Modifier) {
    val c = severity.color()
    Row(
        modifier.clip(RoundedCornerShape(PiDims.radiusSm)).background(c.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(severity, size = 6.dp)
        Spacer(Modifier.width(5.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = c, maxLines = 1)
    }
}

/** Compact metric tile: label, big monospace value, optional subtitle and bar. */
@Composable
fun MetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    fraction: Float? = null,
    severity: Severity = Severity.Neutral,
    icon: ImageVector? = null,
) {
    PiCard(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, tint = PiTheme.colors.textSecondary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(label.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textSecondary)
        }
        Spacer(Modifier.height(6.dp))
        Text(value, style = MetricStyle, color = if (severity == Severity.Neutral || severity == Severity.Healthy) PiTheme.colors.textPrimary else severity.color(), maxLines = 1)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (fraction != null) {
            Spacer(Modifier.height(8.dp))
            LinearMeter(fraction, severity)
        }
    }
}

@Composable
fun LinearMeter(fraction: Float, severity: Severity, modifier: Modifier = Modifier, height: Dp = 6.dp) {
    val animated by animateFloatAsState(fraction.coerceIn(0f, 1f), label = "meter")
    val track = PiTheme.colors.outlineSubtle
    val fill = if (severity == Severity.Neutral) PiTheme.colors.accent else severity.color()
    Canvas(modifier.fillMaxWidth().height(height)) {
        val r = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx())
        drawRoundRect(track, cornerRadius = r)
        drawRoundRect(fill, size = Size(size.width * animated, size.height), cornerRadius = r)
    }
}

/** Ring gauge for percentages. */
@Composable
fun RingGauge(fraction: Float?, label: String, value: String, severity: Severity, modifier: Modifier = Modifier, diameter: Dp = 86.dp) {
    val animated by animateFloatAsState((fraction ?: 0f).coerceIn(0f, 1f), label = "ring")
    val track = PiTheme.colors.outline
    val fill = if (fraction == null) track else severity.color()
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(diameter), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 8.dp.toPx()
                val inset = stroke / 2
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(track, 135f, 270f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
                drawArc(fill, 135f, 270f * animated, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            }
            Text(value, style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoStyle.fontFamily), color = PiTheme.colors.textPrimary)
        }
        Text(label.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textSecondary)
    }
}

@Composable
fun KeyValueRow(key: String, value: String, modifier: Modifier = Modifier, mono: Boolean = true) {
    Row(modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(key, style = MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.weight(0.42f))
        Text(value, style = if (mono) MonoStyle else MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textPrimary, modifier = Modifier.weight(0.58f))
    }
}

@Composable
fun LoadingState(modifier: Modifier = Modifier, message: String = "Loading…") {
    Column(modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = PiTheme.colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(12.dp))
        Text(message, color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun EmptyState(title: String, modifier: Modifier = Modifier, body: String? = null, icon: ImageVector = Icons.Outlined.Inbox, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = PiTheme.colors.textMuted, modifier = Modifier.size(36.dp))
        Spacer(Modifier.height(10.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
        if (body != null) Text(body, style = MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))
        if (action != null) { Spacer(Modifier.height(12.dp)); action() }
    }
}

@Composable
fun ErrorState(message: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    EmptyState(
        title = "Something went wrong",
        body = message,
        icon = Icons.Outlined.ErrorOutline,
        modifier = modifier,
        action = onRetry?.let { { OutlinedButton(onClick = it) { Text("Retry") } } },
    )
}

/** Inline error banner used above content. */
@Composable
fun ErrorBanner(message: String, modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(PiDims.radiusSm)).background(PiTheme.colors.critical.copy(alpha = 0.12f)).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.ErrorOutline, null, tint = PiTheme.colors.critical, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(message, color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        if (onDismiss != null) TextButton(onClick = onDismiss) { Text("Dismiss") }
    }
}

/** Confirmation dialog for destructive or sensitive operations. */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PiTheme.colors.surface,
        title = { Text(title) },
        text = { Text(message, color = PiTheme.colors.textSecondary) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (destructive) ButtonDefaults.buttonColors(containerColor = PiTheme.colors.critical) else ButtonDefaults.buttonColors(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PiTopBar(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    TopAppBar(
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, maxLines = 1)
            }
        },
        navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        actions = { actions() },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = PiTheme.colors.background, navigationIconContentColor = PiTheme.colors.textSecondary, actionIconContentColor = PiTheme.colors.textSecondary, titleContentColor = PiTheme.colors.textPrimary),
    )
}

@Composable
fun MonoText(text: String, modifier: Modifier = Modifier, color: Color = PiTheme.colors.textPrimary, weight: FontWeight? = null) {
    Text(text, style = MonoStyle.copy(fontWeight = weight), color = color, modifier = modifier)
}
