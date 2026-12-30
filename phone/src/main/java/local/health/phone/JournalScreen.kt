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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.*

internal val JournalField.title get() = when (this) {
    JournalField.ENERGY -> R.string.j_energy
    JournalField.MOOD -> R.string.j_mood
    JournalField.STRESS -> R.string.j_stress
    JournalField.REST -> R.string.j_rest
    JournalField.CAFFEINE -> R.string.j_caffeine
    JournalField.ILLNESS -> R.string.j_illness
    JournalField.WORKOUT -> R.string.j_workout
    JournalField.ALCOHOL, JournalField.CARE -> R.string.j_legacy
}

@Composable
internal fun JournalScreen(modifier: Modifier, initial: LocalDate, today: LocalDate, generation: Int,
                           guard: (Boolean,Boolean) -> Unit) {
    val app=LocalContext.current.applicationContext
    val source=remember(app) {
        JournalSource({ Vault.open(app).notebook }) { periods,paired,metric,day,zone ->
            val vault=Vault.open(app)
            val view=if (metric.daily!=null || metric.title==R.string.j_pulse) vault.observations() else null
            val days=vault.comparisonDays(periods.before,metric,day,zone,view) +
                vault.comparisonDays(periods.after,metric,day,zone,view)
            local.health.analytics.compare(days,periods,paired,ratio=metric.field==null)
        }
    }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    pending?.let { action ->
        ConfirmEdit(label(R.string.discard_question),{ pending=null }) {
            pending=null
            action()
        }
    }
    JournalContent(modifier,initial,today,generation,guard,source) { pending=it }
}

@Composable
internal fun JournalContent(modifier: Modifier, initial: LocalDate, today: LocalDate, generation: Int,
                            guard: (Boolean,Boolean)->Unit, source: JournalSource, askDiscard: (()->Unit)->Unit) {
    var analysis by remember { mutableStateOf(false) }
    val comparison=remember { ComparisonOptions() }
    var day by remember { mutableStateOf(minOf(initial,today)) }
    var dirty by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun protect(draft: Boolean, working: Boolean) {
        dirty=draft
        busy=working
        guard(draft,working)
    }
    fun navigate(action: () -> Unit) {
        if (busy) return
        if (dirty) askDiscard { protect(false,false); action() }
        else action()
    }
    Column(modifier.imePadding().padding(horizontal=16.dp)) {
        JournalTabs(analysis,busy) { next -> navigate { analysis=next } }
        if (analysis) Events(today,generation,::protect,source,comparison,askDiscard)
        else key(day) {
            Diary(day,today,::protect,source,askDiscard) { next -> if (day!=next) navigate { day=next } }
        }
    }
}

@Composable
internal fun JournalText(value: String, title: Int, limit: Int, multiline: Boolean = false, change: (String)->Unit) {
    var rejected by remember(title,limit,value) { mutableStateOf(false) }
    val action=when {
        multiline -> ImeAction.Default
        title==R.string.j_tags -> ImeAction.Next
        else -> ImeAction.Done
    }
    PrivateInput {
        OutlinedTextField(value,{
            rejected=it.length>limit
            if (!rejected) change(it)
        },Modifier.fillMaxWidth(),
            label={Text(label(title))},singleLine=!multiline,minLines=if (multiline) 3 else 1,maxLines=if (multiline) 7 else 1,
            keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,imeAction=action),
            isError=rejected,
            supportingText=when {
                rejected -> { {Text(label(R.string.j_too_long,limit),Modifier.semantics { liveRegion=LiveRegionMode.Polite })} }
                value.length>=limit-20 -> { {Text("${value.length}/$limit")} }
                else -> null
            })
    }
}

@Composable
private fun ColumnScope.Diary(day: LocalDate, today: LocalDate, guard: (Boolean,Boolean)->Unit,
                              source: JournalSource, askDiscard: (()->Unit)->Unit, select: (LocalDate)->Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var original by remember { mutableStateOf<Revision<JournalEntry>?>(null) }
    var recent by remember { mutableStateOf(emptyList<LocalDate>()) }
    var draft by remember { mutableStateOf(JournalEntry(day)) }
    val baseline = original?.value ?: JournalEntry(day)
    val dirty = baseline != draft
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Int?>(null) }
    SideEffect { guard(dirty,busy) }
    fun discard() = askDiscard { draft=baseline }
    BackHandler(dirty || busy) { if (!busy) discard() }

    fun refresh(message: Int? = null, update: (Notebook)->Unit = {}) {
        if (busy) return
        busy=true
        scope.launch {
            try {
                val (row,dates) = withContext(Dispatchers.IO) {
                    val book = source.book()
                    update(book)
                    book.journal(day,day).singleOrNull() to book.recent()
                }
                original=row
                draft=row?.value ?: JournalEntry(day)
                recent=dates
                ready=true
                status=message?.let { resources.getString(it) }.orEmpty()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status=resources.getString(R.string.j_error) }
            finally { busy=false }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    val pick=documentPicker({ status=it }) { request,uri ->
        if (request==DocumentRequest.JOURNAL && !busy) {
            busy=true
            scope.launch {
                status=withContext(Dispatchers.IO) {
                    runCatching {
                        val count = app.writeLocalReport(uri) { source.book().export(it) }
                        resources.getString(R.string.saved,count)
                    }.getOrElse { resources.getString(R.string.fail) }
                }
                busy=false
            }
        }
    }
    confirm?.let { question ->
        ConfirmEdit(label(question),{confirm=null}) {
            confirm=null
            when (question) {
                R.string.j_warning -> pick(DocumentRequest.JOURNAL)
                else -> original?.let { row ->
                    val undo = question==R.string.j_ask_undo
                    refresh(if (undo) R.string.j_saved else R.string.j_deleted) { it.remove(row,undo) }
                }
            }
        }
    }
    val scroll = rememberScrollState()
    Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.SpaceBetween,
        modifier=Modifier.fillMaxWidth()) {
        TextButton(onClick={context.chooseDay(day,today,select)}) { Text(dateLabel(day)) }
        if (day!=today) TextButton(onClick={select(today)}) { Text(label(R.string.today)) }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (status.isNotBlank()) Note(status,Modifier.semantics { liveRegion=LiveRegionMode.Polite })
    if (!ready) {
        if (!busy) TextButton(onClick={refresh()}) { Text(label(R.string.j_retry)) }
        return
    }
    Column(Modifier.weight(1f).verticalScroll(scroll),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        fun edit(entry: JournalEntry) { if (!busy) { draft=entry; status="" } }
        JournalQuestions(draft,::edit)
        Panel {
            JournalText(draft.tags,R.string.j_tags,240) { edit(draft.copy(tags=it)) }
            JournalText(draft.note,R.string.j_note,4000,true) { edit(draft.copy(note=it)) }
            Note(label(R.string.j_personal))
            if (!dirty && original!=null) {
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    if (original?.canUndo==true) TextButton(enabled=!busy,onClick={confirm=R.string.j_ask_undo}) {
                        Text(label(R.string.j_undo))
                    }
                    TextButton(enabled=!busy,onClick={confirm=R.string.j_ask_delete}) {
                        Text(label(R.string.j_delete),color=MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        if (recent.isNotEmpty()) Panel {
            Section(label(R.string.j_recent))
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                recent.forEach { d -> FilterChip(day==d,{select(d)},{Text(d.shortDate())}) }
            }
            TextButton(enabled=!dirty && !busy,onClick={confirm=R.string.j_warning}) { Text(label(R.string.j_export)) }
        }
        Spacer(Modifier.height(4.dp))
    }
    if (dirty) Row(Modifier.padding(vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        TextButton(enabled=!busy,onClick=::discard) { Text(label(R.string.cancel)) }
        Button(onClick={
            val entry=draft
            val seq=original?.seq
            refresh(R.string.j_saved) { it.save(entry,seq) }
        },enabled=!busy && !draft.empty,modifier=Modifier.weight(1f)) { Text(label(R.string.j_save)) }
    }
}

@Composable
internal fun JournalTabs(analysis:Boolean,busy:Boolean,select:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical=8.dp).height(IntrinsicSize.Min),
        horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        listOf(R.string.j_day,R.string.j_compare).forEachIndexed { index,name ->
            val active=analysis==(index==1)
            val style=if (active) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
            Button(onClick={if (!active) select(index==1)},colors=style,enabled=!busy,
                contentPadding=PaddingValues(horizontal=10.dp,vertical=10.dp),
                modifier=Modifier.weight(1f).fillMaxHeight().semantics { selected=active }) {
                Text(label(name),textAlign=androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

@Composable
internal fun JournalQuestions(draft: JournalEntry, edit: (JournalEntry) -> Unit) {
    Panel {
        Section(label(R.string.j_rating))
        Note(label(R.string.j_hint))
        JournalField.editable.filter { it.rating }.forEach { field ->
            val title = label(field.title)
            Text(title,style=MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for (n in 1..5) {
                    FilterChip(draft.answers[field]==n,{edit(draft.toggle(field,n))},
                        label={ Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) { Text(n.toString()) } },
                        modifier=Modifier.weight(1f).semantics { contentDescription="$title $n" })
                }
            }
        }
    }
    Panel {
        Section(label(R.string.j_factors))
        Note(label(R.string.j_unknown))
        if (draft.answers.keys.any { it !in JournalField.editable }) Note(label(R.string.j_legacy))
        JournalField.editable.filterNot { it.rating }.forEach { field ->
            val title = label(field.title)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(title,Modifier.weight(1f))
                for (n in 1 downTo 0) {
                    val answer = label(if (n==1) R.string.j_yes else R.string.j_no)
                    FilterChip(draft.answers[field]==n,{edit(draft.toggle(field,n))},{Text(answer)},
                        Modifier.semantics { contentDescription="$title $answer" })
                }
            }
        }
    }
}
