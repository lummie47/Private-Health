package local.health.phone

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import local.health.analytics.*
import local.health.model.Series
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*

@Composable
private fun valueText(value: Double?, kind: Series): String {
    if (value == null) return "—"
    if (kind == Series.SLEEP) {
        val minutes = value.roundToLong()
        return label(R.string.duration,minutes/60,minutes%60)
    }
    val number = java.text.NumberFormat.getNumberInstance(russian).apply { maximumFractionDigits = 1 }
    return number.format(value) + " " + label(kind.total?.displayUnit() ?: R.string.bpm)
}

// Subtract what the two labels show, including the same rounding rule.
internal fun displayedDifference(current: Double, base: Double, type: Series): Double {
    if (type==Series.SLEEP) return (current.roundToLong()-base.roundToLong()).toDouble()
    val decimal = java.text.NumberFormat.getNumberInstance(java.util.Locale.ROOT).apply {
        isGroupingUsed=false
        maximumFractionDigits=1
    }
    return decimal.format(current).toBigDecimal().subtract(decimal.format(base).toBigDecimal()).toDouble()
}

/** Held by the range, not by the lazily composed graph. No readings are retained here. */
internal class ChartPosition(size: Int, latest: Int) {
    val sizes = listOf(size,90,30,14,7).filter { it<=size }.distinct()
    val zoom = mutableIntStateOf(0)
    val selected = mutableIntStateOf(latest.coerceIn(0,size-1))
    val eventAt = mutableStateOf<Instant?>(null)
    val showEvents = mutableStateOf(true)
    val reference = mutableStateOf<Int?>(null)
    val start = mutableIntStateOf(0)

    fun zoomBy(delta: Int) {
        val target=(zoom.intValue+delta).coerceIn(sizes.indices)
        if (target==zoom.intValue) return
        zoom.intValue=target
        val width=sizes[target]
        start.intValue=(selected.intValue-width/2).coerceIn(0,sizes.first()-width)
    }
}

@Composable
internal fun rememberChartPosition(trend: Trend, type: Series, window: ChartWindow) =
    remember(type,window,trend.buckets.size) {
        ChartPosition(trend.buckets.size,trend.buckets.indexOfLast { it.value!=null })
    }

@Composable
internal fun TrendPanel(trend: Trend, type: Series, window: ChartWindow, edit: ((LocalDate) -> Unit)?,
                        position: ChartPosition = rememberChartPosition(trend,type,window),
                        events: List<ActivityPoint> = emptyList(),
                        openDay: ((LocalDate) -> Unit)? = null, demo: Boolean = edit==null) {
    val bins = trend.buckets
    val heart = type == Series.PULSE || type == Series.SPOT
    val hourly = window.days == 1 && type != Series.SLEEP
    val colors = MaterialTheme.colorScheme
    val accent = when(type) {
        Series.SLEEP -> if (isSystemInDarkTheme()) Color(0xFFB7A7FF) else Color(0xFF6950AF)
        Series.STEPS,Series.DISTANCE,Series.ELEVATION,Series.FLOORS,Series.CALORIES -> colors.primary
        else -> if (isSystemInDarkTheme()) Color(0xFFFF98AA) else Color(0xFFB63857)
    }
    val sizes = position.sizes
    val zoom by position.zoom
    var selected by position.selected
    val width = sizes[zoom]
    var start by position.start
    fun select(index: Int) {
        selected = index.coerceIn(bins.indices)
        start = start.coerceIn((selected-width+1).coerceAtLeast(0),selected.coerceAtMost(bins.size-width))
    }
    fun stamp(ms: Long, pattern: String) = Instant.ofEpochMilli(ms).atZone(window.zone)
        .format(DateTimeFormatter.ofPattern(pattern,russian))
    fun axis(i: Int) = stamp(bins[i].start,if (hourly) "HH:mm" else "dd.MM")
    var reference by position.reference
    val anchor = reference?.let { bins.getOrNull(it) }
    val baseline = anchor?.value
    val marker = if (isSystemInDarkTheme()) Color(0xFFFFCF87) else Color(0xFF885211)
    val bucket = bins[selected]
    val overlay=hourly && heart && events.isNotEmpty()
    val visible=bins.subList(start,start+width)
    val active=if (overlay) {
        val inHour=events.filter { it.at.toEpochMilli() in bucket.start until bucket.end }
        inHour.firstOrNull { it.at==position.eventAt.value } ?: inHour.firstOrNull()
    } else null
    val date = Instant.ofEpochMilli(bucket.start).atZone(window.zone).toLocalDate()
    val title = if (hourly) stamp(bucket.start,"HH:mm") + " – " + stamp(bucket.end,"HH:mm") +
        (if (bins.size != 24) " " + stamp(bucket.start,"XXX") else "") else dateLabel(date)
    val hit = valueText(bucket.value,type)
    val stepLast = bins.lastOrNull { it.value != null }
    Panel {
        val aggregate = if (type.total != null && hourly) stepLast?.value else trend.mean
        Note(label(when {
            heart -> R.string.mean_pulse
            type == Series.SLEEP -> R.string.mean_sleep
            hourly -> R.string.last_total
            type.total?.activityTotal==true -> R.string.activity_average
            else -> R.string.mean_steps
        }))
        Text(valueText(aggregate,type),color=accent,style=MaterialTheme.typography.headlineMedium,
            fontWeight=FontWeight.Bold)
        if (heart && trend.count>0) Note(label(R.string.spread,valueText(trend.min,type),valueText(trend.max,type)))
        val present = bins.count { it.value != null }
        Note(label(if (hourly) R.string.hour_count else R.string.day_count,present,bins.size))
        if (sizes.size>1) Row(verticalAlignment=Alignment.CenterVertically) {
            val less = label(R.string.zoom_out)
            val more = label(R.string.zoom_in)
            IconButton(onClick={ position.zoomBy(-1) },enabled=zoom>0,modifier=Modifier.semantics { contentDescription=less }) {
                Text("−",style=MaterialTheme.typography.titleLarge)
            }
            Text(label(if (hourly) R.string.hours else R.string.days,width),modifier=Modifier.weight(1f),
                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
            IconButton(onClick={ position.zoomBy(1) },enabled=zoom<sizes.lastIndex,modifier=Modifier.semantics { contentDescription=more }) {
                Sign(Glyph.PLUS)
            }
        }
        val floor = if (heart && trend.min!=null) max(0.0,requireNotNull(trend.min)-5.0) else 0.0
        val ceil = max(floor+1,(trend.max ?: 0.0)+(if (heart) 5 else 0))
        val grid = colors.outlineVariant
        val ink = colors.onSurface
        val chartLabel = label(R.string.chart_at,title,hit)
        Canvas(Modifier.fillMaxWidth().height(158.dp)
            .semantics { contentDescription=chartLabel }
            .pointerInput(position,width) {
                detectTapGestures { point ->
                    select(start + (point.x / size.width * width).toInt().coerceIn(0,width-1))
                }
            }.pointerInput(position,width) {
                var carry = 0f
                detectHorizontalDragGestures(onDragStart={ carry=0f }) { change, delta ->
                    change.consume()
                    if (width == bins.size) {
                        select((change.position.x/size.width*width).toInt())
                    } else {
                        carry -= delta * width / size.width
                        val shift = carry.toInt()
                        carry -= shift
                        val next = (start + shift).coerceIn(0,bins.size-width)
                        start = next
                        selected = selected.coerceIn(next,next+width-1)
                    }
                }
            }) {
            val pitch = size.width/width
            val radius = minOf(5.dp.toPx(),pitch*.29f).coerceAtLeast(.75f)
            val top = 10.dp.toPx()
            val bottom = size.height-top
            fun y(n: Double) = bottom - ((n-floor)/(ceil-floor)).toFloat().coerceIn(0f,1f)*(bottom-top)
            for (j in 0..3) {
                val y = top + j*(bottom-top)/3
                drawLine(grid,Offset(0f,y),Offset(size.width,y),1.dp.toPx())
            }
            if (baseline != null) {
                val level = y(baseline)
                drawLine(marker,Offset(0f,level),Offset(size.width,level),1.5.dp.toPx(),
                    pathEffect=PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(),4.dp.toPx())))
            }
            if (active!=null && position.showEvents.value) {
                val x=active.axisFraction(visible)*size.width
                drawLine(colors.primary,Offset(x,0f),Offset(x,size.height),1.5.dp.toPx(),
                    pathEffect=PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(),3.dp.toPx())))
            }
            for (j in 0 until width) {
                val i = start+j
                val b = bins[i]
                val x = pitch*(j+.5f)
                if (i==selected) {
                    drawRoundRect(accent.copy(alpha=.12f),Offset(x-pitch*.45f,0f),Size(pitch*.9f,size.height),
                        CornerRadius(8.dp.toPx()))
                    drawLine(ink.copy(alpha=.42f),Offset(x,0f),Offset(x,size.height),1.dp.toPx())
                }
                val n = b.value ?: continue
                val color = if (i==selected) ink else accent
                if (heart) {
                    drawLine(color.copy(alpha=.58f),Offset(x,y(b.low!!)),Offset(x,y(b.high!!)),
                        radius*1.65f,StrokeCap.Round)
                    drawCircle(color,radius,Offset(x,y(n)))
                } else {
                    val bar = minOf(24.dp.toPx(),pitch*.62f)
                    drawRoundRect(color,Offset(x-bar/2,y(n)),Size(bar,(bottom-y(n)).coerceAtLeast(2f)),
                        CornerRadius(bar*.25f))
                }
            }
            if (baseline!=null) {
                val level=y(baseline)
                val pin = requireNotNull(reference) - start
                if (pin in 0 until width) {
                    val center = Offset((pin+.5f)*pitch,level)
                    drawCircle(marker,8.dp.toPx(),center,style=androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            Note(axis(start))
            if (width>2) Note(axis(start+width/2))
            if (width>1) Note(axis(start+width-1))
        }
        if (overlay) PulseEvents(events,visible,bucket,active,window.zone,position) { time ->
            position.eventAt.value=time
            select(bins.hourOf(time))
        }
        Surface(color=accent.copy(alpha=.09f),shape=RoundedCornerShape(18.dp),modifier=Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    val prev = label(R.string.earlier)
                    val next = label(R.string.later)
                    IconButton(onClick={select(selected-1)},enabled=selected>0,
                        modifier=Modifier.semantics { contentDescription=prev }) { Sign(Glyph.BACK) }
                    Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall,
                        textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    IconButton(onClick={select(selected+1)},enabled=selected<bins.lastIndex,
                        modifier=Modifier.semantics { contentDescription=next }) { Sign(Glyph.NEXT) }
                }
                Text(if (bucket.value==null) label(R.string.empty) else hit,
                    Modifier.semantics { liveRegion=LiveRegionMode.Polite },style=MaterialTheme.typography.titleLarge)
                if (bucket.value!=null && heart) {
                    Note(label(R.string.spread,valueText(bucket.low,type),valueText(bucket.high,type)))
                    Note(label(R.string.sample_count,bucket.count))
                }
                if (bucket.measured!=null) Note(label(R.string.as_of,stamp(requireNotNull(bucket.measured),"HH:mm:ss")))
                if (!hourly && bins.size>1) {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if (openDay!=null && type!=Series.SLEEP) {
                            FilledTonalButton(onClick={ openDay(date) }) { Text(label(R.string.by_hour)) }
                        }
                        if (reference==null && bucket.value!=null && present>1) {
                            OutlinedButton(onClick={ reference=selected }) { Text(label(R.string.compare_pin)) }
                        }
                    }
                    if (reference!=null) {
                        HorizontalDivider()
                        if (anchor == null || baseline == null) {
                            Note(label(R.string.compare_missing))
                        } else {
                            val baseDay = stamp(anchor.start,"dd.MM.yyyy")
                            val time = anchor.measured?.let { stamp(it,"HH:mm:ss") }
                            val whenMeasured = if (type.total != null && time != null) "$baseDay · $time" else baseDay
                            Text(label(R.string.compare_base,whenMeasured,valueText(baseline,type)),
                                color=marker,style=MaterialTheme.typography.titleSmall)
                            if (reference==selected) Note(label(R.string.compare_choose))
                            else if (bucket.value==null) Note(label(R.string.compare_missing))
                            else {
                                val change = displayedDifference(requireNotNull(bucket.value),baseline,type)
                                val message = if (change == 0.0) label(R.string.compare_equal)
                                    else label(R.string.compare_change,if (change>0) "+" else "−",valueText(abs(change),type))
                                Text(message,Modifier.semantics { liveRegion=LiveRegionMode.Polite },
                                    style=MaterialTheme.typography.titleMedium)
                            }
                        }
                        TextButton(onClick={ reference=null }) { Text(label(R.string.compare_clear)) }
                    }
                }
                if (type==Series.SLEEP && edit!=null) TextButton(onClick={ edit(date) }) { Text(label(R.string.open_night)) }
            }
        }
        Note(label(when {
            overlay && position.showEvents.value -> R.string.graph_event_method
            heart -> R.string.pulse_method
            type==Series.STEPS -> R.string.steps_method
            type==Series.CALORIES -> R.string.calories_method
            type.total!=null -> R.string.activity_method
            else -> R.string.sleep_method
        }))
        Note(label(when {
            demo -> R.string.demo
            type == Series.SLEEP -> R.string.night_manual
            else -> R.string.source
        }))
    }
}
