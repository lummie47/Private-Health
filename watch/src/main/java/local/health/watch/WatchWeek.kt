package local.health.watch

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text
import java.text.NumberFormat
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import local.health.storage.Vault

internal data class WatchDay(val date: LocalDate, val steps: Long?, val at: LocalTime?) {
    override fun toString() = "WatchDay(redacted)"
    init { require((steps==null)==(at==null) && (steps==null || steps>=0)) }
}

/** Only the indexed latestToday lookups, bounded to seven days. No summing, extrapolation or polling. */
internal fun watchDays(now: Instant, zone: ZoneId, latest: (Long,Long)->Pair<Long,Long>?): List<WatchDay> {
    val today=now.atZone(zone).toLocalDate()
    return (6L downTo 0L).map { offset ->
        val day=today.minusDays(offset)
        val start=day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end=minOf(day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),now.toEpochMilli()+1)
        val last=if (start<end) latest(start,end) else null
        if (last!=null) require(last.second in start until end)
        WatchDay(day,last?.first,last?.second?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime() })
    }
}

@Composable
internal fun WatchWeek(tick: Int, back: ()->Unit) {
    val app=LocalContext.current.applicationContext
    var revision by remember { mutableIntStateOf(0) }
    var days by remember { mutableStateOf<List<WatchDay>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(tick,revision) {
        try {
            days=withContext(Dispatchers.IO) {
                val vault=Vault.open(app)
                watchDays(Instant.now(),ZoneId.systemDefault()) { start,end ->
                    vault.latestToday(start,end).second?.let { sample ->
                        sample.value?.let { n -> require(n.isFinite() && n>=0 && n==n.toLong().toDouble()); n.toLong() to sample.endMs }
                    }
                }
            }
            failed=false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { days=null; failed=true }
        catch (_: LinkageError) { days=null; failed=true }
    }
    val list=rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().background(Color.Black).bezel(list),state=list,
        contentPadding=PaddingValues(horizontal=24.dp,vertical=28.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item {
            val current=days
            if (current!=null) WeekBars(current)
            else Detail(label(if (failed) R.string.storage_error else R.string.checking))
        }
        item { Detail(label(R.string.week_hint)) }
        item { Action(label(R.string.refresh)) { revision++ } }
        item { Action(label(R.string.back),onClick=back) }
    }
}

@Composable
internal fun WeekBars(days: List<WatchDay>, initial: Int=6) {
    require(days.size==7)
    var selected by remember(days.last().date) { mutableIntStateOf(initial) }
    val current=days[selected]
    val date=current.date.format(DateTimeFormatter.ofPattern("EE, d MMM",Locale.forLanguageTag("ru")))
    val time=current.at?.format(DateTimeFormatter.ofPattern("HH:mm"))
    val number=current.steps?.let { NumberFormat.getIntegerInstance().format(it) }
    val chart=label(R.string.week_steps)
    val missing=label(R.string.week_missing)
    val mint=Color(0xFF92F0CB)
    val peak=days.maxOf { it.steps ?: 0L }.coerceAtLeast(1L)
    val description=if (number!=null) label(R.string.week_reading,date,number,requireNotNull(time)) else "$date · $missing"
    Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
        Detail(chart)
        Canvas(Modifier.fillMaxWidth().height(49.dp)
            .semantics {
                contentDescription=chart
                stateDescription=description
                progressBarRangeInfo=ProgressBarRangeInfo(selected.toFloat(),0f..6f,5)
                setProgress { value ->
                    if (!value.isFinite()) false else {
                        val target=kotlin.math.round(value).toInt().coerceIn(0,6)
                        val changed=selected!=target
                        selected=target
                        changed
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { point -> selected=(point.x*7/size.width).toInt().coerceIn(0,6) }
            }) {
            val pitch=size.width/7
            val bottom=size.height-9.dp.toPx()
            val width=minOf(pitch*.56f,13.dp.toPx())
            days.forEachIndexed { index,day ->
                val x=(index+.5f)*pitch
                val value=day.steps
                val color=if (selected==index) mint else Color(0xFF54877C)
                when (value) {
                    null -> drawLine(Color(0xFFB5B8C6),Offset(x-width*.34f,bottom),Offset(x+width*.34f,bottom),2.dp.toPx())
                    0L -> drawCircle(color,2.4.dp.toPx(),Offset(x,bottom-1.dp.toPx()))
                    else -> {
                        val height=maxOf(5.dp.toPx(),(bottom-5.dp.toPx())*(value.toDouble()/peak).toFloat())
                        drawRoundRect(color,Offset(x-width/2,bottom-height),Size(width,height),CornerRadius(width/2))
                    }
                }
                if (selected==index) drawCircle(Color.White,2.dp.toPx(),Offset(x,size.height-3.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            WeekArrow(true,selected>0) { selected-- }
            Column(Modifier.weight(1f).semantics(mergeDescendants=true) { liveRegion=LiveRegionMode.Polite },
                horizontalAlignment=Alignment.CenterHorizontally) {
                val scale=androidx.compose.ui.platform.LocalDensity.current.fontScale
                Text(number ?: "—",color=mint,fontSize=when {
                    (number?.length ?: 0)>=6 -> if (scale>1.1f) 12.sp else 15.sp
                    scale>1.1f -> 14.sp
                    else -> 18.sp
                },fontWeight=FontWeight.Bold)
            }
            WeekArrow(false,selected<6) { selected++ }
        }
        Detail(if (time==null) "$date · $missing" else "$date · $time")
    }
}

@Composable
private fun WeekArrow(previous: Boolean, enabled: Boolean, move: ()->Unit) {
    val title=label(if (previous) R.string.week_previous else R.string.week_next)
    Box(Modifier.size(44.dp).clip(CircleShape).background(Color(0xFF202329))
        .clickable(enabled=enabled,role=Role.Button,onClick=move)
        .semantics { contentDescription=title },contentAlignment=Alignment.Center) {
        Canvas(Modifier.size(16.dp)) {
            val dx=size.width*(if (previous) .18f else -.18f)
            val color=if (enabled) Color.White else Color(0xFF777D87)
            for (sign in listOf(-1,1)) drawLine(color,Offset(center.x-dx,center.y),
                Offset(center.x+dx,center.y+sign*size.height*.35f),2.dp.toPx())
        }
    }
}
