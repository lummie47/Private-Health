package local.health.phone

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.*
import local.health.analytics.*
import local.health.model.*
import local.health.storage.Vault
import local.health.storage.ObservationHistory

private fun Series.title() = when (this) {
    Series.ALL -> R.string.everything
    Series.PULSE, Series.SPOT -> R.string.pulse
    Series.STEPS -> R.string.steps
    Series.DISTANCE -> R.string.distance
    Series.ELEVATION -> R.string.elevation
    Series.FLOORS -> R.string.floors
    Series.CALORIES -> R.string.calories
    Series.SLEEP -> R.string.sleep
}

internal fun LocalDate.shortDate() = format(DateTimeFormatter.ofPattern("dd.MM.yy", russian))

@Composable
internal fun SeriesPicker(type: Series, select:(Series)->Unit) {
    val main=listOf(Series.PULSE,Series.STEPS,Series.SLEEP)
    val more=listOf(Series.ALL,Series.DISTANCE,Series.ELEVATION,Series.FLOORS,Series.CALORIES)
    val active=if (type==Series.SPOT) Series.PULSE else type
    var expanded by remember { mutableStateOf(false) }
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        main.forEach { series ->
            FilterChip(active==series,{ if (active!=series) select(series) },{ Text(label(series.title())) })
        }
        Box {
            val additional=active in more
            FilterChip(additional,{ expanded=true },{
                Text(label(if(additional) active.title() else R.string.more_metrics))
            },trailingIcon={Sign(Glyph.NEXT,side=14.dp)})
            DropdownMenu(expanded,{expanded=false}) {
                more.forEach { series ->
                    DropdownMenuItem(text={Text(label(series.title()))},onClick={
                        expanded=false
                        if (active!=series) select(series)
                    },modifier=Modifier.semantics { selected=active==series })
                }
            }
        }
    }
}

private fun ObservationHistory.dayEvents(window: ChartWindow) = events(window.from,window.until)?.let {
    activityPoints(it,Span(Instant.ofEpochMilli(window.from),Instant.ofEpochMilli(window.until)),Instant.now())
}

private suspend fun trend(series: Series, window: ChartWindow, snapshot: ObservationHistory?, sleepVault: (() -> Vault)? = null): Trend {
    val builder = TrendBuilder(series,window)
    val context = currentCoroutineContext()
    if (series == Series.SLEEP) {
        val vault=requireNotNull(sleepVault)()
        val cutoff = vault.boundary()
        val first = nightWindow(window.first,window.zone,cutoff).start.toEpochMilli()
        val end = nightWindow(window.last,window.zone,cutoff).end.toEpochMilli()
        val edits = vault.sleep(first,end)
        repeat(window.days) { index ->
            context.ensureActive()
            val span = nightWindow(window.first.plusDays(index.toLong()),window.zone,cutoff)
            val a = span.start.toEpochMilli()
            val b = span.end.toEpochMilli()
            val changes = edits.filter { it.start < b && it.end > a }.map { it.correction() }
            builder.sleep(index,summarize(span,emptyList(),changes).asleep)
        }
    } else requireNotNull(snapshot).scanTrend(series,window.from,window.until) {
        context.ensureActive()
        builder.observe(it)
    }
    return builder.finish()
}

@Composable
internal fun HistoryScreen(modifier: Modifier, day: LocalDate, pulse: Boolean?, spot: Boolean,
                           generation: Int, edit: (LocalDate) -> Unit) {
    val app = LocalContext.current.applicationContext
    HistoryBrowser(modifier,day,pulse,spot,generation,edit,
        { Vault.open(app).observations() },{ Vault.open(app) })
}

@Composable
internal fun HistoryBrowser(modifier: Modifier, day: LocalDate, pulse: Boolean?, spot: Boolean,
                            generation: Int, edit: (LocalDate) -> Unit, observations: () -> ObservationHistory,
                            sleepVault: () -> Vault) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    var type by rememberSaveable { mutableStateOf(when (pulse) {
        true -> if (spot) Series.SPOT else Series.PULSE
        false -> Series.STEPS
        null -> Series.PULSE
    }) }
    var endDay by rememberSaveable { mutableLongStateOf(minOf(day,today).toEpochDay()) }
    var width by rememberSaveable { mutableIntStateOf(if (pulse == null) 7 else 1) }
    var custom by rememberSaveable { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val end = LocalDate.ofEpochDay(endDay)
    val window = ChartWindow(end.minusDays(width-1L),end,zone)
    val heading = if (width == 1) dateLabel(end) else window.first.shortDate() + " – " + end.shortDate()
    fun choose(date: LocalDate, earliest: LocalDate?, latest: LocalDate, done: (LocalDate) -> Unit) {
        context.dayDialog(date,latest,earliest,done).show()
    }

    key(type,window,retry) {
        val history = type == Series.ALL
        val sleep = type == Series.SLEEP
        val state = rememberLazyListState()
        val scope = rememberCoroutineScope()
        var chart by remember { mutableStateOf<Trend?>(null) }
        val pulseChart=type==Series.PULSE || type==Series.SPOT
        val overlay=window.days==1 && pulseChart
        var focus by remember { mutableStateOf<LocalDate?>(null) }
        var points by remember { mutableStateOf<List<ActivityPoint>?>(emptyList()) }
        var rows by remember { mutableStateOf<List<Sample>>(emptyList()) }
        var cursors by remember { mutableStateOf(listOf<Sample?>(null)) }
        var snapshot by remember { mutableStateOf<ObservationHistory?>(null) }
        var pending by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        var loadedRevision by remember { mutableIntStateOf(-1) }
        var displayed by remember { mutableIntStateOf(0) }
        val from = if (history) 0L else window.from
        val until = if (history) Long.MAX_VALUE else window.until
        var busy by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf(false) }
        fun reload() {
            pending=false
            cursors=listOf(null)
            revision++
        }
        LaunchedEffect(snapshot,generation,revision) {
            val current = snapshot ?: return@LaunchedEffect
            if (loadedRevision!=revision) return@LaunchedEffect
            try {
                if (withContext(Dispatchers.IO) {
                    current.hasNewer(type,from,until) || (pulseChart && current.newerEvents(from,until))
                }) {
                    if (focus==null && !busy && cursors.size==1 && state.firstVisibleItemIndex==0 &&
                        state.firstVisibleItemScrollOffset==0 && !state.isScrollInProgress)
                        reload()
                    else pending=true
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error=true }
        }
        LaunchedEffect(cursors.size,revision) {
            val pageChanged = displayed!=cursors.size
            busy = true
            error = false
            val series = type
            val cursor = cursors.last()
            val previous = snapshot
            val paging = previous!=null && loadedRevision==revision
            val loaded = chart
            val existing = points
            try {
                val result = withContext(Dispatchers.IO) {
                    val view = if (sleep) null else if (paging) previous else observations()
                    val graph = if (history) null else if (paging) loaded else trend(series,window,view,sleepVault)
                    val entries = view?.historyPage(series,from,until,cursor).orEmpty()
                    val events=if (!overlay || paging) existing else requireNotNull(view).dayEvents(window)
                    Triple(view,graph to events,entries)
                }
                snapshot=result.first
                chart=result.second.first
                points=result.second.second
                rows=result.third
                loadedRevision=revision
                displayed=cursors.size
                if (pageChanged && paging && state.firstVisibleItemIndex > 0) state.scrollToItem(1)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            } catch (_: LinkageError) {
                error = true
            } finally { busy = false }
        }
        val plot = chart
        val position = if (plot!=null && (plot.count>0 || !points.isNullOrEmpty())) rememberChartPosition(plot,type,window) else null
        val detail=focus
        val view=snapshot
        if (detail!=null && view!=null) {
            if (LocalOnBackPressedDispatcherOwner.current!=null) BackHandler { focus=null }
            DayChart(modifier,type,window,detail,view,pending,error,{ focus=it },{ focus=null })
        } else Column(modifier) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state, contentPadding=PaddingValues(horizontal=18.dp,vertical=16.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                item {
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Section(label(R.string.log_title))
                        SeriesPicker(type) { type=it }
                        if (!history) {
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                val earlier = label(R.string.earlier)
                                val later = label(R.string.later)
                                IconButton(onClick={ endDay -= width.toLong() },
                                    modifier=Modifier.semantics { contentDescription=earlier }) { Sign(Glyph.BACK) }
                                TextButton(onClick={ choose(end,null,today) { endDay = it.toEpochDay() } },
                                    modifier=Modifier.weight(1f)) { Text(heading) }
                                IconButton(onClick={ endDay = minOf(end.plusDays(width.toLong()),today).toEpochDay() },
                                    modifier=Modifier.semantics { contentDescription=later },
                                    enabled=end<today) { Sign(Glyph.NEXT) }
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                val year = ChronoUnit.DAYS.between(end.minusYears(1),end).toInt()
                                listOf(1,7,30,90,year).forEach { count ->
                                    FilterChip(!custom && count == width,{ width=count; custom=false },
                                        { Text(if (count==year) label(R.string.year) else label(R.string.days,count)) })
                                }
                                FilterChip(custom,{
                                    choose(window.first,null,today) { start ->
                                        val limit = minOf(start.plusDays(365),today)
                                        choose(end.coerceIn(start,limit),start,limit) { last ->
                                            width = ChronoUnit.DAYS.between(start,last).toInt()+1
                                            endDay = last.toEpochDay()
                                            custom = true
                                        }
                                    }
                                },{ Text(label(R.string.custom)) })
                            }
                            if (type == Series.SPOT || type == Series.PULSE) {
                                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    listOf(Series.PULSE, Series.SPOT).forEach { mode ->
                                        FilterChip(mode == type,{ type=mode },{
                                            Text(label(if (mode==Series.SPOT) R.string.spot else R.string.passive))
                                        })
                                    }
                                }
                            }
                            if (plot!=null) {
                                if (points==null) Note(label(R.string.graph_events_overflow))
                                if (position!=null) TrendPanel(plot,type,window,edit,position,points.orEmpty(),
                                    openDay=if (view!=null && !busy && !error) ({ focus=it }) else null)
                                else if (!error) Panel {
                                    Note(label(when {
                                        sleep -> R.string.no_marks
                                        rows.isNotEmpty() -> R.string.no_valid
                                        else -> R.string.readings_empty
                                    }))
                                    GraphExample(type)
                                    if (sleep) Button(onClick={edit(end)}) { Text(label(R.string.interval)) }
                                }
                            }
                        }
                    }
                }
                if (error) item {
                    Panel {
                        Note(label(R.string.try_again))
                        Button(onClick={ retry++ }) { Text(label(R.string.retry)) }
                    }
                } else if (busy && displayed!=cursors.size) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (!sleep) {
                    if (rows.isEmpty() && history) item {
                        Panel {
                            Note(label(R.string.empty))
                        }
                    }
                    if (rows.isNotEmpty()) {
                        item {
                            Column {
                                Section(label(R.string.history))
                                Note(label(R.string.source))
                                if (history) Note(label(R.string.all_days))
                            }
                        }
                        items(rows.take(50),key={it.id}) { SampleRow(it) }
                        item {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
                                verticalAlignment=Alignment.CenterVertically) {
                                TextButton(enabled=cursors.size>1,onClick={ cursors=cursors.dropLast(1) }) { Text(label(R.string.later)) }
                                Text(label(R.string.page,cursors.size))
                                TextButton(enabled=rows.size>50,onClick={ cursors=cursors+rows[49] }) { Text(label(R.string.earlier)) }
                            }
                            TextButton(onClick={ scope.launch { state.scrollToItem(0) } }) { Text(label(R.string.top)) }
                        }
                    }
                }
            }
            // New readings must not push the chart or the row under the user's finger down.
            if (pending && !busy && !error) {
                FilledTonalButton(onClick={ reload(); scope.launch { state.scrollToItem(0) } },
                    modifier=Modifier.fillMaxWidth().padding(horizontal=18.dp)) {
                    Text(label(R.string.history_refresh))
                }
            }
        }
    }
}

@Composable
internal fun DayChartHeader(title: String, range: ChartWindow, date: LocalDate,
                            choose: (LocalDate)->Unit, back: ()->Unit) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick=back) {
            Sign(Glyph.BACK)
            Text(label(R.string.back_to_range))
        }
        Spacer(Modifier.weight(1f))
        Text(title,style=MaterialTheme.typography.titleMedium,modifier=Modifier.widthIn(max=180.dp))
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        val earlier=label(R.string.earlier)
        val later=label(R.string.later)
        IconButton(onClick={ choose(date.minusDays(1)) },enabled=date>range.first,
            modifier=Modifier.semantics { contentDescription=earlier }) { Sign(Glyph.BACK) }
        Text(dateLabel(date),modifier=Modifier.weight(1f).semantics { liveRegion=LiveRegionMode.Polite },
            textAlign=androidx.compose.ui.text.style.TextAlign.Center,style=MaterialTheme.typography.titleMedium)
        IconButton(onClick={ choose(date.plusDays(1)) },enabled=date<range.last,
            modifier=Modifier.semantics { contentDescription=later }) { Sign(Glyph.NEXT) }
    }
}

/** Browse the original read boundary without disturbing the range, zoom, comparison or list position. */
@Composable
private fun DayChart(modifier: Modifier, type: Series, range: ChartWindow, date: LocalDate,
                     view: ObservationHistory, pending: Boolean, failed: Boolean,
                     choose: (LocalDate)->Unit, back: ()->Unit) {
    val title=label(if (type==Series.SPOT) R.string.spot else type.title())
    Column(modifier.padding(horizontal=18.dp)) {
        DayChartHeader(title,range,date,choose,back)
        if (date.atStartOfDay(range.zone).toLocalDate()!=date) {
            Panel { Note(label(R.string.empty)) }
        } else key(view,date) {
            val day=ChartWindow(date,date,range.zone)
            val heart=type==Series.PULSE || type==Series.SPOT
            var plot by remember { mutableStateOf<Trend?>(null) }
            var events by remember { mutableStateOf<List<ActivityPoint>?>(emptyList()) }
            var error by remember { mutableStateOf(false) }
            var retry by remember { mutableIntStateOf(0) }
            LaunchedEffect(retry) {
                error=false
                try {
                    val result=withContext(Dispatchers.IO) {
                        val trend=trend(type,day,view)
                        trend to if (heart) view.dayEvents(day) else emptyList()
                    }
                    events=result.second
                    plot=result.first
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error=true }
                catch (_: LinkageError) { error=true }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical=10.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if (failed) Note(label(R.string.try_again))
                else if (pending) Note(label(R.string.day_has_updates))
                val graph=plot
                if (error) {
                    Note(label(R.string.try_again))
                    Button(onClick={ retry++ }) { Text(label(R.string.retry)) }
                } else if (graph==null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    if (events==null) Note(label(R.string.graph_events_overflow))
                    if (graph.count>0 || !events.isNullOrEmpty())
                        TrendPanel(graph,type,day,null,events=events.orEmpty(),demo=false)
                    else Panel { Note(label(R.string.no_day_graph)) }
                }
            }
        }
    }
}
