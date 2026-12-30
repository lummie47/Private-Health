package local.health.checks

internal enum class Profile(val minMinutes: Long) { ECO(45), BALANCED(15), NIGHT(0) }

internal class Signal(
    val elapsedMs: Long,
    val wallMs: Long,
    val available: Boolean = true,
    val battery: Int? = null,
    val charging: Boolean = false,
    val profile: Profile = Profile.BALANCED,
    val manual: Boolean = false
) {
    init { require(elapsedMs>=0 && wallMs>0 && (battery==null || battery in 0..100)) }
}

internal enum class Status { EMPTY, OFFLINE, DEFERRED, BACKOFF, BLOCKED, INTERRUPTED, CAUGHT_UP, MORE }

/** Simulated event clock only. The policy never schedules a timer, wakeup, scan or connection. */
internal class DeliveryPolicy {
    private var lastSignal: Long? = null
    private var lastSuccess: Long? = null
    private var failedAt: Long? = null
    private var retryMinutes = 0L

    fun defer(signal: Signal): Status? {
        val t = signal.elapsedMs
        if (lastSignal?.let { t<it }==true) {
            // Different boot: previous elapsed timestamps cannot be compared.
            lastSuccess=null
            failedAt=null
            retryMinutes=0
        }
        lastSignal=t
        if (!signal.available) return Status.OFFLINE
        if (!signal.charging && (signal.battery ?: 0)<=10) return Status.DEFERRED
        if (signal.manual) return null
        if (failedAt?.let { t-it<retryMinutes*60_000L }==true) return Status.BACKOFF
        if (!signal.charging) {
            if (signal.profile==Profile.NIGHT || (signal.battery ?: 0)<=20) return Status.DEFERRED
            if (lastSuccess?.let { t-it<signal.profile.minMinutes*60_000L }==true) return Status.DEFERRED
        }
        return null
    }

    fun success(signal: Signal) {
        lastSuccess=signal.elapsedMs
        failedAt=null
        retryMinutes=0
    }

    fun interrupted(signal: Signal) {
        failedAt=signal.elapsedMs
        retryMinutes=(retryMinutes*2).coerceIn(1,60)
    }
}
