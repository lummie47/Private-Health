package local.health.phone

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Confirmation belongs to one visible prompt. A delayed click cannot survive a pause. */
internal class EditDecision(private val lifecycle: Lifecycle, private val dismiss: () -> Unit,
                            private val agree: () -> Unit) {
    private var open=true
    fun finish(confirmed: Boolean) {
        if (!open) return
        open=false
        if (confirmed && lifecycle.currentState==Lifecycle.State.RESUMED) agree() else dismiss()
    }
    fun dispose() { open=false }
}

@Composable
internal fun rememberEditDecision(question: String, dismiss: () -> Unit, agree: () -> Unit): EditDecision {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val decision=remember(lifecycle,question) { EditDecision(lifecycle,dismiss,agree) }
    DisposableEffect(decision) {
        val observer=LifecycleEventObserver { _,event ->
            if (event==Lifecycle.Event.ON_PAUSE) decision.finish(false)
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState!=Lifecycle.State.RESUMED) decision.finish(false)
        onDispose {
            decision.dispose()
            lifecycle.removeObserver(observer)
        }
    }
    return decision
}

@Composable
internal fun ConfirmEdit(question: String, dismiss: () -> Unit,
                         properties: DialogProperties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
                         agree: () -> Unit) {
    require(properties.securePolicy==SecureFlagPolicy.SecureOn)
    val decision=rememberEditDecision(question,dismiss,agree)
    AlertDialog(onDismissRequest={decision.finish(false)},text={ GuardDialogTouches(); Text(question) },
        properties=properties,confirmButton={
        TextButton(onClick={decision.finish(true)}) { Text(label(R.string.confirm)) }
    },dismissButton={ TextButton(onClick={decision.finish(false)}) { Text(label(R.string.cancel)) } })
}
