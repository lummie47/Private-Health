package local.health.watch

import local.health.model.Metric
import local.health.model.PassivePlan

/** Reconfiguration, revocation and stop invalidate callbacks already decoding a batch.
 * The service and configuration UI live in the same process. Never wait for a Health
 * Services call while holding this monitor. Persistent state is checked separately. */
internal class PassiveAccess {
    private var generation = Any()

    @Synchronized fun snapshot(): Any = generation

    @Synchronized fun change(update: () -> Unit): Any {
        generation = Any()
        update()
        return generation
    }

    @Synchronized fun current(registered: () -> Boolean): Any? =
        generation.takeIf { registered() }

    @Synchronized fun applyIfCurrent(ticket: Any, action: () -> Unit): Boolean {
        if (ticket !== generation) return false
        action()
        return true
    }
}

internal val passiveAccess = PassiveAccess()

/** A missing plan, another boot, and a missing permission all deny access. */
internal class PassiveGrant(plan: PassivePlan?, boot: Int, heart: Boolean, background: Boolean, activity: Boolean) {
    private val current = plan?.takeIf { it.boot == boot }
    val sleep = current?.sleep == true && activity
    val metrics = current?.types.orEmpty().filterTo(mutableSetOf()) {
        if (it == Metric.HR) heart && background else activity
    }
}
