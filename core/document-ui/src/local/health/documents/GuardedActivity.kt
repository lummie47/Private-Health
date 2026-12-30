package local.health.documents

import android.view.MotionEvent
import android.view.View
import android.os.Bundle
import androidx.activity.ComponentActivity

/** Apply at the root before attaching any fields, including Compose's virtual children. */
internal fun View.excludeFromSystemForms() {
    importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    importantForContentCapture=View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
}

/** A covered event invalidates the whole gesture, including any later clean release. */
internal class TouchGuard {
    private var tracking=false

    fun dispatch(event: MotionEvent, deliver: (MotionEvent)->Boolean): Boolean {
        val action=event.actionMasked
        if (event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)!=0) {
            if (tracking) {
                tracking=false
                // The original flags would cause the decor to drop the cancellation.
                val cancel=MotionEvent.obtain(event.downTime,event.eventTime,MotionEvent.ACTION_CANCEL,0f,0f,0)
                try {
                    cancel.source=event.source
                    deliver(cancel)
                } finally { cancel.recycle() }
            }
            return true
        }
        if (action==MotionEvent.ACTION_OUTSIDE) return deliver(event)
        if (action==MotionEvent.ACTION_DOWN) tracking=true
        if (!tracking) return true
        if (action==MotionEvent.ACTION_CANCEL || action==MotionEvent.ACTION_UP) tracking=false
        return deliver(event)
    }
}

abstract class GuardedActivity : ComponentActivity() {
    private val touches=TouchGuard()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.excludeFromSystemForms()
    }

    final override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        touches.dispatch(ev) { super.dispatchTouchEvent(it) }
}
