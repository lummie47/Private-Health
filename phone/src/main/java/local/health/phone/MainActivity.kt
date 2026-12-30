package local.health.phone

import android.os.Bundle
import android.view.WindowManager
import local.health.documents.GuardedActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import local.health.storage.*
import androidx.compose.material3.*
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import local.health.analytics.*
import java.time.Duration
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.activity.enableEdgeToEdge
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import android.net.Uri
import java.time.ZoneId
import java.time.Instant
import local.health.model.*

// A burst of receipts must not cancel every read before the first summary can be drawn.
// snapshotFlow collects serially and reads the latest revision after a slow read.
internal suspend fun <T> followReceipts(revision: () -> Int, read: suspend () -> T, show: (T) -> Unit) {
    snapshotFlow(revision).collect {
        val result=read()
        currentCoroutineContext().ensureActive()
        show(result)
    }
}

class MainActivity : GuardedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent { HealthTheme { Dashboard() } }
    }

    @Composable
    private fun Dashboard() {
        var page by rememberSaveable { mutableIntStateOf(0) }
        var filter by rememberSaveable { mutableStateOf<Boolean?>(null) }
        var selected by rememberSaveable { mutableStateOf<Long?>(null) }
        var today by remember { mutableStateOf(LocalDate.now()) }
        var generation by remember { mutableIntStateOf(0) }
        var arrivals by remember { mutableIntStateOf(0) }
        val day = selected?.let { LocalDate.ofEpochDay(it) } ?: today
        // A receipt refreshes the same day. Keep its cards and scroll position until the
        // new snapshot arrives. Day changes and failed reads must never show stale values.
        var state by remember(day, today) { mutableStateOf<SummaryData?>(null) }
        var failure by remember(day, today) { mutableStateOf(false) }
        var status by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var showImport by remember { mutableStateOf(false) }
        val archivePanel=key(page==3) {
            archiveController(page==3 && !busy && !failure,{ busy=it }) { generation++ }
        }
        val scope = rememberCoroutineScope()
        var showRemoval by remember { mutableStateOf(false) }
        var askErase by remember(page) { mutableStateOf(false) }
        var eraseResult by remember(page) { mutableStateOf("") }
        if (page==3 && askErase) {
            ConfirmEdit(label(R.string.erase_prompt),{ askErase=false }) {
                if (!askErase || busy || page!=3) return@ConfirmEdit
                askErase=false
                busy=true
                status=""
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { Vault.open(applicationContext).erasePhoneReadingsAndJournal() }
                        state=null
                        eraseResult=getString(R.string.erase_success)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_:Exception) {
                        eraseResult=getString(R.string.erase_failed)
                    } finally {
                        generation++
                        busy=false
                    }
                }
            }
        }
        if (showRemoval) RemovalDialog(today,{ showRemoval=false }) { n ->
            showRemoval=false
            status=getString(R.string.delete_done,n)
            generation++
        }
        DisposableEffect(Unit) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) showImport=false
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    today = LocalDate.now()
                    generation++
                }
            }
            lifecycle.addObserver(observer)
            val subscription = local.health.storage.SyncChanges.observe {
                runOnUiThread {
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) arrivals++
                }
            }
            onDispose {
                subscription.close()
                lifecycle.removeObserver(observer)
            }
        }
        LaunchedEffect(today) {
            val zone = ZoneId.systemDefault()
            delay((today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(100))
            today = LocalDate.now()
        }
        LaunchedEffect(page, day, today, generation, filter) {
            if (page == 1 || page == 2 || page == 4) return@LaunchedEffect
            val zone = ZoneId.systemDefault()
            val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val until = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            suspend fun loadSummary() = withContext(Dispatchers.IO) {
                runCatching {
                    val vault = Vault.open(applicationContext)
                    val history = vault.history(from, until)
                    // Same indexed daily snapshot as the selected card. Never add cumulative
                    // step counts or interval deltas. Only the overview needs other days.
                    val week=if (page!=0) null else buildMap<LocalDate,Long> {
                        for (date in weekDates(day,today)) {
                            val snapshot=if (date==day) history.steps else {
                                val a=date.atStartOfDay(zone).toInstant().toEpochMilli()
                                val b=date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                                if (b>a) vault.latestToday(a,b).second else null
                            }
                            snapshot?.value?.takeIf { it>=0 && it%1.0==0.0 && it<Long.MAX_VALUE.toDouble() }
                                ?.let { put(date,it.toLong()) }
                        }
                    }
                    SummaryData(history, vault.night(day, zone).asleep, week)
                }
            }
            followReceipts({ arrivals }, { loadSummary() }) { result ->
                failure = result.isFailure
                state = result.getOrNull()
            }
        }
        fun exchange(uri: Uri, load: Boolean) {
            busy = true
            status = ""
            scope.launch {
                status = withContext(Dispatchers.IO) {
                    runCatching {
                        if (load) getString(R.string.loaded, loadCsv(uri))
                        else getString(R.string.saved, saveCsv(uri))
                    }.getOrElse { getString(if (load) R.string.import_failed else R.string.fail) }
                }
                generation++
                busy = false
            }
        }
        val pick=key(page==3) {
            documentPicker({ status=it }) { request,uri ->
                if (!busy && page==3) when (request) {
                    DocumentRequest.IMPORT -> exchange(uri,true)
                    DocumentRequest.MEASUREMENTS -> exchange(uri,false)
                    else -> status=getString(R.string.file_refused)
                }
            }
        }
        if (page == 3 && showImport) {
            ImportDialog(onDismiss = { showImport = false }, onChoose = {
                val allowed=showImport && page==3 && !busy
                showImport=false
                if (allowed) pick(DocumentRequest.IMPORT)
            })
        }
        var editorDraft by remember { mutableStateOf(false) }
        var editorBusy by remember { mutableStateOf(false) }
        var pendingTab by remember { mutableStateOf<Int?>(null) }
        fun go(target: Int, metric: Boolean? = null) {
            showImport=false
            if (page == 1 || page == 4) { editorDraft=false; editorBusy=false }
            if (page == 1) generation++
            filter = metric
            page = target
        }
        pendingTab?.let { target ->
            ConfirmEdit(label(R.string.discard_question), {pendingTab=null}) {
                pendingTab=null
                if (target==0) selected=null
                go(target)
            }
        }
        BackHandler(page != 0 && !editorBusy && !editorDraft) { if (!busy) go(0) }
        Scaffold(bottomBar = {
            HealthNavigation(page) { index ->
                if (busy || (page==1 || page==4) && (index==page || editorBusy)) return@HealthNavigation
                if (editorDraft) pendingTab=index
                else {
                    if (index==0) selected=null
                    go(index)
                }
            }
        }) { insets ->
            Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
                val body = Modifier.widthIn(max = 680.dp).fillMaxSize()
                if (page == 1) {
                    SleepEditor(body,selected,today,generation+arrivals,{ draft, busyNow -> editorDraft=draft; editorBusy=busyNow }) {
                        selected=it.toEpochDay()
                    }
                }
                else if (page == 2) key(filter) {
                    HistoryScreen(body, day, filter, state?.history?.heart?.acquisition == Acquisition.SPOT,
                        generation+arrivals) { night ->
                        selected = night.toEpochDay()
                        go(1)
                    }
                }
                else if (page == 4) JournalScreen(body, day, today, generation+arrivals) { draft, working ->
                    editorDraft = draft
                    editorBusy = working
                }
                else key(page, filter) {
                    val summary = state
                    val direct=BuildConfig.FLAVOR=="direct"
                    val openLink: () -> Unit = {
                        if (direct && !busy && summary!=null) startActivity(android.content.Intent()
                            .setClassName(applicationContext,"local.health.direct.LinkActivity"))
                    }
                    LazyColumn(body, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (page == 0) {
                            item {
                                Overview(day, today, summary, failure, { selected = it.takeUnless { d -> d == today }?.toEpochDay() },
                                    { go(1) }, { go(2, it) })
                            }
                        } else {
                            item { Section(label(R.string.details)) }
                            if (direct) item { WatchAccess(!busy && summary!=null,openLink) }
                            item {
                                LocalFiles(summary?.history?.total,busy,status,{ showImport=true }) {
                                    pick(DocumentRequest.MEASUREMENTS)
                                }
                            }
                            item { archivePanel() }
                            item {
                                TextButton(onClick={ showRemoval=true },enabled=!busy && summary!=null) {
                                    Text(label(R.string.delete_period),color=MaterialTheme.colorScheme.error)
                                }
                            }
                            if (direct) item {
                                TextButton(onClick={ eraseResult=""; askErase=true },enabled=!busy && summary!=null) {
                                    Text(label(R.string.erase_all),color=MaterialTheme.colorScheme.error)
                                }
                                if (eraseResult.isNotEmpty()) Note(eraseResult)
                            }
                        }
                        if (failure) item {
                            Panel {
                                Text(label(R.string.try_again), color = MaterialTheme.colorScheme.error)
                                Button(onClick = { generation++ }) { Text(label(R.string.retry)) }
                            }
                        } else if (busy || summary == null) {
                            item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocalFiles(total: Long?,busy: Boolean,status: String,load: ()->Unit,save: ()->Unit) {
    Panel {
        Section(label(R.string.storage))
        total?.let { Text(label(R.string.samples,it)) }
        HorizontalDivider()
        Text(label(R.string.transfer),style=MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick=load,enabled=!busy && total!=null,modifier=Modifier.fillMaxWidth()) {
            Sign(Glyph.PLUS,side=18.dp)
            Spacer(Modifier.width(8.dp))
            Text(label(R.string.load))
        }
        Note(label(R.string.export_notice))
        OutlinedButton(onClick=save,enabled=!busy && (total ?: 0)>0,modifier=Modifier.fillMaxWidth()) {
            Text(label(R.string.save))
        }
        if (status.isNotEmpty()) Text(status,Modifier.semantics { liveRegion=LiveRegionMode.Polite })
    }
}

@Composable
internal fun WatchAccess(enabled: Boolean, open: () -> Unit) {
    val colors=MaterialTheme.colorScheme
    Surface(onClick=open,enabled=enabled,shape=RoundedCornerShape(24.dp),modifier=Modifier.fillMaxWidth()) {
        Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(46.dp).clip(CircleShape).background(colors.secondaryContainer),
                contentAlignment=Alignment.Center) {
                Sign(Glyph.WATCH,colors.onSecondaryContainer,26.dp)
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Text(label(R.string.direct_title),style=MaterialTheme.typography.titleMedium,
                    fontWeight=FontWeight.SemiBold)
                Note(label(R.string.watch_access))
            }
            Sign(Glyph.NEXT,colors.onSurfaceVariant,20.dp)
        }
    }
}

@Composable
internal fun ImportDialog(onDismiss: () -> Unit, onChoose: () -> Unit,
                          properties: DialogProperties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn)) {
    require(properties.securePolicy==SecureFlagPolicy.SecureOn)
    val title=label(R.string.import_title)
    val decision=rememberEditDecision(title,onDismiss,onChoose)
    AlertDialog(
        properties = properties,
        onDismissRequest = { decision.finish(false) },
        icon = { Sign(Glyph.DATA, MaterialTheme.colorScheme.primary, 28.dp) },
        title = { Text(title) },
        text = {
            GuardDialogTouches()
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label(R.string.import_hint))
                Note(label(R.string.warning))
            }
        },
        confirmButton = { Button(onClick = { decision.finish(true) }) { Text(label(R.string.choose_csv)) } },
        dismissButton = { TextButton(onClick = { decision.finish(false) }) { Text(label(R.string.cancel)) } }
    )
}

internal data class SummaryData(val history: History, val sleep: Duration?, val week: Map<LocalDate,Long>? = null) {
    override fun toString() = "SummaryData(redacted)"
}
internal val russian = Locale.forLanguageTag("ru")
internal fun dateLabel(day: LocalDate) = day.format(DateTimeFormatter.ofPattern("d MMMM yyyy", russian))
private fun stamp(ms: Long, pattern: String = "dd.MM.yyyy  HH:mm") =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern, russian))

@Composable
internal fun Overview(day: LocalDate, today: LocalDate, summary: SummaryData?, failed: Boolean,
                     select: (LocalDate) -> Unit, sleep: () -> Unit, detail: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Note(day.format(DateTimeFormatter.ofPattern(if (day.year==today.year) "EEEE, d MMMM" else "EEEE, d MMMM yyyy", russian))
                    .replaceFirstChar { it.titlecase(russian) })
                Text(label(if (day == today) R.string.today else R.string.overview),
                    style = MaterialTheme.typography.headlineLarge, fontWeight=FontWeight.Bold)
            }
            if (day!=today) FilledTonalButton(onClick={select(today)}) { Text(label(R.string.today)) }
        }
        WeekPanel(day,today,summary?.week,select)
        if (summary == null) {
            if (!failed) Note(label(R.string.checking))
            return@Column
        }
        val minutes = summary.sleep?.toMinutes()
        NightPanel(label(R.string.night_title),
            if (minutes == null) label(R.string.night_empty) else label(R.string.duration,minutes/60,minutes%60),
            label(if (minutes == null) R.string.night_cta else R.string.night_view),sleep)
        Section(label(R.string.day_metrics))
        if (LocalDensity.current.fontScale > 1.18f || androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width < with(LocalDensity.current) { 360.dp.roundToPx() }) {
            MetricCard(true,summary.history.heart,Modifier) { detail(true) }
            MetricCard(false,summary.history.steps,Modifier) { detail(false) }
        } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            MetricCard(true,summary.history.heart,Modifier.weight(1f).fillMaxHeight()) { detail(true) }
            MetricCard(false,summary.history.steps,Modifier.weight(1f).fillMaxHeight()) { detail(false) }
        }
    }
}

private fun Sample.number(): String {
    val n = value ?: return "—"
    if (quality == Quality.INVALID || quality == Quality.NO_CONTACT) return "—"
    return java.text.NumberFormat.getNumberInstance(russian).apply { maximumFractionDigits = 1 }.format(n)
}

@Composable
private fun MetricCard(pulse: Boolean, sample: Sample?, modifier: Modifier, open: () -> Unit) {
    val tint = if (pulse) Color(0xFFEB5975) else Color(0xFF19A88D)
    Surface(onClick = open, modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).background(tint.copy(alpha=.14f),CircleShape),contentAlignment=Alignment.Center) {
                    Sign(if (pulse) Glyph.HEART else Glyph.STEPS,tint,23.dp)
                }
                Spacer(Modifier.weight(1f))
                Sign(Glyph.NEXT,MaterialTheme.colorScheme.onSurfaceVariant,18.dp)
            }
            Text(label(if (pulse) R.string.pulse else R.string.steps),style=MaterialTheme.typography.titleMedium)
            if (sample == null) Note(label(R.string.empty))
            else {
                Text(sample.number(),style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
                Note(label(if (pulse) R.string.bpm else R.string.count) + " · " + stamp(sample.endMs,"HH:mm"))
                Note(label(when {
                    sample.acquisition == Acquisition.SPOT -> R.string.spot
                    pulse -> R.string.measured
                    else -> R.string.daily
                }))
            }
        }
    }
}

internal fun Metric.displayUnit() = when (this) {
    Metric.HR -> R.string.bpm
    Metric.STEPS, Metric.STEPS_DAILY -> R.string.count
    Metric.DISTANCE_DAILY, Metric.ELEVATION_GAIN_DAILY -> R.string.metres
    Metric.FLOORS_DAILY -> R.string.floor_unit
    Metric.CALORIES_DAILY -> R.string.kcal
}

@Composable
internal fun SampleRow(s: Sample) {
    val title = when(s.metric) {
        Metric.HR -> R.string.pulse
        Metric.STEPS -> R.string.steps_delta
        Metric.STEPS_DAILY -> R.string.steps_daily
        Metric.DISTANCE_DAILY -> R.string.distance
        Metric.ELEVATION_GAIN_DAILY -> R.string.elevation
        Metric.FLOORS_DAILY -> R.string.floors
        Metric.CALORIES_DAILY -> R.string.calories
    }
    val quality = when (s.quality) {
        Quality.LOW -> R.string.low
        Quality.VALID -> R.string.measured
        Quality.NO_CONTACT -> R.string.no_contact
        Quality.UNKNOWN -> R.string.no_quality
        Quality.UNRELIABLE -> R.string.unreliable
        Quality.INVALID -> R.string.invalid
    }
    Panel {
        Text(label(title) + "   " + s.number() + " " + label(s.metric.displayUnit()),
            style = MaterialTheme.typography.titleMedium)
        Note(stamp(s.endMs, "dd.MM.yyyy  HH:mm:ss") + " · " + label(quality))
        if (s.metric == Metric.HR) Note(label(if (s.acquisition == Acquisition.SPOT) R.string.spot else R.string.passive))
    }
}
