package local.health.watch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.*
import local.health.model.SpotGate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun local.health.documents.GuardedActivity.SpotScreen(tick: Int, permission: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val granted = remember(tick) { context.allowed(heartPermission) }
    var running by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableIntStateOf(R.string.spot_intro) }
    var completed by remember { mutableStateOf<SpotResult?>(null) }
    val active = running != null
    val phase by SpotSession.phase.collectAsState()
    val view = androidx.compose.ui.platform.LocalView.current
    val measuring = active && !saving && phase!=SpotSession.Phase.STOPPING
    DisposableEffect(view,measuring) {
        val previous = view.keepScreenOn
        if (measuring) view.keepScreenOn = true
        onDispose { if (measuring) view.keepScreenOn = previous }
    }

    fun cancel() {
        if (!saving) running?.cancel()
    }
    fun begin() {
        if (running != null || SpotSession.phase.value!=SpotSession.Phase.IDLE ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        completed = null
        progress = 0
        notice = R.string.spot_wait
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val point = context.measureSpot(hint = { notice=it }) {
                    progress = it
                    if (it>0) notice=R.string.spot_wait
                }
                ensureActive()
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) throw CancellationException()
                saving = true
                withContext(Dispatchers.IO) { context.storeSpot(point) }
                completed = point
                notice = R.string.spot_saved
            } catch (_: CancellationException) {
                notice = R.string.spot_cancelled
            } catch (error: SpotFailure) {
                notice = error.messageId
            } catch (_: SecurityException) {
                notice = R.string.spot_denied
            } catch (_: Exception) {
                notice = if (saving) R.string.spot_storage else R.string.spot_service
            } catch (_: LinkageError) {
                notice = R.string.spot_storage
            } finally {
                saving = false
                running = null
            }
        }
        running = job
        job.start()
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); cancel() }
    }
    BackHandler { if (running != null) cancel() else back() }
    val message=when {
        phase==SpotSession.Phase.STOPPING -> R.string.spot_stopping
        phase==SpotSession.Phase.FAILED -> R.string.spot_stop_failed
        !active && phase==SpotSession.Phase.ACTIVE -> R.string.spot_busy
        notice==R.string.spot_stop_failed -> R.string.spot_stopped
        else -> notice
    }
    SpotPanel(granted,active,saving,progress,message,completed,
        start=::begin,permission=permission,cancel=::cancel,back=back,
        retryStop={
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) scope.launch {
                if (SpotSession.retryStop()) notice=R.string.spot_stopped
            }
        })
}

/** The display reads only the supplied state. A pending sample is never shown as a result. */
@Composable
internal fun SpotPanel(granted: Boolean, active: Boolean, saving: Boolean, progress: Int,
                       notice: Int, completed: SpotResult?, start: () -> Unit,
                       permission: () -> Unit, cancel: () -> Unit, back: () -> Unit,
                       retryStop: () -> Unit) {
    val scroll = rememberScrollState()
    val searching = notice==R.string.spot_wait || notice==R.string.spot_contact_wait || notice==R.string.spot_retrying
    LaunchedEffect(active,granted,if (searching) R.string.spot_wait else notice) { scroll.scrollTo(0) }
    val result=completed!=null && !active && notice==R.string.spot_saved
    Column(Modifier.fillMaxSize().background(Color.Black)
        .bezel(scroll).verticalScroll(scroll).padding(horizontal=24.dp, vertical=if (result) 21.dp else 25.dp),
        horizontalAlignment=Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.spacedBy(if (result) 3.dp else 7.dp)) {
        if (result) {
            val stamp = Instant.ofEpochMilli(completed.measured).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("HH:mm:ss"))
            Detail(label(R.string.at_time,stamp))
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                val number = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
                Text(number.format(completed.bpm),color=Color(0xFFFF98AA),fontSize=31.sp,
                    fontWeight=androidx.compose.ui.text.font.FontWeight.Bold)
                Detail(label(R.string.bpm))
            }
        } else Heading(label(R.string.hr))
        if (active && !saving && searching) {
            Row(Modifier.width(100.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                repeat(SpotGate.REQUIRED) { index ->
                    Box(Modifier.weight(1f).height(5.dp).background(
                        if (index<progress) Color(0xFFFF98AA) else Color(0xFF39353E),
                        androidx.compose.foundation.shape.RoundedCornerShape(3.dp)))
                }
            }
            if (notice!=R.string.spot_wait) Detail(label(notice))
            else Detail(label(R.string.spot_progress))
            Action(label(R.string.spot_cancel)) { cancel() }
            if (notice==R.string.spot_wait) Detail(label(R.string.spot_wait))
        } else {
            Detail(label(if (saving) R.string.spot_saving else notice))
            if (!active) {
                if (notice==R.string.spot_stop_failed) {
                    Action(label(R.string.spot_retry_stop),primary=true,onClick=retryStop)
                } else if (notice!=R.string.spot_stopping && notice!=R.string.spot_busy) {
                    if (granted) Action(label(if (completed==null) R.string.spot_start else R.string.spot_again),
                        primary=true,onClick=start)
                    else Action(label(R.string.spot_access), primary=true,onClick=permission)
                }
                Box(Modifier.widthIn(max=100.dp)) { Action(label(R.string.back),onClick=back) }
            }
        }
    }
}
