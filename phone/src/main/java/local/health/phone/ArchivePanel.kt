package local.health.phone

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import local.health.storage.ArchiveAction
import local.health.storage.archive

internal class PairedRestore : IllegalStateException()

private val ArchiveAction.request get() = when (this) {
    ArchiveAction.CREATE -> DocumentRequest.BACKUP
    ArchiveAction.CHECK -> DocumentRequest.VERIFY
    ArchiveAction.RESTORE -> DocumentRequest.RESTORE
}

private val ArchiveAction.caption: Int get() = when (this) {
    ArchiveAction.CREATE -> R.string.archive_create
    ArchiveAction.CHECK -> R.string.archive_check
    ArchiveAction.RESTORE -> R.string.archive_restore
}

@Composable
internal fun archiveController(enabled: Boolean, busy: (Boolean) -> Unit, refresh: () -> Unit): @Composable () -> Unit {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var selected by remember(lifecycle) { mutableStateOf<ArchivePrompt?>(null) }
    DisposableEffect(lifecycle) { onDispose { selected?.cancel() } }
    val pick=documentPicker({ status=it }) { request,uri ->
        val action=ArchiveAction.entries.singleOrNull { it.request==request }
        if (enabled && !working && selected==null && action!=null) {
            selected=ArchivePrompt.create(lifecycle,action,uri) {
                selected=null
                status=context.getString(if (action==ArchiveAction.CREATE) R.string.archive_create_cancelled
                    else R.string.file_cancelled)
            }
            if (selected==null) status=context.getString(R.string.file_refused)
        } else status=context.getString(R.string.file_refused)
    }
    val panel: @Composable () -> Unit = { Panel {
        Section(label(R.string.archive_title))
        Note(label(R.string.archive_summary))
        for (action in ArchiveAction.entries) {
            OutlinedButton(enabled=enabled && !working,modifier=Modifier.fillMaxWidth(),onClick={
                if (selected==null) pick(action.request)
            }) { Text(label(action.caption)) }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Text(status)
    } }
    val prompt=selected ?: return panel
    val action=prompt.action
    val uri=prompt.uri
    ArchivePassword(prompt,enabled && !working) { key ->
        if (selected!==prompt || working || !enabled) {
            key.fill(0)
            if (selected===prompt) selected=null
            return@ArchivePassword
        }
        selected=null
        busy(true)
        working=true
        scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                val count=withContext(Dispatchers.IO) {
                    if (action==ArchiveAction.RESTORE)
                        context.withRestoreAccess { context.archive(uri,key,action) }
                    else context.archive(uri,key,action)
                }
                status=context.getString(when(action) {
                    ArchiveAction.CREATE -> R.string.archive_created
                    ArchiveAction.CHECK -> R.string.archive_verified
                    ArchiveAction.RESTORE -> R.string.archive_restored
                },count)
                if (action==ArchiveAction.RESTORE) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PairedRestore) {
                status=context.getString(R.string.archive_pair_blocked)
            } catch (_: Exception) {
                status=context.getString(if (action==ArchiveAction.CREATE) R.string.archive_write_error
                    else R.string.archive_error)
            } finally {
                key.fill(0)
                working=false
                busy(false)
            }
        }
    }
    return panel
}

/** Bound to one local document and one visible confirmation. Never save a password or URI. */
internal class ArchivePrompt private constructor(
    private val lifecycle: Lifecycle,
    val action: ArchiveAction,
    val uri: Uri,
    private val dismissed: ()->Unit
) : LifecycleEventObserver {
    // Explicit, per-prompt states. Never use rememberSaveable or rememberTextFieldState here.
    val first=TextFieldState()
    val second=TextFieldState()
    val password get()=first.text
    val again get()=second.text
    private var open by mutableStateOf(true)
    private fun visible()=open && lifecycle.currentState==Lifecycle.State.RESUMED
    val editable=InputTransformation { if (!visible()) revertAllChanges() }
    val mismatch get()=action==ArchiveAction.CREATE && !again.contentEquals(password)
    val acceptable get()=password.length in 12..128 && password.isNotBlank() &&
        '\u0000' !in password &&
        password.codePoints().noneMatch { it in 0xD800..0xDFFF }
    val valid get()=visible() && acceptable && !mismatch

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    private fun clear() {
        open=false
        lifecycle.removeObserver(this)
        for (field in listOf(first,second)) {
            field.clearText()
            field.undoState.clearHistory()
        }
    }

    fun cancel() {
        if (!open) return
        clear()
        dismissed()
    }

    fun submit(accept: (ByteArray)->Unit) {
        if (!valid) return
        val bytes=password.toString().encodeToByteArray(throwOnInvalidSequence=true)
        clear()
        try {
            accept(bytes)
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }

    override fun onStateChanged(source: LifecycleOwner,event: Lifecycle.Event) {
        if (event==Lifecycle.Event.ON_PAUSE || event==Lifecycle.Event.ON_STOP ||
            event==Lifecycle.Event.ON_DESTROY) cancel()
    }

    companion object {
        fun create(lifecycle: Lifecycle, action: ArchiveAction, uri: Uri, dismissed: ()->Unit): ArchivePrompt? {
            if (lifecycle.currentState!=Lifecycle.State.RESUMED) return null
            return ArchivePrompt(lifecycle,action,uri,dismissed).also { lifecycle.addObserver(it) }
        }
    }
}

@Composable
internal fun ArchivePassword(prompt: ArchivePrompt, enabled: Boolean,
                            properties: DialogProperties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
                            submit: (ByteArray) -> Unit) {
    require(properties.securePolicy==SecureFlagPolicy.SecureOn)
    val action=prompt.action
    AlertDialog(onDismissRequest=prompt::cancel, properties=properties,
        title={ Text(label(action.caption)) }, text={
            GuardDialogTouches()
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Note(label(when (action) {
                    ArchiveAction.CREATE -> R.string.archive_new_help
                    ArchiveAction.CHECK -> R.string.archive_check_help
                    ArchiveAction.RESTORE -> R.string.archive_restore_help
                }))
                val bad=prompt.password.isNotEmpty() && !prompt.acceptable
                PrivateInput {
                    val password=KeyboardOptions(autoCorrectEnabled=false,keyboardType=KeyboardType.Password,
                        imeAction=ImeAction.Done)
                    OutlinedSecureTextField(state=prompt.first,enabled=enabled,
                        keyboardOptions=if (action==ArchiveAction.CREATE) password.copy(imeAction=ImeAction.Next) else password,
                        inputTransformation=prompt.editable,textObfuscationMode=TextObfuscationMode.Hidden,
                        label={ Text(label(R.string.archive_password)) },
                        isError=bad && (prompt.password.length>=12 || prompt.again.isNotEmpty()))
                    if (bad) Note(label(R.string.archive_password_hint))
                    if (action==ArchiveAction.CREATE) {
                        val mismatch=prompt.again.isNotEmpty() && prompt.mismatch
                        OutlinedSecureTextField(state=prompt.second,enabled=enabled,keyboardOptions=password,
                            inputTransformation=prompt.editable,textObfuscationMode=TextObfuscationMode.Hidden,
                            label={ Text(label(R.string.archive_repeat)) },isError=mismatch)
                        if (mismatch) Text(label(R.string.archive_mismatch),color=MaterialTheme.colorScheme.error)
                    }
                }
            }
        },confirmButton={
            TextButton(enabled=enabled && prompt.valid,onClick={ if (enabled) prompt.submit(submit) }) {
                Text(label(action.caption))
            }
        },dismissButton={ TextButton(onClick=prompt::cancel) { Text(label(R.string.cancel)) } })
}
