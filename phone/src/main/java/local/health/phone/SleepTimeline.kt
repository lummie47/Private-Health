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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import local.health.analytics.*
import local.health.analytics.State as Mark
import java.time.*
import kotlin.math.*

internal fun Mark.title() = when(this) {
    Mark.ASLEEP -> R.string.asleep
    Mark.AWAKE -> R.string.awake
    Mark.READING -> R.string.reading
    Mark.CARE -> R.string.archived_interval
    Mark.UNKNOWN -> R.string.missing
}
internal fun Mark.tint() = when(this) {
    Mark.ASLEEP -> Color(0xFF8973EB)
    Mark.READING -> Color(0xFF239D8A)
    Mark.CARE -> Color(0xFFDC608D)
    Mark.AWAKE -> Color(0xFFE79536)
    Mark.UNKNOWN -> Color(0xFF888CA0)
}

private fun Span.fraction(at: Instant) = Duration.between(start,at).toMillis().toFloat()/duration.toMillis()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VisibleLegend(night: Night, view: Span) {
    val totals = remember(night,view) { night.visibleDurations(view) }
    if (totals.isEmpty()) {
        Note(label(R.string.rail_no_labels))
        return
    }
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(14.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        for ((state,duration) in totals) {
            val mins=duration.toMinutes()
            val time=when {
                mins==0L -> label(R.string.under_minute)
                mins<60 -> label(R.string.minutes,mins)
                else -> label(R.string.duration,mins/60,mins%60)
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Spacer(Modifier.size(10.dp).background(state.tint(),RoundedCornerShape(3.dp)))
                Text(label(R.string.rail_total,label(state.title()),time),
                    color=MaterialTheme.colorScheme.onSurface,style=MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun SleepTimeline(data: NightData, night: Night, draft: SleepDraft?, enabled: Boolean,
                           choose: (SleepDraft) -> Unit, invalid: () -> Unit) {
    val window = data.window
    val zone = data.zone
    val colors = MaterialTheme.colorScheme
    val full = window.duration.toMinutes()
    var view by remember(window) { mutableStateOf(window) }
    var beforeEdit by remember(window) { mutableStateOf<Span?>(null) }
    val currentDraft by rememberUpdatedState(draft)
    val chooseNow by rememberUpdatedState(choose)
    val invalidNow by rememberUpdatedState(invalid)
    val length = view.duration.toMinutes()
    val axis = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color=colors.onSurfaceVariant)
    val overlay = data.pulses
    val hasPulse = overlay.isNotEmpty()
    val hasMarks = data.marks.isNotEmpty()
    val selected = draft?.selection?.span
    LaunchedEffect(window,draft != null) {
        if (selected!=null) {
            beforeEdit=view
            view=window.editViewport(selected,view)
        } else {
            beforeEdit?.let { view=it }
            beforeEdit=null
        }
    }
    fun zoom(inward: Boolean) {
        val minutes=if (inward) view.duration.toMinutes()/2 else view.duration.toMinutes()*2
        view = window.viewport(selected?.minuteAt(.5f) ?: view.minuteAt(.5f),minutes.coerceIn(30,full))
    }
    val description = label(R.string.rail_description,view.start.clock(zone,true),view.end.clock(zone,true))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        val less = label(R.string.zoom_out)
        val more = label(R.string.zoom_in)
        TextButton(onClick={ view=window }, modifier=Modifier.weight(1f)) {
            Text(if (view==window) label(R.string.whole_day) else label(R.string.show_day))
        }
        IconButton(onClick={zoom(false)},enabled=length<full,
            modifier=Modifier.semantics { contentDescription=less }) { Text("−",fontSize=24.sp) }
        Text(if (length%60L==0L) label(R.string.hours,length/60) else label(R.string.minutes,length))
        IconButton(onClick={zoom(true)},enabled=length>30,
            modifier=Modifier.semantics { contentDescription=more }) { Sign(Glyph.PLUS) }
    }
    Canvas(Modifier.fillMaxWidth().height(if (hasPulse) 192.dp else 128.dp)
        .semantics { contentDescription=description }
        .pointerInput(data,enabled) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed=false)
                val initial = view
                val initialDraft = currentDraft
                val w = size.width.toFloat()
                val x0 = down.position.x
                val range = initialDraft?.selection?.span
                val left = if (range == null) Float.MAX_VALUE else abs(x0-initial.fraction(range.start)*w)
                val right = if (range == null) Float.MAX_VALUE else abs(x0-initial.fraction(range.end)*w)
                val handle = enabled && initialDraft != null && min(left,right) < 24.dp.toPx() &&
                    down.position.y <= 110.dp.toPx()
                val stacked=range!=null && (initial.fraction(range.end)-initial.fraction(range.start))*w < 24.dp.toPx()
                val startSide = if (stacked) down.position.y<60.dp.toPx() else left<=right
                val baseLength = initial.duration.toMinutes()
                var dragging = false
                var scaling = false
                var scale = 1f
                var pinchStart = initial
                var anchor = 0f
                var pointerCount = 1
                var vertical = false
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.isConsumed }) { vertical=true; break }
                    val touch = event.changes.first()
                    if (event.changes.none { it.pressed }) break
                    val delta = touch.position-down.position
                    val pressed=event.changes.filter { it.pressed }
                    if (pressed.size>1) {
                        val position=pressed.sumOf { it.position.x.toDouble() }.toFloat()/pressed.size/w
                        if (!position.isFinite()) continue
                        if (pressed.size!=pointerCount) {
                            pinchStart=view
                            anchor=position
                            scale=1f
                        } else {
                            val ratio=event.calculateZoom()
                            if (ratio.isFinite() && ratio>0f) scale=(scale*ratio).coerceIn(.05f,60f)
                        }
                        pointerCount=pressed.size
                        scaling = true
                        val target=(pinchStart.duration.toMinutes()/scale).roundToLong().coerceIn(30,full)
                        view = window.pinch(pinchStart,anchor,position,target)
                    } else if (!scaling) {
                        if (!dragging && abs(delta.y)>viewConfiguration.touchSlop && abs(delta.y)>abs(delta.x)) {
                            vertical=true
                            break
                        }
                        if (!dragging && abs(delta.x)>viewConfiguration.touchSlop) dragging=true
                        if (!dragging) continue
                        if (handle && range!=null) {
                            val edge = if (startSide) range.start else range.end
                            val minutes = (delta.x/w*baseLength).roundToLong()
                            val at = edge.plusSeconds(minutes*60)
                            val candidate = runCatching { initialDraft.moveEdge(startSide,at,window,Instant.now()) }.getOrNull()
                            if (candidate == null) invalidNow() else chooseNow(candidate)
                        } else {
                            val shift = (-delta.x/w*baseLength).roundToLong()
                            view = window.viewport(initial.start.plusSeconds((baseLength/2+shift)*60),baseLength)
                        }
                    } else pointerCount=pressed.size
                    event.changes.forEach { it.consume() }
                }
                if (!dragging && !scaling && !vertical && enabled && initialDraft==null) {
                    val at = minOf(initial.minuteAt(x0/w),initial.end.minusSeconds(60))
                    val hit = data.current.segments.firstOrNull { at in it.span } ?: return@awaitEachGesture
                    val picked = if (hit.state == Mark.UNKNOWN) emptySelection(hit.span,at,Instant.now())
                        else SleepDraft(hit,hit)
                    if (picked != null) chooseNow(picked) else invalidNow()
                }
            }
        }) {
        val w = size.width
        val top = 38.dp.toPx()
        val h = 44.dp.toPx()
        val bottom = top+h
        fun x(at: Instant) = view.fraction(at)*w
        val step = if (axisStyle.fontSize.toPx()*16>w) 2 else 4
        for (i in 0..step) {
            val f = i.toFloat()/step
            val pos = w*f
            val at = view.minuteAt(f)
            drawLine(colors.outlineVariant,Offset(pos,top-5.dp.toPx()),Offset(pos,size.height),1.dp.toPx())
            val measured = axis.measure(at.clock(zone).take(5),axisStyle,maxLines=1)
            drawText(measured,topLeft=Offset((pos-measured.size.width/2f).coerceIn(0f,max(0f,w-measured.size.width)),0f))
        }
        drawRoundRect(colors.outlineVariant.copy(alpha=.6f),Offset(0f,top), Size(w,h),CornerRadius(8.dp.toPx()))
        clipRect(0f,top,w,bottom) {
            for ((span,state) in night.segments) {
                val a = max(0f,x(span.start))
                val b = min(w,x(span.end))
                if (b<=a || state==Mark.UNKNOWN) continue
                val height = when(state) {
                    Mark.ASLEEP -> h
                    Mark.AWAKE -> h*.38f
                    Mark.CARE -> h*.57f
                    else -> h*.75f
                }
                drawRoundRect(state.tint(),Offset(a,bottom-height),Size(b-a,height),CornerRadius(4.dp.toPx()))
            }
            val now = x(Instant.now()).coerceIn(0f,w)
            if (now<w) {
                var a = now
                while (a<w+h) {
                    drawLine(colors.onSurfaceVariant.copy(alpha=.22f),Offset(a,bottom),
                        Offset(maxOf(now,a-h),bottom-minOf(a-now,h)),1.5.dp.toPx())
                    a+=9.dp.toPx()
                }
            }
        }
        for (mark in data.marks) {
            val pos = x(Instant.ofEpochMilli(mark.at))
            if (pos in 0f..w) drawCircle(colors.primary,3.dp.toPx(),Offset(pos,bottom+15.dp.toPx()))
        }
        if (hasPulse) {
            val low = overlay.minOf { it.low }
            val high = overlay.maxOf { it.high }
            val y0 = size.height-9.dp.toPx()
            fun y(v:Double) = y0-((v-low+2)/(high-low+4)).toFloat()*54.dp.toPx()
            for (p in overlay) {
                val pos = x(p.time)
                if (pos !in 0f..w) continue
                drawLine(Color(0xFFE35578),Offset(pos,y(p.low)),Offset(pos,y(p.high)),3.dp.toPx(),StrokeCap.Round)
                drawCircle(Color(0xFFE35578),1.6.dp.toPx(),Offset(pos,y(p.high)))
            }
        }
        if (selected!=null) {
            val a=x(selected.start)
            val b=x(selected.end)
            drawRect(colors.surface.copy(alpha=.64f),Offset(0f,top),Size(a.coerceIn(0f,w),h))
            drawRect(colors.surface.copy(alpha=.64f),Offset(b.coerceIn(0f,w),top),Size(w-b.coerceIn(0f,w),h))
            val stacked=b-a<24.dp.toPx()
            for ((index,p) in listOf(a,b).withIndex()) if (p in 0f..w) {
                val center=if (!stacked) top+h/2 else if (index==0) top else bottom
                val from=if (stacked && index==1) top+h/2 else top-6.dp.toPx()
                val to=if (stacked && index==0) top+h/2 else bottom+6.dp.toPx()
                drawLine(colors.onSurface,Offset(p,from),Offset(p,to),3.dp.toPx())
                drawCircle(colors.onSurface,7.dp.toPx(),Offset(p,center))
                drawCircle(colors.surface,3.dp.toPx(),Offset(p,center))
            }
        }
    }
    if (view==window) Note(description)
    else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        val earlier=label(R.string.earlier)
        val later=label(R.string.later)
        IconButton(onClick={ view=window.viewport(view.start,length) },enabled=view.start>window.start,
            modifier=Modifier.semantics { contentDescription=earlier }) { Sign(Glyph.BACK) }
        Note(description,Modifier.weight(1f))
        IconButton(onClick={ view=window.viewport(view.end,length) },enabled=view.end<window.end,
            modifier=Modifier.semantics { contentDescription=later }) { Sign(Glyph.NEXT) }
    }
    VisibleLegend(night,view)
    if (hasPulse) Note(label(R.string.rail_pulse,overlay.minOf { it.low }.roundToInt(),overlay.maxOf { it.high }.roundToInt()))
    if (data.rejected>0) Note(label(R.string.pulse_rejected,data.rejected))
    if (hasMarks) Note(label(R.string.mark_legend))
    if (enabled) Note(label(when {
        draft!=null -> R.string.drag_hint
        data.events.isNotEmpty() -> R.string.tap_hint_events
        else -> R.string.tap_hint
    }))
    WatchEvents(data,view)
}
