package local.health.watch

import android.os.Bundle
import android.view.WindowManager
import local.health.documents.GuardedActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import local.health.model.Sample
import java.time.LocalDate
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
import local.health.documents.PickerNotice
import local.health.documents.localPicker
import androidx.wear.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest.permission.ACTIVITY_RECOGNITION
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class WatchSnapshot(val latest: Pair<Sample?,Sample?>, val observations: Boolean?, val canImport: Boolean=false) {
    override fun toString() = "WatchSnapshot(redacted)"
}

class MainActivity : GuardedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        setContent {
            var page by rememberSaveable { mutableIntStateOf(0) }
            var tick by remember { mutableIntStateOf(0) }
            var noticeTick by remember { mutableIntStateOf(0) }
            val scope = rememberCoroutineScope()
            var status by remember { mutableStateOf("") }
            var files by remember(page) { mutableStateOf<WatchSnapshot?>(null) }
            val personal = BuildConfig.APPLICATION_ID==PERSONAL_WATCH
            var reading by remember { mutableStateOf<Pair<Sample?,Sample?>?>(null) }
            var observedDay by remember { mutableStateOf<LocalDate?>(null) }
            LaunchedEffect(observedDay) {
                val date = observedDay ?: return@LaunchedEffect
                val midnight = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant()
                delay((midnight.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(100))
                if ((page == 0 || page == 2) && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                    tick++ else observedDay = null
            }
            var busy by remember { mutableStateOf(false) }
            var loading by remember { mutableStateOf(true) }
            val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
            val migrate = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { tick++ }
            var csvAvailable by remember(page) { mutableStateOf<Boolean?>(null) }
            val save = key(page==2) {
                localPicker(WatchCsv,{ notice ->
                    status=when (notice) {
                        PickerNotice.STARTED -> ""
                        PickerNotice.CANCELLED -> getString(R.string.csv_cancelled)
                        else -> getString(R.string.no_picker)
                    }
                }) { _,uri ->
                    if (page==2 && !busy && csvAvailable==true) {
                        busy = true
                        scope.launch {
                            try {
                                val count=withContext(Dispatchers.IO) { applicationContext.saveCsv(uri) }
                                status=getString(R.string.done,count)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                status=getString(R.string.csv_failed)
                            } finally {
                                busy=false
                            }
                        }
                    } else {
                        status=getString(R.string.no_picker)
                    }
                }
            }
            var requestTotals by remember { mutableStateOf(false) }
            var requestSleep by remember { mutableStateOf(false) }
            var requestResume by remember { mutableStateOf(false) }
            var plan by remember { mutableStateOf<local.health.model.PassivePlan?>(null) }
            var initialized by remember { mutableStateOf(false) }
            var foreground by remember { mutableStateOf(false) }
            var askErase by remember { mutableStateOf(false) }
            fun change(start: Boolean, extra: Boolean = false) {
                busy = true
                scope.launch {
                    status = withContext(Dispatchers.IO) {
                        runCatching { withTimeout(15000) { applicationContext.configure(start,extra,requestSleep && allowed(ACTIVITY_RECOGNITION),requestResume) } }
                            .getOrElse { getString(R.string.failed) }
                    }
                    initialized = false
                    busy = false
                    tick++
                }
            }
            DisposableEffect(Unit) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        tick++
                        foreground=true
                    }
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                        foreground=false
                        askErase=false
                    }
                }
                lifecycle.addObserver(observer)
                val prefs=control()
                val changes=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
                    if (key=="lastAction") initialized=false
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        if (key=="lastAction") tick++
                        if (key=="gap" || key==GapNotice.READ) noticeTick++
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(changes)
                val subscription = local.health.storage.SyncChanges.observe {
                    runOnUiThread {
                        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) tick++
                    }
                }
                onDispose {
                    subscription.close()
                    prefs.unregisterOnSharedPreferenceChangeListener(changes)
                    lifecycle.removeObserver(observer)
                }
            }
            LaunchedEffect(tick, page) {
                if (page in 3..6) { loading=false; return@LaunchedEffect }
                // Preserve visible rows, list position and focus during a resume refresh.
                val target = page
                val zone = ZoneId.systemDefault()
                val day = LocalDate.now(zone)
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val vault = Vault.open(applicationContext)
                        val latest = vault.latestToday(day.atStartOfDay(zone).toInstant().toEpochMilli(),
                            day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                        if (target == 2) {
                            val observations=vault.hasObservations()
                            val canImport=personal && !observations && BuildConfig.OWNER_PIN.isNotEmpty() &&
                                runCatching {
                                    applicationContext.migrationPeer(false)
                                    vault.requireWatchRestoreTarget()
                                }.isSuccess
                            WatchSnapshot(latest,observations,canImport)
                        } else WatchSnapshot(latest,null)
                    }.getOrNull()
                }
                observedDay = day
                reading = result?.latest
                if (target == 1) {
                    plan = withContext(Dispatchers.IO) {
                        runCatching { Vault.open(applicationContext).passivePlan() }.getOrNull()
                    }
                    if (!initialized) {
                        requestTotals = plan?.types?.any { it.activityTotal } == true
                        requestSleep = plan?.sleep == true && control().getString("lastAction",null)=="registered"
                        requestResume = plan?.afterBoot == true && control().getBoolean("resume",false)
                        initialized = true
                    }
                }
                if (target == 2 || result == null) {
                    files = result
                    csvAvailable=if (result?.observations==true) {
                        withContext(Dispatchers.IO) { WatchCsv.available(applicationContext) }
                    } else null
                }
                loading = false
            }
            val action = remember(tick,page) { control().getString("lastAction", null) }
            val restoring by restoringPassive.collectAsState()
            val waiting = action=="restoring" || restoring && action=="restart_required"
            val currentBoot=remember(action,foreground) {
                runCatching { bootCount() }.getOrDefault(-1)
            }
            val registered = action == "registered" && currentBoot>=0 &&
                runCatching { control().getInt("registeredBoot",-1)==currentBoot }.getOrDefault(false)
            LaunchedEffect(foreground,registered) {
                if (foreground && registered) withContext(Dispatchers.IO) {
                    runCatching { applicationContext.reviewPassiveAccess() }
                }
            }
            val gap = remember(tick,page,noticeTick) { GapNotice.history(control()) }
            val pendingGap = remember(tick,page,noticeTick) { GapNotice.pending(control()) }
            val state = label(if (waiting) R.string.restoring else when(action) {
                "registered" -> if (registered) R.string.requested else R.string.restart_required
                "stopped" -> R.string.stopped
                "permission_lost" -> R.string.permission_lost
                "restart_required" -> R.string.restart_required
                else -> R.string.idle
            })
            fun navigate(target: Int) {
                if (!busy) { status = ""; page = target; loading = reading == null || target == 2 }
            }
            fun openLink() {
                if (BuildConfig.FLAVOR=="direct" && !busy)
                    startActivity(android.content.Intent().setClassName(applicationContext,
                        "local.health.direct.LinkActivity"))
            }
            fun previous() = navigate(if (page==2) 3 else 0)
            BackHandler(page in 1..3 || page == 6) { previous() }
            val lists = rememberSaveableStateHolder()
            MaterialTheme {
                if (page==3 && askErase && personal) {
                    EraseReadingsPrompt({ askErase=false }) {
                        if (!askErase || busy || page!=3 || !foreground ||
                            lifecycle.currentState!=androidx.lifecycle.Lifecycle.State.RESUMED) return@EraseReadingsPrompt
                        askErase=false
                        busy=true
                        scope.launch {
                            try {
                                val erased=withContext(Dispatchers.IO) {
                                    Vault.open(applicationContext).eraseWatchReadings(applicationContext.bootCount())
                                }
                                if (erased) {
                                    reading=null
                                    FaceUpdates.notify(applicationContext,immediate=true)
                                    passiveRevision.value=Any()
                                }
                                status=getString(if (erased) R.string.erase_success else R.string.erase_wait)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_:Exception) {
                                status=getString(R.string.erase_failed)
                            } finally {
                                busy=false
                                tick++
                            }
                        }
                    }
                }
                else if (page == 4) SpotScreen(tick, { request.launch(heartPermission) }) { navigate(0) }
                else if (page == 5) QuickMarks { navigate(0) }
                else if (page == 6) WatchWeek(tick) { navigate(0) }
                else lists.SaveableStateProvider(page) {
                    val list = rememberLazyListState()
                    LazyColumn(
                        Modifier.fillMaxSize().background(Color.Black)
                            .bezel(list),
                        state = list,
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (page == 0) {
                            item {
                                if (loading) Detail(label(R.string.checking))
                                else if (reading == null) Detail(label(R.string.storage_error))
                                else Measurements(reading?.first,reading?.second)
                            }
                            item { HomeActions({ navigate(4) }, { navigate(5) }) }
                            item { Action(label(R.string.week_steps)) { navigate(6) } }
                            item { Action(label(R.string.control), state) { navigate(1) } }
                            if (pendingGap!=null) item {
                                GapReminder {
                                    if (!GapNotice.dismiss(control(),pendingGap)) noticeTick++
                                }
                            }
                            if (reading==null && !loading) item { Action(label(R.string.refresh)) { tick++ } }
                            item { Action(label(R.string.settings)) { navigate(3) } }
                        } else {
                            item { Heading(label(when(page) {
                                1 -> R.string.eco
                                2 -> R.string.local_files
                                else -> R.string.settings
                            })) }
                            if (busy || loading) item { Detail(label(R.string.checking)) }
                            if (status.isNotEmpty()) item { Detail(status) }
                            if (page!=3 && !loading && reading == null) item { Detail(label(R.string.storage_error)) }
                            if (page == 1 && waiting) {
                                item { RestoreControls(busy) { change(false) } }
                            } else if (page == 1) {
                                item { Detail(state) }
                                if (registered) item {
                                    Action(label(R.string.stop),enabled = !busy) { change(false) }
                                }
                                if (!registered) item { Detail(label(R.string.hint)) }
                                item { Heading(label(R.string.permissions)) }
                                listOf(heartPermission to R.string.hr, backgroundPermission to R.string.background,
                                    ACTIVITY_RECOGNITION to R.string.steps).forEach { (permission, title) ->
                                    item {
                                        val granted = remember(tick,permission) { allowed(permission) }
                                        if (granted) Detail(label(R.string.permission,label(title)))
                                        else Action(label(title),enabled = !busy &&
                                            (permission != backgroundPermission || allowed(heartPermission))) {
                                            request.launch(permission)
                                        }
                                    }
                                }
                                item {
                                    if (allowed(ACTIVITY_RECOGNITION)) {
                                        Action(label(if (requestSleep) R.string.with_sleep else R.string.without_sleep),
                                            enabled=!busy) { requestSleep=!requestSleep }
                                        Detail(label(R.string.sleep_opt_in))
                                        Action(label(if (requestTotals) R.string.extra_on else R.string.extra_off),
                                            enabled=!busy && initialized) { requestTotals=!requestTotals }
                                        Detail(label(R.string.extra_hint))
                                    }
                                    Action(label(if (requestResume) R.string.resume_yes else R.string.resume_no),
                                        enabled=!busy && initialized) { requestResume=!requestResume }
                                    Detail(label(R.string.resume_hint))
                                    val ready = allowed(ACTIVITY_RECOGNITION) || (allowed(heartPermission) && allowed(backgroundPermission))
                                    Action(label(if (registered) R.string.apply_changes else R.string.enable),
                                        enabled = !busy && initialized && !loading && reading != null && ready, primary = !registered) {
                                        change(true,requestTotals && allowed(ACTIVITY_RECOGNITION))
                                    }
                                }
                                if (!registered && action!=null && action!="stopped") item {
                                    Action(label(R.string.stop),enabled = !busy) { change(false) }
                                }
                                if (registered) item {
                                    plan?.takeIf { it.boot==currentBoot }?.let {
                                        Detail(label(R.string.collecting,it.description(applicationContext)))
                                    }
                                    Detail(label(if (control().getBoolean("resume",false)) R.string.resume_active else R.string.resume_inactive))
                                }
                            } else if (page == 2 && !loading) {
                                files?.let { snapshot ->
                                    if (snapshot.canImport && !registered) item {
                                        Action(label(R.string.copy_title),enabled=!busy) {
                                            migrate.launch(android.content.Intent().setClassName(packageName,IMPORT_ACTIVITY))
                                        }
                                    }
                                    if (snapshot.observations==false) item { Detail(label(R.string.no_local_files)) }
                                    if (snapshot.observations==true && csvAvailable!=null) {
                                        csvOptions(csvAvailable==true,busy) { save(Unit) }
                                    }
                                }
                            } else if (page == 3) {
                                settingsRows(BuildConfig.FLAVOR=="direct",!busy,::openLink) { navigate(2) }
                                if (personal) item {
                                    Action(label(R.string.erase_readings),enabled=!busy) { status=""; askErase=true }
                                }
                                if (gap) item { Detail(label(R.string.gap_history)) }
                            }
                            item {
                                if (page==1 && waiting) RestoreBack(busy) { navigate(0) }
                                else Action(label(R.string.back),enabled = !busy) { previous() }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun EraseReadingsPrompt(cancel:()->Unit, confirm:()->Unit) {
    BackHandler { cancel() }
    val list=rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().background(Color.Black).bezel(list),state=list,
        contentPadding=PaddingValues(horizontal=28.dp,vertical=34.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(9.dp)) {
        item { Heading(label(R.string.erase_title)) }
        item { Detail(label(R.string.erase_scope)) }
        item { Action(label(R.string.back),primary=true,onClick=cancel) }
        item { Action(label(R.string.erase_confirm),onClick=confirm) }
    }
}

private fun time(ms: Long,pattern: String = "HH:mm") = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern(pattern))

internal fun androidx.compose.foundation.lazy.LazyListScope.settingsRows(
    direct: Boolean, enabled: Boolean, security: () -> Unit, files: () -> Unit
) {
    if (direct) item { Action(label(R.string.security),enabled=enabled,onClick=security) }
    item { Action(label(R.string.local_files),enabled=enabled,onClick=files) }
}

@Composable
internal fun Measurements(heart: Sample?,steps: Sample?) {
    val enlarged = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (enlarged) 1.dp else 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Canvas(Modifier.size(16.dp)) {
                val u = size.width/24
                drawPath(Path().apply {
                    moveTo(12*u,21*u)
                    cubicTo(-8*u,9*u,7*u,-2*u,12*u,7*u)
                    cubicTo(17*u,-2*u,32*u,9*u,12*u,21*u)
                },Color(0xFFFF8199))
            }
            Detail(if (heart != null) label(R.string.at_time,time(heart.endMs)) else label(R.string.hr))
        }
        if (heart == null) Box(Modifier.heightIn(min=38.dp),contentAlignment=Alignment.Center) {
            Detail(label(R.string.no_pulse))
        }
        else Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(heart.value),
                color = Color.White, fontWeight=FontWeight.Bold, fontSize=if (enlarged) 27.sp else 34.sp)
            Detail(label(R.string.bpm))
        }
        if (steps == null) Detail(label(R.string.no_steps))
        else {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                Heading(java.text.NumberFormat.getIntegerInstance().format(steps.value))
                Detail(label(R.string.steps_time,time(steps.endMs)))
            }
        }
    }
}

@Composable
internal fun Action(title: String, subtitle: String? = null, primary: Boolean = false,
                   enabled: Boolean = true, onClick: () -> Unit) {
    val ink = when {
        !enabled -> Color(0xFF95969F)
        primary -> Color(0xFF072D26)
        else -> Color.White
    }
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(26.dp))
        .background(if (primary && enabled) Color(0xFF94E8CD) else Color(0xFF202329))
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick).padding(horizontal=10.dp, vertical=8.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        Text(title,color=ink,textAlign=TextAlign.Center,style=MaterialTheme.typography.labelMedium)
        if (subtitle != null) Text(subtitle,color=ink,textAlign=TextAlign.Center,style=MaterialTheme.typography.bodySmall)
    }
}

@Composable internal fun Detail(text: String) {
    Text(text, color = Color(0xFFD4DDDA), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
}

@Composable internal fun GapReminder(dismiss: () -> Unit) {
    Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Detail(label(R.string.gap))
        Action(label(R.string.gap_hide),onClick=dismiss)
    }
}

@Composable internal fun RestoreControls(busy: Boolean, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Detail(label(R.string.restore_hint))
        Action(label(R.string.cancel_restore),enabled=!busy,primary=true,onClick=cancel)
    }
}

@Composable internal fun RestoreBack(busy: Boolean, back: () -> Unit) {
    Box(Modifier.widthIn(max=92.dp)) { Action(label(R.string.back),enabled=!busy,onClick=back) }
}

@Composable internal fun Heading(text: String) {
    Text(text, color = Color(0xFF92F0CB), textAlign = TextAlign.Center)
}
