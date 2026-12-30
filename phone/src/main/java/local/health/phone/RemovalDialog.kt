package local.health.phone

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import local.health.storage.RemovalPreview
import local.health.storage.Vault

@Composable
internal fun RemovalDialog(today: LocalDate, close: () -> Unit, removed: (Long) -> Unit) {
    val context=LocalContext.current
    val zone=remember { ZoneId.systemDefault() }
    RemovalEditor(today,zone,close,removed,
        { day,action -> context.chooseDay(day,today,action) },
        { from,until -> Vault.open(context).previewRemoval(from,until) },
        { plan -> Vault.open(context).confirmRemoval(plan) }) { dismiss,content ->
        RemovalFrame(dismiss,content=content)
    }
}

@Composable
internal fun RemovalFrame(dismiss: () -> Unit,
                          properties: DialogProperties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
                          content: @Composable () -> Unit) {
    require(properties.securePolicy==SecureFlagPolicy.SecureOn)
    Dialog(onDismissRequest=dismiss,properties=properties) {
        GuardDialogTouches()
        content()
    }
}

@Composable
internal fun RemovalEditor(today: LocalDate, zone: ZoneId, close: () -> Unit, removed: (Long) -> Unit,
                           pick: (LocalDate,(LocalDate)->Unit)->Unit,
                           preview: (Long,Long)->RemovalPreview, apply: (RemovalPreview)->Long,
                           frame: @Composable (() -> Unit, @Composable () -> Unit) -> Unit) {
    val scope=rememberCoroutineScope()
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var first by remember { mutableStateOf(today) }
    var last by remember { mutableStateOf(today) }
    var plan by remember { mutableStateOf<RemovalPreview?>(null) }
    var agreed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    fun reset() {
        generation++
        agreed=false
        plan=null
        failed=false
    }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event ->
            if (event==Lifecycle.Event.ON_PAUSE || event==Lifecycle.Event.ON_STOP) reset()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            reset()
        }
    }
    fun choose(start: Boolean) {
        if (busy || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val request=++generation
        pick(if (start) first else last) { value ->
            if (!busy && generation==request && value<=today &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                reset()
                if (start) first=value else last=value
            }
        }
    }
    val dismiss={ if (!busy) { reset(); close() } }
    frame(dismiss) {
        val shown=plan
        val confirm=shown!=null && shown.count>0
        val colors=MaterialTheme.colorScheme
        Surface(shape=MaterialTheme.shapes.extraLarge,color=colors.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(label(if (confirm) R.string.delete_confirm else R.string.delete_period),
                    style=MaterialTheme.typography.headlineSmall)
                Note(label(R.string.delete_scope))
                if (confirm) key(shown) {
                    Text(if (first==last) dateLabel(first) else label(R.string.delete_range,dateLabel(first),dateLabel(last)),
                        style=MaterialTheme.typography.titleMedium)
                    Note(zone.id)
                    Text(label(R.string.delete_count,shown.count),style=MaterialTheme.typography.titleMedium)
                    TextButton(enabled=!busy,onClick={ if (!busy) reset() }) { Text(label(R.string.delete_edit)) }
                    HorizontalDivider()
                    Note(label(R.string.delete_warning))
                    Row(Modifier.fillMaxWidth().toggleable(agreed,enabled=!busy,role=Role.Checkbox) {
                        if (!busy && shown===plan) agreed=it
                    }.heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(checked=agreed,onCheckedChange=null,enabled=!busy)
                        Spacer(Modifier.width(12.dp))
                        Text(label(R.string.delete_ack),style=MaterialTheme.typography.bodyMedium)
                    }
                    Button(enabled=!busy && agreed,modifier=Modifier.fillMaxWidth(),
                        colors=ButtonDefaults.buttonColors(containerColor=colors.error,contentColor=colors.onError),
                        onClick={
                            if (busy || !agreed || shown!==plan || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                                return@Button
                            busy=true
                            agreed=false
                            scope.launch {
                                try {
                                    val count=withContext(Dispatchers.IO) { apply(shown) }
                                    reset()
                                    removed(count)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    reset()
                                    failed=true
                                } finally { busy=false }
                            }
                        }) { Text(label(R.string.delete_permanent)) }
                } else {
                    Note(zone.id)
                    OutlinedButton(onClick={
                        choose(true)
                    },enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(label(R.string.delete_start,dateLabel(first))) }
                    OutlinedButton(onClick={
                        choose(false)
                    },enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(label(R.string.delete_end,dateLabel(last))) }
                    if (first>last) Text(label(R.string.delete_invalid),color=colors.error)
                    if (shown?.count==0L) Note(label(R.string.delete_empty))
                    if (failed) Text(label(R.string.delete_changed),color=colors.error)
                    Button(enabled=!busy && first<=last && shown==null,modifier=Modifier.fillMaxWidth(),onClick={
                        if (busy || plan!=null || first>last || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                            return@Button
                        busy=true
                        failed=false
                        val from=first
                        val through=last
                        val request=++generation
                        scope.launch {
                            try {
                                val result=withContext(Dispatchers.IO) {
                                    preview(from.atStartOfDay(zone).toInstant().toEpochMilli(),
                                        through.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                                }
                                if (generation==request) plan=result
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                if (generation==request) failed=true
                            } finally { busy=false }
                        }
                    }) { Text(label(R.string.delete_preview)) }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick=dismiss,enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(label(R.string.cancel)) }
            }
        }
    }
}
