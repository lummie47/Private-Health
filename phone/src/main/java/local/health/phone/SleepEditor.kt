package local.health.phone

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.*
import local.health.analytics.*
import local.health.analytics.State as Mark
import local.health.storage.*

@Composable
internal fun durationLabel(d: Duration?) = if (d==null) label(R.string.no_marks)
    else label(R.string.duration,d.toMinutes()/60,d.toMinutes()%60)

@Composable
internal fun SleepEditor(modifier: Modifier, selected: Long?, today: LocalDate, generation: Int,
                         guard: (Boolean, Boolean) -> Unit, select: (LocalDate) -> Unit) {
    val app=LocalContext.current.applicationContext
    NightEditor(modifier,selected,today,generation,guard,select,{ Vault.open(app).nightBook }) { day, zone ->
        Vault.open(app).loadNight(day,zone)
    }
}

private typealias NightAccess = suspend (LocalDate,ZoneId) -> NightData

@Composable
internal fun NightEditor(modifier: Modifier, selected: Long?, today: LocalDate, generation: Int,
                         guard: (Boolean, Boolean) -> Unit, select: (LocalDate) -> Unit,
                         book: () -> NightBook, access: NightAccess) {
    // Following today must not move an open draft to another night at midnight.
    val morning=remember(selected) { selected?.let(LocalDate::ofEpochDay) ?: today }
    key(morning) { NightScreen(modifier,morning,generation,guard,select,book,access) }
}

@Composable
private fun NightScreen(modifier: Modifier, morning: LocalDate, generation: Int, guard: (Boolean, Boolean) -> Unit,
                        select: (LocalDate) -> Unit, book: () -> NightBook, access: NightAccess) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // Keep the displayed timeline and any pending edits in the same time zone until navigation.
    val zone = remember { ZoneId.systemDefault() }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var report by remember { mutableStateOf<NightData?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf<SleepDraft?>(null) }
    var compare by remember { mutableStateOf(false) }
    var boundary by remember { mutableStateOf<LocalTime?>(null) }
    var reset by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Night?>(null) }
    var showLog by remember { mutableStateOf(false) }
    var showFiles by remember { mutableStateOf(false) }
    var requested by remember { mutableStateOf<Int?>(null) }
    val latestGeneration by rememberUpdatedState(generation)
    var touching by remember { mutableStateOf(false) }

    var committed by remember { mutableStateOf<Int?>(null) }
    var draftBase by remember { mutableStateOf<NightData?>(null) }

    fun refresh(success: Int? = null, write: ((NightBook) -> Unit)? = null) {
        if (busy) return
        requested = generation
        busy = true
        message = ""
        scope.launch {
            // A committed write and a failed subsequent read must never look like a failed write.
            val saved = write?.let { action ->
                withContext(Dispatchers.IO) { runCatching { action(book()) }.isSuccess }
            }
            if (saved==true) {
                committed = success
                draft = null
                draftBase = null
                preview = null
                compare = false
            }
            val fresh = withContext(Dispatchers.IO) { runCatching { access(morning,zone) }.getOrNull() }
            val previous=draftBase
            val changed=previous!=null && fresh!=null &&
                (previous.revision!=fresh.revision || previous.window!=fresh.window)
            if (changed) {
                // Never clear a previously selected interval over a different revision.
                draft=draft?.copy(replace=null)
                preview=null
                draftBase=fresh
            }
            report=fresh
            val done=committed?.let { resources.getString(it) }
            message=when {
                fresh==null && done!=null -> resources.getString(R.string.sleep_saved_reload)
                fresh==null && draft!=null -> resources.getString(R.string.sleep_draft_reload)
                fresh==null -> resources.getString(R.string.sleep_read_failed)
                changed -> resources.getString(R.string.sleep_changed)
                saved==false && draft!=null -> resources.getString(R.string.sleep_draft_failed)
                saved==false -> resources.getString(R.string.sleep_fail)
                else -> done.orEmpty()
            }
            if (fresh!=null) committed=null
            busy = false
            if (write!=null || fresh==null) scroll.scrollTo(0)
        }
    }

    val data = report
    val edit = draft
    val editing = edit != null
    SideEffect { guard(editing,busy) }
    // Keep an open night interactive. One pending read covers a burst of receipts.
    // New receipts during IO must not cancel the read or be lost when it completes.
    val pending = requested != generation
    val defer = busy || editing || compare || boundary!=null || reset || showFiles ||
        showLog || touching || scroll.isScrollInProgress || scroll.canScrollBackward
    LaunchedEffect(requested,pending,defer) {
        if (requested==null) {
            if (!busy) refresh()
            return@LaunchedEffect
        }
        // A failed read requires an explicit retry. Never flash the error panel on every receipt.
        if (!pending || defer || data==null) return@LaunchedEffect
        delay(300)
        val revision=latestGeneration
        val fresh=try {
            withContext(Dispatchers.IO) { access(morning,zone) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        ensureActive()
        if (busy || draft!=null || touching || scroll.isScrollInProgress || scroll.canScrollBackward ||
            compare || boundary!=null || reset || showFiles || showLog) return@LaunchedEffect
        requested=revision
        report=fresh
        if (fresh==null) message=resources.getString(R.string.sleep_read_failed)
    }
    BackHandler(enabled=editing || compare || busy) {
        if (!busy) { if (editing) discard = true else compare = false }
    }
    fun update(next: SleepDraft?) {
        if (busy || next==draft) return
        draftBase=if (next==null) null else report
        draft = next
        preview = null
        compare = false
        message = ""
    }
    fun begin(next: SleepDraft) {
        update(next)
        scope.launch { scroll.animateScrollTo(0) }
    }
    fun validChanges(d: SleepDraft, info: NightData): List<Segment> {
        val changes = d.patches(info.window,Instant.now())
        for ((span,_) in changes) for (edge in listOf(span.start,span.end)) {
            val local = edge.atZone(zone).toLocalDateTime()
            require(zone.rules.getValidOffsets(local).size == 1)
        }
        return changes
    }
    LaunchedEffect(edit,data) {
        if (edit == null || data == null) return@LaunchedEffect
        val changes = runCatching { validChanges(edit,data) }.getOrNull()
        if (changes == null) { message = resources.getString(R.string.edit_error); return@LaunchedEffect }
        preview = withContext(Dispatchers.Default) { data.current.preview(data.window,changes) }
    }
    fun invalid() { message = resources.getString(R.string.edit_error) }

    fun export(uri: android.net.Uri?, comparison: Boolean) {
        if (uri == null || busy) return
        busy = true
        val snapshot = report
        scope.launch {
            message = withContext(Dispatchers.IO) {
                runCatching {
                    val count = if (comparison) context.writeLocalReport(uri) { requireNotNull(snapshot).exportComparison(it) }
                        else context.saveCsv(uri,edits=true)
                    resources.getString(R.string.saved,count)
                }.getOrElse { resources.getString(R.string.fail) }
            }
            busy = false
        }
    }
    val pick=documentPicker({ message=it }) { request,uri ->
        when (request) {
            DocumentRequest.CORRECTIONS -> export(uri,false)
            DocumentRequest.COMPARISON -> export(uri,true)
            else -> message=resources.getString(R.string.file_refused)
        }
    }

    // Observe without consuming touches. A timeline drag can begin before a draft exists.
    Column(modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            touching=true
            try {
                while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) Unit
            } finally { touching=false }
        }
    }.verticalScroll(scroll).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Box(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val earlier = label(R.string.earlier)
                val later = label(R.string.later)
                IconButton(onClick={select(morning.minusDays(1))},enabled = !busy && !editing,
                    modifier=Modifier.semantics { contentDescription=earlier }) { Sign(Glyph.BACK) }
                TextButton(onClick={
                    context.chooseDay(morning,LocalDate.now().plusDays(1)) { select(it) }
                },enabled=!busy && !editing,modifier=Modifier.weight(1f)) {
                    Text(label(R.string.night,dateLabel(morning)),style=MaterialTheme.typography.titleMedium)
                }
                IconButton(onClick={select(morning.plusDays(1))},enabled=!busy && !editing && morning<=LocalDate.now(),
                    modifier=Modifier.semantics { contentDescription=later }) { Sign(Glyph.NEXT) }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter))
        }
        val fieldError=editing && data!=null && message==resources.getString(R.string.edit_error)
        if (data==null) {
            if (!busy && message.isNotEmpty()) Panel {
                Section(label(committed ?: R.string.sleep_unavailable))
                Text(message,Modifier.semantics { liveRegion=LiveRegionMode.Polite })
                Button(onClick={refresh()},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
                    Text(label(R.string.sleep_reload))
                }
            }
            return@Column
        }
        if (message.isNotEmpty() && !fieldError) Text(message,Modifier.semantics { liveRegion=LiveRegionMode.Polite },
            color=if (editing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        val visible = if (compare) data.before ?: data.current else preview ?: data.current
        val modified = preview?.let { it.segments != data.current.segments } == true
        if (!editing) {
            NightPanel(label(if (compare) R.string.before_edit else R.string.sleep),
                durationLabel(visible.asleep),label(R.string.night_manual))
            if (!compare && data.suggestions.isNotEmpty()) Panel {
                Section(label(R.string.suggest_sleep))
                Note(label(R.string.suggest_sleep_hint))
                for (segment in data.suggestions) {
                    OutlinedButton(onClick={ begin(SleepDraft(segment)) },enabled=!busy) {
                        Text(segment.span.start.clock(zone,true)+" – "+segment.span.end.clock(zone,true))
                    }
                }
            }
        }
        Panel {
            if (editing) {
                Note(label(R.string.preview_night))
                Note(label(R.string.timeline,zone.id))
                if (data.current.asleep==null && visible.asleep==null) {
                    Section(label(R.string.no_marked_sleep))
                } else Section(durationLabel(data.current.asleep) + " → " + durationLabel(visible.asleep))
            } else {
                Text(label(R.string.timeline,zone.id),style=MaterialTheme.typography.titleMedium)
                if (data.before != null) {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilterChip(compare,{compare=true},{Text(label(R.string.before_edit))},enabled=!busy)
                        FilterChip(!compare,{compare=false},{Text(label(R.string.after_edit))},enabled=!busy)
                    }
                }
            }
            SleepTimeline(data,visible,edit,!compare && !busy,{ if (editing) update(it) else begin(it) },{ invalid() })
            if (edit != null) {
                EditControls(data,edit,!busy,{ update(it) },{ invalid() })
                if (fieldError) Text(message,color=MaterialTheme.colorScheme.error)
                if (preview!=null && !modified) Note(label(R.string.no_change))
                Button(onClick={
                    val patches = runCatching { validChanges(edit,data) }.getOrNull()
                    if (patches == null) invalid()
                    else refresh(R.string.edited) { vault -> data.save(vault,patches) }
                },enabled=!busy && modified && edit.selection.state in Mark.editable,
                    modifier=Modifier.fillMaxWidth().heightIn(min=50.dp)) {
                    Text(label(R.string.save_change))
                }
                TextButton(onClick={update(null)},enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text(label(R.string.discard_draft)) }
            } else if (!compare) {
                Button(onClick={
                    val end = minOf(data.window.end,Instant.now().truncatedTo(ChronoUnit.MINUTES))
                    if (end <= data.window.start) invalid()
                    else {
                        val span = Span(maxOf(data.window.start,end.minusSeconds(1800)),end)
                        begin(SleepDraft(Segment(span,Mark.ASLEEP)))
                    }
                },enabled=!busy,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
                    Sign(Glyph.PLUS,side=18.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(label(R.string.interval))
                }
                if (data.active.isNotEmpty()) {
                    TextButton(onClick={refresh(R.string.undone) { data.undo(it) }},enabled=!busy) { Text(label(R.string.undo)) }
                }
            } else TextButton(onClick={compare=false}) { Text(label(R.string.after_edit)) }
        }
        if (!editing) {
            NightStats(visible,if (compare) data.beforePulse else data.currentPulse)
            val known = visible.segments.filter { it.state != Mark.UNKNOWN }
            if (known.isNotEmpty()) Panel {
                Section(label(R.string.episodes))
                known.forEach { segment ->
                    Row(Modifier.fillMaxWidth().clickable(enabled=!busy && !compare) { begin(SleepDraft(segment,segment)) }
                        .heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically) {
                        Spacer(Modifier.size(12.dp).background(segment.state.tint(),RoundedCornerShape(4.dp)))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(label(segment.state.title()),fontWeight=FontWeight.SemiBold)
                            Note(segment.span.start.clock(zone) + " – " + segment.span.end.clock(zone))
                        }
                        if (!compare) Sign(Glyph.NEXT)
                    }
                }
            }
            if (!compare) {
                PhoneMarks(data,!busy,select,{ kind ->
                    refresh(R.string.event_saved) { it.markNow(kind) }
                },{ id -> refresh(R.string.undone) { check(it.undoMark(id)==1) } })
                Panel {
                    TextButton(onClick={showLog = !showLog}) { Text(label(R.string.edit_log)) }
                    if (showLog) {
                        if (data.history.isEmpty()) Note(label(R.string.no_marks))
                        data.history.groupBy { it.batch }.values.toList().asReversed().forEach { group ->
                            val first = group.first()
                            HorizontalDivider()
                            Text(Instant.ofEpochMilli(first.created).clock(zone,true) +
                                if (first.undone != null) " · " + label(R.string.edit_cancelled) else "")
                            for (record in group) {
                                val seg = record.correction().replacement
                                Note(seg.span.start.clock(zone) + " – " + seg.span.end.clock(zone) + " · " + label(seg.state.title()))
                            }
                        }
                    }
                    TextButton(onClick={
                        context.clockDialog(data.cutoff) { boundary=it }.show()
                    },enabled=!busy) { Text(label(R.string.cutoff,data.cutoff.toString())) }
                    if (known.isNotEmpty()) TextButton(onClick={reset=true},enabled=!busy) {
                        Text(label(R.string.reset_night),color=MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick={showFiles = !showFiles}) { Text(label(R.string.sleep_files)) }
                    if (showFiles) {
                        Note(label(R.string.edits_warning))
                        OutlinedButton(onClick={
                            pick(DocumentRequest.CORRECTIONS)
                        },enabled=!busy) { Text(label(R.string.edits_save)) }
                        if (data.before!=null) OutlinedButton(onClick={
                            pick(DocumentRequest.COMPARISON)
                        },enabled=!busy) { Text(label(R.string.compare_export)) }
                    }
                }
            }
        }
    }
    if (discard) ConfirmEdit(label(R.string.discard_question), {discard=false}) { discard=false; update(null) }
    if (reset && data!=null) ConfirmEdit(label(R.string.reset_question),{ reset=false }) {
        reset=false
        val changes=data.current.segments.filter { it.state!=Mark.UNKNOWN }.map { it.copy(state=Mark.UNKNOWN) }
        refresh(R.string.edited) { data.save(it,changes) }
    }
    boundary?.let { cutoff ->
        ConfirmEdit(label(R.string.cutoff_question,cutoff.toString()),{boundary=null}) {
            boundary=null
            refresh(R.string.cutoff_saved) { it.setCutoff(cutoff.toSecondOfDay()/60) }
        }
    }
}
