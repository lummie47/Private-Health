package local.health.protocol

/** One-shot opportunities. All times are local to the scheduler, never supplied by a peer. */
object SyncSchedule {
    const val PERIOD = 30 * 60_000L
    const val EARLY_GUARD = 45_000L
    const val PROOF_DELAY = 80_000L
    const val MAX_LATE = 30_000L

    /** One stored appointment also bounds the past. A clock rollback cannot make
     * a previous slot new again once the next appointment has been recorded. */
    fun maySchedule(previous: Long, used: Boolean, candidate: Long): Boolean =
        previous>0 && previous%PERIOD==0L && candidate%PERIOD==0L &&
            (candidate>previous || candidate==previous && !used)

    /** Both roles are eligible by the minute boundary, with the original 2 s receiver lead. */
    fun directTarget(slot: Long, phone: Boolean): Long {
        require(slot >= EARLY_GUARD)
        return slot - if (phone) 4000L else 2000L
    }

    /** A locally recorded and unclaimed appointment may still be open on redelivery.
     * The deadline never moves and both clocks must agree with the original schedule. */
    fun recordedSlot(wall: Long, elapsed: Long, target: Long, due: Long, phone: Boolean): Long? {
        val offset=if (phone) 4000L else 2000L
        if (minOf(wall,elapsed,target,due)<0 || due==0L || target>Long.MAX_VALUE-offset) return null
        val slot=target+offset
        if (slot%PERIOD!=0L || slot-wall>=PERIOD+EARLY_GUARD) return null
        return when (onWake(wall,elapsed,target,due,!phone)) {
            Timing.EARLY,Timing.READY -> slot
            else -> null
        }
    }

    /** Without a private record, a scheduler entry can only preserve a future slot. */
    fun returningSlot(wall: Long, elapsed: Long, target: Long, due: Long, phone: Boolean): Long? {
        val slot=recordedSlot(wall,elapsed,target,due,phone) ?: return null
        return slot.takeIf { target-wall>=5000L && due-elapsed>=5000L }
    }

    /** A frozen head cannot absorb later arrivals, even if it is short. */
    fun batches(pending: Long, frozen: Long): Long {
        require(pending >= 0 && frozen in 0..minOf(pending, SyncBatch.DIRECT_LIMIT.toLong()))
        val rest = pending - frozen
        return (if (frozen > 0) 1L else 0L) + (if (rest > 0) 1 + (rest-1)/SyncBatch.LIMIT else 0L)
    }

    @JvmStatic fun next(wall: Long, proof: Boolean): Long {
        require(wall >= 0)
        if (proof) return Math.addExact(wall, PROOF_DELAY)
        val upper = Math.addExact(wall, PERIOD - 1 + EARLY_GUARD)
        return upper / PERIOD * PERIOD
    }

    enum class Timing { READY, INVALID, EARLY, LATE, WALL_LATE, CLOCK_SHIFT }

    /** A local wake may retire a stale schedule even if Android never dispatched its job.
     * An early clock change can only invalidate a deadline, never admit an early transfer. */
    @JvmStatic fun onWake(wall: Long, elapsed: Long, target: Long, due: Long, watch: Boolean): Timing {
        val result=timing(wall,elapsed,target,due,watch)
        if (result!=Timing.EARLY) return result
        val remaining=due-elapsed
        val wallRemaining=target-wall
        val tolerance=tolerance(watch)
        // Compare both remaining durations without overflowing at either extreme.
        return if (wallRemaining < remaining-tolerance || wallRemaining-tolerance > remaining)
            Timing.CLOCK_SHIFT else Timing.EARLY
    }

    private fun tolerance(watch: Boolean)=if (watch) 5000L else 2000L

    /** A coarse local reason, never a timestamp supplied to a peer. Check elapsed time first. */
    @JvmStatic fun timing(wall: Long, elapsed: Long, target: Long, due: Long, longWatch: Boolean): Timing {
        if (minOf(wall, elapsed, target, due) < 0) return Timing.INVALID
        val late = elapsed - due
        if (late < 0) return Timing.EARLY
        if (late > MAX_LATE) return Timing.LATE
        val delta = wall - target
        val tolerance = tolerance(longWatch)
        // Compare against a bounded interval without subtracting unbounded clock values.
        if (delta !in (late-tolerance)..(late+tolerance)) return Timing.CLOCK_SHIFT
        return if (delta > MAX_LATE) Timing.WALL_LATE else Timing.READY
    }

    /** Do not catch up missed slots or trust wall time alone. */
    @JvmStatic @JvmOverloads fun eligible(wall: Long, elapsed: Long, target: Long, due: Long,
                                         longWatch: Boolean = false): Boolean =
        timing(wall,elapsed,target,due,longWatch) == Timing.READY

    @JvmStatic fun keep(enabled: Boolean, trusted: Boolean, phone: Boolean, pending: Long,
                        proof: Boolean, round: Int): Boolean =
        enabled && trusted && (phone || pending > 0) && round in 1 until Int.MAX_VALUE && (!proof || round < 2)
}
