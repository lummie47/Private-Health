package local.health.watch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import local.health.storage.*
import java.time.*
import java.time.format.DateTimeFormatter

private fun QuickKind.title() = when(this) {
    QuickKind.BEDTIME -> R.string.bedtime
    QuickKind.READING -> R.string.reading
    QuickKind.AWAKE -> R.string.awake
    QuickKind.CARE -> R.string.archived_mark
    QuickKind.UP -> R.string.up
    QuickKind.NAP -> R.string.nap
}

private fun QuickMark.timestamp() = Instant.ofEpochMilli(at).atZone(ZoneId.of(zone))
    .format(DateTimeFormatter.ofPattern("dd.MM · HH:mm"))

@Composable
internal fun MarkAction(kind: QuickKind, onClick: () -> Unit) {
    Action(label(kind.title())) { onClick() }
}

@Composable
internal fun QuickMarks(back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var marks by remember { mutableStateOf<List<QuickMark>?>(null) }
    var writing by remember { mutableStateOf(false) }
    var recent by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<QuickMark?>(null) }
    var error by remember { mutableStateOf(false) }
    fun update(operation: (Vault) -> QuickMark? = { null }) {
        if (writing) return
        writing = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val vault = Vault.open(context)
                    operation(vault) to vault.recentMarks()
                }
            }
            error = result.isFailure
            marks = result.getOrNull()?.second
            saved = result.getOrNull()?.first
            writing = false
            list.scrollToItem(0)
        }
    }
    fun previous() {
        if (writing) return
        when {
            recent -> recent = false
            saved != null -> saved = null
            else -> back()
        }
    }
    LaunchedEffect(Unit) { update() }
    LaunchedEffect(recent) { list.scrollToItem(0) }
    BackHandler { previous() }
    LazyColumn(Modifier.fillMaxSize().background(Color.Black)
        .bezel(list), state=list,
        contentPadding=PaddingValues(horizontal=24.dp,vertical=30.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        val added = saved
        val rows = marks
        when {
            error -> {
                item { Detail(label(R.string.mark_failure)) }
                item { Action(label(R.string.refresh),enabled = !writing) { update() } }
            }
            rows == null || writing -> item { Detail(label(R.string.checking)) }
            added != null -> {
                item { Heading(label(R.string.mark_saved)) }
                item { Detail(label(added.kind.title()) + "\n" + added.timestamp()) }
                item { Action(label(R.string.mark_done), primary=true) { back() } }
                item { Action(label(R.string.mark_undo)) { update { it.undoMark(added.id); null } } }
            }
            recent -> {
                item { Heading(label(R.string.recent_marks)) }
                if (rows.isEmpty()) item { Detail(label(R.string.no_marks)) }
                items(rows,key={it.id}) { mark ->
                    Column(Modifier.fillMaxWidth().padding(vertical=4.dp),
                        horizontalAlignment=Alignment.CenterHorizontally) {
                        Heading(label(mark.kind.title()))
                        Detail(mark.timestamp())
                        Action(label(R.string.mark_undo)) { update { it.undoMark(mark.id); null } }
                    }
                }
            }
            else -> {
                item { Heading(label(R.string.mark_now)) }
                items(QuickKind.editable) { kind ->
                    MarkAction(kind) { update { it.markNow(kind) } }
                }
                item { Detail(label(R.string.mark_note)) }
                item { Action(label(R.string.recent_marks)) { recent = true } }
            }
        }
        if (added == null) item { Action(label(R.string.back),enabled = !writing) { previous() } }
    }
}
