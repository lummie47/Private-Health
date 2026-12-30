package local.health.watch

import android.content.Context

internal object R {
    object string {
        const val registered=1
        const val sleep_signal=2
        const val stopped=3
        const val no_sleep_signal=4
        const val hr=5
        const val steps=6
        const val total_distance=7
        const val total_climb=8
        const val total_floors=9
        const val total_energy=10
    }
}
internal fun Context.cancelPassiveJob() {}
internal object FaceUpdates { fun notify(context:Context,immediate:Boolean) {} }
