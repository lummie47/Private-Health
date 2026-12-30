package local.health.watch

import android.content.SharedPreferences
import local.health.model.PassivePlan

internal const val RESTORE_BOOT = "restoreBoot"

/** No sensor access here. Only a job belonging to this boot may claim the opt-in.
 * Keep the fail-closed state on disk throughout registration, even after process death. */
internal class PassiveBoot(private val prefs: SharedPreferences, private val access: PassiveAccess) {
    class Claim(val ticket: Any, private val prior: Int, private val target: Int) {
        fun matches(plan: PassivePlan, current: Int) =
            plan.afterBoot && current==target && plan.boot==prior && prior in 0 until target
    }

    private fun counter(key: String) = try { prefs.getInt(key,-1) }
        catch (_: ClassCastException) { -1 }
    private fun optedIn() = try { prefs.getBoolean("resume",false) }
        catch (_: ClassCastException) { false }

    private fun pending(boot: Int) = boot >= 0 && prefs.getString("lastAction",null)=="restoring" &&
        counter(RESTORE_BOOT)==boot

    fun prepare(boot: Int, schedule: (Int) -> Boolean) = synchronized(access) {
        val state = prefs.getString("lastAction",null)
        if (state!="registered" && state!="restoring") return@synchronized
        val prior = counter("registeredBoot")
        if (state=="registered" && boot>=0 && prior==boot) return@synchronized
        val eligible = prior in 0 until boot && optedIn()
        if (eligible && pending(boot)) return@synchronized
        val optedIn = state=="registered" && eligible
        access.change {
            // The scheduler is armed first. A failed submission cannot leave a
            // permanent waiting indicator. No job can claim while we hold access.
            val ready = optedIn && runCatching { schedule(boot) }.getOrDefault(false)
            val ok = GapNotice.record(prefs.edit().putString("lastAction",if (ready) "restoring" else "restart_required")
                .putBoolean("resume",ready).putInt(RESTORE_BOOT,if (ready) boot else -1),durable=true)
            if (!ok) disable()
        }
        Unit
    }

    private fun disable() = GapNotice.record(prefs.edit().putString("lastAction","restart_required")
        .remove(RESTORE_BOOT).putBoolean("resume",false),durable=true)

    fun claim(expected: Int, current: Int): Claim? = synchronized(access) {
        if (!pending(expected)) return@synchronized null
        val prior=counter("registeredBoot")
        val valid=current==expected && prior in 0 until current && optedIn()
        val ticket=access.change { check(disable()) }
        if (valid) Claim(ticket,prior,current) else null
    }

    fun fail(expected: Int) = synchronized(access) {
        if (pending(expected)) access.change { disable() }
        Unit
    }

    // Permission changes may kill the process without delivering the listener callback.
    // Never let an old inspection withdraw a newer subscription or pre-empt boot restore.
    fun missingAccess(ticket: Any, plan: PassivePlan, boot: Int, grant: PassiveGrant): Any? = synchronized(access) {
        if (access.snapshot()!==ticket || prefs.getString("lastAction",null)!="registered" ||
            plan.boot!=boot || counter("registeredBoot")!=boot ||
            (grant.metrics==plan.types && (!plan.sleep || grant.sleep))) return@synchronized null
        permissionLost()
    }

    fun permissionLost() = access.change {
        if (!GapNotice.record(prefs.edit().putBoolean("resume",false).putString("lastAction","permission_lost")
                .remove(RESTORE_BOOT).remove("registeredBoot"),durable=true)) disable()
    }
}
