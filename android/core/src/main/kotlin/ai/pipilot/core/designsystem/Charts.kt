package ai.pipilot.core.designsystem

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberBottom
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.core.cartesian.Zoom
import com.patrykandpatrick.vico.compose.common.ProvideVicoTheme
import com.patrykandpatrick.vico.compose.common.fill
import com.patrykandpatrick.vico.compose.m3.common.rememberM3VicoTheme
import com.patrykandpatrick.vico.core.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One series of (epochMillis, value) points. Nulls are skipped (no fabricated points). */
data class ChartSeries(val points: List<Pair<Long, Double>>, val color: Color)

/** Chart-ready data: integer x values (multiples of [unitMs] after [origin]) per series. */
internal data class ChartData(val origin: Long, val unitMs: Long, val series: List<Pair<List<Double>, List<Double>>>)

/** Candidate x units: 1 s … 1 h. The smallest one that keeps the chart at ≤ [MAX_STEPS] steps is used. */
private val UNITS = longArrayOf(1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000)
internal const val MAX_STEPS = 600

/**
 * Converts epoch-millisecond points into integer x values. Vico rejects x values with more than four
 * decimal places (it computes the GCD of x deltas), and raw timestamps divided into minutes produced
 * values like 0.0333833 that crashed the app. Points that land in the same bucket are merged (last wins).
 * Series with fewer than two distinct points are dropped.
 */
internal fun toChartData(series: List<List<Pair<Long, Double>>>): ChartData? {
    val usable = series.map { s -> s.filter { it.second.isFinite() }.sortedBy { it.first } }
    val all = usable.flatten()
    if (all.size < 2) return null
    val origin = all.minOf { it.first }
    val span = (all.maxOf { it.first } - origin).coerceAtLeast(0)
    val unit = UNITS.firstOrNull { span / it <= MAX_STEPS } ?: (span / MAX_STEPS + 1)
    val out = usable.map { s ->
        val byX = LinkedHashMap<Long, Double>()
        s.forEach { (ts, v) -> byX[Math.round((ts - origin).toDouble() / unit)] = v }
        byX.keys.map { it.toDouble() } to byX.values.toList()
    }
    return ChartData(origin, unit, out).takeIf { d -> d.series.any { it.first.size >= 2 } }
}

/** Time-series line chart (Vico) for real metric history. X values are whole multiples of a time unit. */
@Composable
fun TimeSeriesChart(
    series: List<ChartSeries>,
    modifier: Modifier = Modifier,
    height: Dp = 160.dp,
    yFormatter: (Double) -> String = { "%.0f".format(it) },
) {
    val data = remember(series) { toChartData(series.map { it.points }) }
    if (data == null) {
        EmptyState("Not enough history yet", body = "Samples are stored every minute.", modifier = modifier)
        return
    }
    val nonEmpty = series.zip(data.series).filter { it.second.first.size >= 2 }
    val producer = remember { CartesianChartModelProducer() }
    LaunchedEffect(data) {
        producer.runTransaction {
            lineSeries { nonEmpty.forEach { (_, xy) -> series(xy.first, xy.second) } }
        }
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val bottomFormatter = remember(data.origin, data.unitMs) {
        CartesianValueFormatter { _, x, _ -> timeFmt.format(Date(data.origin + (x * data.unitMs).toLong())) }
    }
    val startFormatter = remember { CartesianValueFormatter { _, y, _ -> yFormatter(y) } }
    val lines = nonEmpty.map { (s, _) ->
        LineCartesianLayer.rememberLine(
            fill = LineCartesianLayer.LineFill.single(fill(s.color)),
            areaFill = LineCartesianLayer.AreaFill.single(fill(s.color.copy(alpha = 0.16f))),
        )
    }
    // Without this Vico uses its own light-theme colours: black axis labels, invisible on this background.
    ProvideVicoTheme(rememberM3VicoTheme()) {
        CartesianChartHost(
            chart = rememberCartesianChart(
                rememberLineCartesianLayer(lineProvider = LineCartesianLayer.LineProvider.series(lines)),
                startAxis = VerticalAxis.rememberStart(valueFormatter = startFormatter),
                bottomAxis = HorizontalAxis.rememberBottom(valueFormatter = bottomFormatter),
            ),
            modelProducer = producer,
            scrollState = rememberVicoScrollState(scrollEnabled = false),
            zoomState = rememberVicoZoomState(zoomEnabled = false, initialZoom = Zoom.Content, minZoom = Zoom.Content),
            modifier = modifier.fillMaxWidth().height(height),
        )
    }
}
