package local.health.documents

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import local.health.storage.isPrimaryDocument
import local.health.storage.hasPrimaryFileProvider

internal sealed interface DocumentResult {
    data object Cancelled : DocumentResult
    data object Refused : DocumentResult
    class Single(val uri: Uri) : DocumentResult
}

internal abstract class LocalDocumentContract<T> : ActivityResultContract<T,DocumentResult>() {
    protected fun systemIntent(context: Context,mime: String,title: String?,types: Array<String>?=null): Intent {
        check(context.hasPrimaryFileProvider())
        val action=if (title==null) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT
        val intent=Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
            .putExtra(Intent.EXTRA_LOCAL_ONLY,true).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,false)
        title?.let { intent.putExtra(Intent.EXTRA_TITLE,it) }
        types?.let { intent.putExtra(Intent.EXTRA_MIME_TYPES,it) }
        val flags=PackageManager.ResolveInfoFlags.of(
            (PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY).toLong())
        val target=context.packageManager.queryIntentActivities(intent,flags)
            .map { it.activityInfo }.filter { it.exported }.distinctBy { it.packageName to it.name }.single()
        check(!target.name.contains("stub",ignoreCase=true) && !target.packageName.contains("stub",ignoreCase=true))
        return intent.setClassName(target.packageName,target.name)
    }

    override fun parseResult(resultCode: Int,intent: Intent?): DocumentResult {
        if (resultCode==Activity.RESULT_CANCELED) return DocumentResult.Cancelled
        if (resultCode!=Activity.RESULT_OK || intent==null || intent.clipData!=null || intent.selector!=null)
            return DocumentResult.Refused
        return intent.data?.let { DocumentResult.Single(it) } ?: DocumentResult.Refused
    }
}

/** Each launch has its own registry key. Never reuse the previous callback or
 * persist a selected URI in the screen state. The picker itself pauses the host:
 * only consume its first response after the owning screen has resumed. */
private class DocumentPicker<T>(
    private val contract: LocalDocumentContract<T>,
    private val context: Context,
    private val registry: ActivityResultRegistry,
    private val lifecycle: Lifecycle,
    private val message: (PickerNotice)->Unit,
    private val accept: (T,Uri)->Unit
) : LifecycleEventObserver {
    private inner class Attempt(val request: T) {
        var launcher: ActivityResultLauncher<T>?=null
        var result: DocumentResult?=null
    }

    private var active: Attempt?=null
    private var closed=false

    private fun resumed() = !closed && lifecycle.currentState==Lifecycle.State.RESUMED

    fun launch(request: T) {
        if (!resumed() || active!=null) return
        val attempt=Attempt(request)
        active=attempt
        try {
            val key="document-"+java.util.UUID.randomUUID()
            val launcher=registry.register(key,contract) { result ->
                if (active===attempt && attempt.result==null) {
                    attempt.result=result
                    // Let the registry finish dispatching before dropping this key.
                    val sent=attempt.launcher
                    attempt.launcher=null
                    if (sent!=null) android.os.Handler(context.mainLooper).post { sent.unregister() }
                    deliver()
                }
            }
            attempt.launcher=launcher
            message(PickerNotice.STARTED)
            launcher.launch(request)
        } catch (_: Exception) {
            if (active===attempt) {
                active=null
                attempt.launcher?.unregister()
                message(PickerNotice.PICKER_ERROR)
            }
        }
    }

    private fun deliver() {
        if (!resumed()) return
        val attempt=active ?: return
        val result=attempt.result ?: return
        active=null
        attempt.result=null
        when {
            result==DocumentResult.Cancelled -> message(PickerNotice.CANCELLED)
            result is DocumentResult.Single && runCatching { context.isPrimaryDocument(result.uri) }.getOrDefault(false) ->
                accept(attempt.request,result.uri)
            else -> message(PickerNotice.REFUSED)
        }
    }

    override fun onStateChanged(source: LifecycleOwner,event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> deliver()
            Lifecycle.Event.ON_DESTROY -> close()
            else -> Unit
        }
    }

    fun close() {
        closed=true
        val attempt=active
        active=null
        attempt?.result=null
        attempt?.launcher?.unregister()
    }
}

internal enum class PickerNotice { STARTED, CANCELLED, REFUSED, PICKER_ERROR }

@Composable
internal fun <T> localPicker(contract: LocalDocumentContract<T>, message: (PickerNotice)->Unit,
                            accept: (T,Uri)->Unit): (T)->Unit {
    val context=LocalContext.current.applicationContext
    val registry=checkNotNull(LocalActivityResultRegistryOwner.current).activityResultRegistry
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val notify by rememberUpdatedState(message)
    val receive by rememberUpdatedState(accept)
    val picker=remember(context,registry,lifecycle,contract) {
        DocumentPicker(contract,context,registry,lifecycle,{ notify(it) }) { request,uri -> receive(request,uri) }
    }
    DisposableEffect(picker) {
        lifecycle.addObserver(picker)
        onDispose {
            lifecycle.removeObserver(picker)
            picker.close()
        }
    }
    return picker::launch
}
