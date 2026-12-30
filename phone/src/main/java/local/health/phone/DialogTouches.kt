package local.health.phone

import android.view.MotionEvent
import android.view.View
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import local.health.documents.TouchGuard
import local.health.documents.excludeFromSystemForms

/** Dialogs have their own window and do not pass through Activity.dispatchTouchEvent. */
internal class DialogTouches(private val delegate: Window.Callback) : Window.Callback by delegate {
    private val touches=TouchGuard()
    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        touches.dispatch(event,delegate::dispatchTouchEvent)
}

@Composable
internal fun GuardDialogTouches() {
    val view=LocalView.current
    DisposableEffect(view) {
        val window=generateSequence(view) { it.parent as? View }
            .filterIsInstance<DialogWindowProvider>().first().window
        val original=checkNotNull(window.callback)
        window.decorView.excludeFromSystemForms()
        val guard=DialogTouches(original)
        window.callback=guard
        onDispose {
            if (window.callback===guard) window.callback=original
        }
    }
}
