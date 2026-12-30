package local.health.phone

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import local.health.model.*
import local.health.storage.*
import java.time.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import local.health.analytics.*
import java.util.UUID

internal class JournalSource(
    val book: ()->Notebook,
    val analyze: suspend (Periods,Boolean,Measure,LocalDate,ZoneId)->Change
)

/** Volatile preferences for this visit to the journal. A custom interval belongs to one event. */
internal class ComparisonOptions {
    var selected by mutableStateOf<String?>(null)
        private set
    private var anchor: LocalDate?=null
    var width by mutableIntStateOf(14)
    var exclude by mutableStateOf(true)
    var paired by mutableStateOf(false)
    var custom by mutableStateOf<Periods?>(null)
    var metric by mutableStateOf(measures.first())

    fun select(event: LifeEvent?) {
        if (event?.id!=selected || event?.date!=anchor) custom=null
        selected=event?.id
        anchor=event?.date
    }
}

@Composable
internal fun Events(today: LocalDate, generation: Int, guard: (Boolean,Boolean)->Unit, source: JournalSource,
                    options: ComparisonOptions, askDiscard: (()->Unit)->Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var events by remember { mutableStateOf(emptyList<Revision<LifeEvent>>()) }
    val current = events.firstOrNull { it.value.id==options.selected }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Int?>(null) }
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<Revision<LifeEvent>?>(null) }
    var title by remember { mutableStateOf("") }
    var date by remember { mutableStateOf<LocalDate?>(null) }
    val dirty = editing && (title!=original?.value?.title.orEmpty() || date!=original?.value?.date)
    val scroll = rememberScrollState()
    fun edit(row: Revision<LifeEvent>?) {
        original=row
        title=row?.value?.title.orEmpty()
        date=row?.value?.date
        editing=true
    }
    fun close() { if (dirty) askDiscard { editing=false } else editing=false }
    SideEffect { guard(dirty,busy) }
    BackHandler(editing || busy) { if (!busy) close() }
    fun refresh(id: String? = options.selected, update: (Notebook)->Unit = {}) {
        if (busy) return
        busy=true
        scope.launch {
            try {
                events=withContext(Dispatchers.IO) {
                    val book=source.book()
                    update(book)
                    book.events()
                }
                options.select((events.firstOrNull { it.value.id==id } ?: events.firstOrNull())?.value)
                editing=false
                error=false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error=true }
            finally { busy=false }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    confirm?.let { question ->
        ConfirmEdit(label(question),{confirm=null}) {
            confirm=null
            if (current!=null) refresh { it.removeEvent(current,question==R.string.j_ask_undo) }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if (error) Panel {
            Note(label(R.string.j_event_error))
            if (!editing) TextButton(onClick={refresh()}) { Text(label(R.string.j_retry)) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (editing) Panel {
            Section(label(if (original==null) R.string.j_new else R.string.j_edit))
            JournalText(title,R.string.j_name,80) { title=it }
            OutlinedButton(onClick={context.chooseDay(date ?: today) { date=it }}) {
                Text(date?.let { dateLabel(it) } ?: label(R.string.j_pick))
            }
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                TextButton(onClick=::close) { Text(label(R.string.cancel)) }
                Button(enabled=dirty && title.isNotBlank() && date!=null,onClick={
                    val event = LifeEvent(original?.value?.id ?: UUID.randomUUID().toString(),requireNotNull(date),title.trim())
                    val seq=original?.seq
                    refresh(event.id) { it.save(event,seq) }
                }) { Text(label(R.string.j_save)) }
            }
        } else if (!error) {
            Panel {
                Section(label(R.string.j_event))
                if (current==null) Note(label(R.string.j_intro))
                else {
                    Picker(current,events,{ it.value.title+" · "+dateLabel(it.value.date) }) { options.select(it.value) }
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick={edit(current)}) { Text(label(R.string.j_edit)) }
                        if (current.canUndo) TextButton(onClick={confirm=R.string.j_ask_undo}) { Text(label(R.string.j_undo)) }
                        TextButton(onClick={confirm=R.string.j_ask_delete}) {
                            Text(label(R.string.j_delete),color=MaterialTheme.colorScheme.error)
                        }
                    }
                }
                FilledTonalButton(onClick={edit(null)}) { Sign(Glyph.PLUS); Text(label(R.string.j_new)) }
            }
            if (current!=null) key(current.seq) { PeriodControls(current.value.date,today,generation,options,source) }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun <T> Picker(current: T, options: List<T>, text: @Composable (T)->String, select: (T)->Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick={open=true},modifier=Modifier.fillMaxWidth()) {
            Text(text(current),Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded=open,onDismissRequest={open=false},modifier=Modifier.heightIn(max=360.dp)) {
            options.forEach { option ->
                DropdownMenuItem(text={Text(text(option))},onClick={open=false;select(option)})
            }
        }
    }
}

@Composable
private fun Option(name: Int, checked: Boolean, change: (Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().clickable { change(!checked) }.semantics(mergeDescendants=true) {},
        verticalAlignment=Alignment.CenterVertically) {
        Text(label(name),Modifier.weight(1f))
        Switch(checked,null)
    }
}

@Composable
private fun PeriodControls(event: LocalDate, today: LocalDate, generation: Int, options: ComparisonOptions,
                           source: JournalSource) {
    var width by options::width
    var exclude by options::exclude
    var paired by options::paired
    var custom by options::custom
    var choosing by remember { mutableStateOf(false) }
    var metric by options::metric
    val periods = custom ?: Periods.around(event,width,exclude)
    Panel {
        Section(label(R.string.j_periods))
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for (n in listOf(7,14,30,90)) {
                FilterChip(custom==null && width==n,{width=n;custom=null;choosing=false},{Text(n.toString())})
            }
            FilterChip(custom!=null || choosing,{choosing=!choosing},{Text(label(R.string.j_custom))})
        }
        if (choosing) CustomRanges(periods,{choosing=false}) { custom=it; choosing=false }
        else {
            if (custom==null) Option(R.string.j_skip,exclude) { exclude=it }
            Option(R.string.j_pair,paired) { paired=it }
            if (paired) Note(label(R.string.j_pairs))
            HorizontalDivider()
            listOf(R.string.j_before to periods.before,R.string.j_after to periods.after).forEach { (name,span) ->
                Text(label(name)+"   "+span.first.shortDate()+" – "+span.last.shortDate())
            }
            val pending = (periods.before.dates()+periods.after.dates()).count { it>=today }
            if (pending>0) Note(label(R.string.j_future,pending))
        }
    }
    if (!choosing) Panel {
        Section(label(R.string.j_metric))
        Picker(metric,measures,{label(it.title)}) { metric=it }
        key(periods,paired,metric,today,ZoneId.systemDefault()) {
            Results(periods,paired,metric,today,if (metric.daily!=null || metric.title==R.string.j_pulse) generation else 0,source)
        }
    }
}

@Composable
internal fun CustomRanges(periods: Periods, cancel: ()->Unit, apply: (Periods)->Unit) {
    val context=LocalContext.current
    val dates = remember { mutableStateListOf(periods.before.first,periods.before.last,periods.after.first,periods.after.last) }
    for (i in listOf(0,2)) {
        Text(label(if (i==0) R.string.j_before else R.string.j_after))
        FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            for (j in i..i+1) {
                TextButton(onClick={context.chooseDay(dates[j]) { dates[j]=it }}) {
                    Text(label(if (j==i) R.string.j_from else R.string.j_to,dates[j].shortDate()))
                }
            }
        }
    }
    val pair = runCatching {
        Periods(periods.event,DateSpan(dates[0],dates[1]),DateSpan(dates[2],dates[3]))
    }.getOrNull()?.takeIf { it.before.size<=366 && it.after.size<=366 }
    if (pair==null) Note(label(R.string.j_bad_range))
    FlowRow {
        TextButton(onClick=cancel) { Text(label(R.string.cancel)) }
        Button(enabled=pair!=null,onClick={pair?.let(apply)}) { Text(label(R.string.j_custom_action)) }
    }
}

@Composable
private fun Results(periods: Periods, paired: Boolean, metric: Measure, today: LocalDate, generation: Int,
                    source: JournalSource) {
    val zone=ZoneId.systemDefault()
    var data by remember { mutableStateOf<Change?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry,generation) {
        failed=false
        try {
            data=withContext(Dispatchers.IO) {
                source.analyze(periods,paired,metric,today,zone)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed=true }
    }
    val result=data
    if (failed) {
        Note(label(R.string.j_analysis_error))
        TextButton(onClick={retry++}) { Text(label(R.string.j_retry)) }
    } else if (result==null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else ComparisonSummary(periods,metric,result)
}

@Composable
internal fun ComparisonSummary(periods: Periods,metric: Measure,result: Change) {
    val unit=label(metric.unit)
    val delta=result.difference
    if (delta!=null) {
        val suffix=if (metric.field?.rating==false) label(R.string.j_pp) else unit
        Note(label(R.string.j_change))
        Text(signed(delta)+" "+suffix+(result.percent?.let { "  ·  "+signed(it)+"%" } ?: ""),
            style=MaterialTheme.typography.headlineSmall,color=MaterialTheme.colorScheme.primary)
    } else Note(label(R.string.j_empty))
    val a=result.before
    val b=result.after
    @Composable fun line(name: String, value: (Summary)->String) {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants=true) {},horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Note(name,Modifier.weight(1.25f))
            Text(value(a),Modifier.weight(1f))
            Text(value(b),Modifier.weight(1f))
        }
    }
    val before=label(R.string.j_before)
    val after=label(R.string.j_after)
    line("") { if (it===a) before else after }
    HorizontalDivider()
    line(label(R.string.j_average,unit)) { number(it.mean) }
    line(label(R.string.j_median)) { number(it.median) }
    line(label(R.string.j_spread)) { if (it.low==null) "—" else number(it.low)+"–"+number(it.high) }
    line(label(R.string.j_coverage)) { "${it.valid}/${it.expected}" }
    line(label(R.string.j_used)) { it.used.toString() }
    HorizontalDivider()
    Note(label(metric.method))
    if (metric.method==R.string.j_gaps || metric.method==R.string.j_regular_method) Note(label(R.string.j_sleep_method))
    if (a.expected>=7 || b.expected>=7) {
        Section(label(R.string.j_week))
        val values=(a.rolling+b.rolling).filterNotNull()
        val min=values.minOrNull() ?: 0.0
        val max=values.maxOrNull() ?: 0.0
        WeekLine(label(R.string.j_before),periods.before,a.rolling,min,max)
        WeekLine(label(R.string.j_after),periods.after,b.rolling,min,max)
        Note(label(R.string.j_week_hint))
    }
    Note(label(R.string.j_limits))
}

private fun number(n: Double?) = if (n==null) "—" else String.format(russian,"%.1f",n)
private fun signed(n: Double) = String.format(russian,"%+.1f",n)

@Composable
private fun WeekLine(name: String, span: DateSpan, rows: List<Double?>, low: Double, high: Double) {
    val last=rows.indexOfLast { it!=null }
    if (last<0) { Note(name+" · "+label(R.string.j_week_empty)); return }
    val ink=MaterialTheme.colorScheme.primary
    Text(name+" · "+label(R.string.j_last,span.first.plusDays(last.toLong()).shortDate(),number(rows[last])))
    Canvas(Modifier.fillMaxWidth().height(62.dp).background(MaterialTheme.colorScheme.surfaceContainer)
        .padding(6.dp)) {
        var previous: Offset? = null
        rows.forEachIndexed { index, value ->
            val point=value?.let {
                val y=if (high>low) ((high-it)/(high-low)).toFloat() else .5f
                Offset(size.width*index/(rows.size-1),size.height*y)
            }
            if (point!=null) {
                previous?.let { drawLine(ink,it,point,2.dp.toPx()) }
                drawCircle(ink,2.dp.toPx(),point)
            }
            previous=point
        }
    }
}
