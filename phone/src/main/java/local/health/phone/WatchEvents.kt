package local.health.phone

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import local.health.analytics.ActivityPoint
import local.health.analytics.Span
import local.health.model.ActivityKind

private val eventClock=DateTimeFormatter.ofPattern("dd.MM · HH:mm:ss",russian)

internal fun Instant.eventTime(zone: ZoneId): String {
    val local=atZone(zone)
    val offset=if (zone.rules.getValidOffsets(local.toLocalDateTime()).size>1) " "+local.offset.id else ""
    return eventClock.format(local)+offset
}

internal fun ActivityPoint.caption()=when(kind) {
    ActivityKind.ASLEEP -> R.string.watch_possible_sleep
    ActivityKind.PASSIVE -> R.string.watch_passive
    ActivityKind.EXERCISE -> R.string.watch_exercise
    ActivityKind.UNKNOWN -> R.string.watch_unknown
    null -> R.string.watch_conflict
}

private fun ActivityPoint.tint(other: Color)=when(kind) {
    ActivityKind.ASLEEP -> Color(0xFF8973EB)
    ActivityKind.PASSIVE -> Color(0xFF239D8A)
    ActivityKind.EXERCISE -> Color(0xFFE79536)
    else -> other
}

/** Separate hit area so inspecting a point cannot paint a sleep interval. */
@Composable
internal fun WatchEvents(data: NightData, view: Span) {
    if (data.eventsOverflow) {
        Note(label(R.string.watch_overflow))
        return
    }
    if (data.events.isEmpty()) return
    var expanded by remember(data.window) { mutableStateOf(true) }
    var selected by remember(data.window) { mutableStateOf<Instant?>(null) }
    val points=remember(data.events,view) { data.events.filter { it.at in view } }
    val index=points.indexOfFirst { it.at==selected }.coerceAtLeast(0)
    val colors=MaterialTheme.colorScheme
    val name=label(R.string.watch_events)
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Sign(Glyph.WATCH,colors.primary,19.dp)
            Spacer(Modifier.width(6.dp))
            Text(name,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
            TextButton(onClick={ expanded=!expanded }) {
                Text(label(if (expanded) R.string.watch_hide else R.string.watch_show))
            }
        }
        if (!expanded) return@Column
        if (points.isEmpty()) {
            Note(label(R.string.watch_outside))
            return@Column
        }
        val current=points[index]
        EventDots(points,view,index,data.zone) { selected=it }
        fun step(by: Int) {
            val live=points.indexOfFirst { it.at==selected }.coerceAtLeast(0)
            points.getOrNull(live+by)?.let { selected=it.at }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            val previous=label(R.string.watch_previous)
            val next=label(R.string.watch_next)
            IconButton(onClick={ step(-1) },enabled=index>0,
                modifier=Modifier.semantics { contentDescription=previous }) { Sign(Glyph.BACK) }
            Column(Modifier.weight(1f).semantics(mergeDescendants=true) { liveRegion=LiveRegionMode.Polite },
                horizontalAlignment=Alignment.CenterHorizontally) {
                Text(label(current.caption()),textAlign=TextAlign.Center,style=MaterialTheme.typography.titleSmall)
                Text(current.at.eventTime(data.zone),textAlign=TextAlign.Center,
                    color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodyMedium)
                Text(label(R.string.watch_index,index+1,points.size),color=colors.primary,
                    style=MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick={ step(1) },enabled=index<points.lastIndex,
                modifier=Modifier.semantics { contentDescription=next }) { Sign(Glyph.NEXT) }
        }
        Spacer(Modifier.height(8.dp))
        Note(label(R.string.watch_events_hint))
    }
}

/** Preserve horizontal time positions. Separate neighbouring markers vertically. */
internal fun eventPositions(points: List<ActivityPoint>, view: Span, width: Float, gap: Float,
                            axis: List<local.health.analytics.Bucket>?=null): List<Offset> {
    val start=view.start.toEpochMilli()
    val length=view.duration.toMillis()
    val xs=points.map { point ->
        if (axis==null) ((point.at.toEpochMilli()-start).toDouble()/length*width).toFloat()
        else point.axisFraction(axis)*width
    }
    var upper=false
    return xs.mapIndexed { i,x ->
        val nearLeft=i>0 && x-xs[i-1]<gap
        val nearRight=i<xs.lastIndex && xs[i+1]-x<gap
        upper=!nearLeft || !upper
        Offset(x,when {
            !nearLeft && !nearRight -> 0f
            upper -> -gap/2
            else -> gap/2
        })
    }
}

internal fun closestEvent(positions: List<Offset>, tap: Offset, radius: Float): Int? =
    positions.indices.minByOrNull { (positions[it]-tap).getDistanceSquared() }
        ?.takeIf { (positions[it]-tap).getDistanceSquared()<=radius*radius }

@Composable
internal fun EventDots(points: List<ActivityPoint>,view: Span,index: Int,zone: ZoneId,
                       axis: List<local.health.analytics.Bucket>?=null,select: (Instant)->Unit) {
    val colors=MaterialTheme.colorScheme
    val title=label(R.string.watch_track)
    val detail=if (index<0) label(R.string.graph_event_absent) else label(points[index].caption())+", "+points[index].at.eventTime(zone)+", "+
        label(R.string.watch_index,index+1,points.size)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width=constraints.maxWidth.toFloat()
        val gap=with(androidx.compose.ui.platform.LocalDensity.current) { 20.dp.toPx() }
        val positions=remember(points,view,width,gap,axis) { eventPositions(points,view,width,gap,axis) }
        Canvas(Modifier.fillMaxWidth().height(48.dp).semantics {
            contentDescription=title
            stateDescription=detail
            if (points.size>1 && index>=0) {
                progressBarRangeInfo=ProgressBarRangeInfo(index+1f,1f..points.size.toFloat(),points.size-2)
                setProgress { value ->
                    if (!value.isFinite() || value !in 1f..points.size.toFloat()) return@setProgress false
                    val target=value.roundToInt()-1
                    if (target==index) return@setProgress false
                    select(points[target].at)
                    true
                }
            }
        }.pointerInput(points,positions) {
            detectTapGestures { tap ->
                val relative=tap-Offset(0f,size.height/2f)
                closestEvent(positions,relative,24.dp.toPx())?.let { select(points[it].at) }
            }
        }) {
            val center=Offset(0f,size.height/2)
            drawLine(colors.outlineVariant,center,center+Offset(size.width,0f),1.dp.toPx())
            for (p in 0..4) {
                val x=size.width*p/4
                drawLine(colors.outlineVariant,center+Offset(x,-5.dp.toPx()),center+Offset(x,5.dp.toPx()),1.dp.toPx())
            }
            for ((i,pos) in positions.withIndex()) {
                if (pos.y!=0f) drawLine(colors.outlineVariant,center+Offset(pos.x,0f),center+pos,1.dp.toPx())
                drawCircle(points[i].tint(colors.onSurfaceVariant),4.dp.toPx(),center+pos)
            }
            if (index<0) return@Canvas
            val active=center+positions[index]
            drawCircle(colors.surface,9.dp.toPx(),active)
            drawCircle(points[index].tint(colors.onSurfaceVariant),5.dp.toPx(),active)
            drawCircle(colors.onSurface,9.dp.toPx(),active,style=Stroke(1.5.dp.toPx()))
        }
    }
}
