package local.health.storage

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import local.health.protocol.SyncSchedule

data class SyncTiming(val slot: Long, val target: Long, val due: Long, val regular: Boolean=true) {
    override fun toString() = "SyncTiming(redacted)"
}

/** Only timing and generation counters go to Android. The trusted binding stays in encrypted storage. */
class SyncJobs @JvmOverloads constructor(private val context: Context, private val service: Class<out JobService>,
               private val signal: Class<out BroadcastReceiver>?,
               private val watchSignal: Class<out BroadcastReceiver>? = null) {
    init { require(signal==null || watchSignal==null) }
    private val receiver = signal ?: watchSignal
    // Only the isolated application implements this. No intent may supply a time or cadence.
    interface FirstWindow { fun shortWindow(): Boolean }
    // Only the signed instrumentation Application can request up to three further short slots.
    // No receiver, activity, Intent or peer controls the interval or number of rounds.
    interface SeriesWindow : FirstWindow { fun seriesEnabled(): Boolean }
    // Only the isolated restart fixture can restore a non-regular, pre-booked retry.
    // A broadcast, a caller or a peer cannot implement the process Application.
    interface RetryWindow : FirstWindow { fun takeRetry(): SyncTiming? }
    // Both sides of an isolated reboot test agree before either device shuts down.
    interface BootWindow : FirstWindow { fun bookedMinute(): Long }
    private var seriesAnchor = 0L
    private var returning: SyncTiming? = null
    private var recorded=false
    private var replacement = 0L
    private val jobs get() = context.getSystemService(JobScheduler::class.java)
    private val alarms get() = context.getSystemService(AlarmManager::class.java)
    private fun signalIntent(id: Int) = Intent(context,requireNotNull(receiver)).setAction("sync.window.$id")

    /** Return the shared wall-clock slot, before role-specific offsets, only after scheduling. */
    fun schedule(generation: Long, round: Int, proof: Boolean, immediate: Boolean): Long {
        require(round > 0 && (!proof || round <= 2) && (!immediate || round == 1))
        return enqueue(generation, round, proof, immediate).slot
    }

    fun scheduleDirect(generation: Long, round: Int): SyncTiming {
        require(round>0)
        return enqueue(generation,round,proof=false,immediate=false,direct=true)
    }

    /** Called only after validating the service redelivery against encrypted state.
     * Keep timing only. Discard the old generation, signals and round number. */
    @JvmOverloads fun replaceDirect(start: Long,generation: Long,saved: SyncTiming?=null,
                                   fromBoot: Boolean=false): Boolean {
        // A boot-resumed session keeps its original start token. Its old clock
        // cannot be ordered against this boot. Never infer authority from an OS job.
        val prior=if (!fromBoot && start>0 && generation>start && saved==null) try {
            val old=(FIRST..FIRST+1).mapNotNull { jobs.getPendingJob(it) }.singleOrNull()
            old?.let { previousTiming(it,start,generation) }
        } catch (_: RuntimeException) { null } else null
        cancel()
        // The private appointment survives even if Android already discarded the job.
        recorded=start>0 && generation>0 && (fromBoot || generation>start) && saved!=null && saved.regular &&
            SyncSchedule.recordedSlot(System.currentTimeMillis(),SystemClock.elapsedRealtime(),
                saved.target,saved.due,signal!=null)==saved.slot
        returning=if (recorded) saved else prior
        replacement=generation
        return returning!=null
    }

    private fun previousTiming(job: JobInfo,start: Long,generation: Long): SyncTiming? {
        val phone=signal!=null
        val args=job.extras
        val round=args.getInt("round",0)
        if (job.service!=ComponentName(context,service) || job.isExpedited || round<=0 ||
            job.id!=FIRST+round%2 || args.getInt("part")!=PART || !args.getBoolean("regularDirect",false) ||
            args.getBoolean("signal",false) || args.getBoolean("listener",false) ||
            args.getBoolean("longWatch",phone)==phone || args.getLong("base",-1) !in start until generation) return null
        val due=args.getLong("due",-1)
        val target=args.getLong("target",-1)
        val slot=SyncSchedule.returningSlot(System.currentTimeMillis(),SystemClock.elapsedRealtime(),
            target,due,phone) ?: return null
        return SyncTiming(slot,target,due)
    }

    fun scheduleRecoveryProof(generation: Long, round: Int) {
        require(round in 2..3)
        enqueue(generation, round, proof = true, immediate = false)
    }

    private fun enqueue(generation: Long, round: Int, proof: Boolean, immediate: Boolean,
                        direct: Boolean = false): SyncTiming {
        val wall = System.currentTimeMillis()
        val now = SystemClock.elapsedRealtime()
        val timedPhone = !immediate && signal != null
        val longWatch = !immediate && !proof && signal == null
        val fixture = if (direct && !immediate) context.applicationContext as? FirstWindow else null
        val series = (fixture as? SeriesWindow)?.seriesEnabled() == true
        val short=round==1 && fixture?.shortWindow()==true
        val regular=direct && !immediate && !short && !series
        val prior=returning
        returning=null
        val retry=if (short && timedPhone && !series && replacement==generation &&
            fixture is RetryWindow) fixture.takeRetry()?.also {
            check(!it.regular && it.slot%60000L==0L && it.target==SyncSchedule.directTarget(it.slot,true) &&
                it.due>0 && it.due-now<=120000L &&
                SyncSchedule.onWake(wall,now,it.target,it.due,false) in
                    setOf(SyncSchedule.Timing.EARLY,SyncSchedule.Timing.READY))
        } else null
        val retained=retry ?: prior?.takeIf { regular && round==1 && replacement==generation &&
            (if (recorded) SyncSchedule.recordedSlot(wall,now,it.target,it.due,timedPhone)
             else SyncSchedule.returningSlot(wall,now,it.target,it.due,timedPhone))==it.slot }
        // The authorized live service will claim this on its own IO thread.
        // Never feed a negative delay to JobScheduler or arm a second alarm.
        if (retained!=null && retained.due<=now) return retained
        // Leave the receiver time to start even after a small wall-clock correction.
        val slot = when {
            immediate -> wall
            retained!=null -> retained.slot
            short && fixture is BootWindow -> fixture.bookedMinute().also {
                check(context.packageName=="local.health."+(if (timedPhone) "phone" else "watch")+".direct.debug" &&
                    it%60000L==0L && it-wall in 6000L..300000L)
            }
            short ->
                Math.addExact(wall,104999L) / 60000L * 60000L
            series && round in 2..4 -> {
                check(seriesAnchor>0)
                Math.addExact(seriesAnchor,120000L*(round-1)).also { check(it-wall>=10000L) }
            }
            else -> SyncSchedule.next(wall,proof)
        }
        if (round==1 && series) seriesAnchor=slot
        val target = if (direct) SyncSchedule.directTarget(slot,timedPhone) else Math.addExact(slot, when {
            timedPhone -> -4000L
            longWatch -> 3000L
            else -> 0L
        })
        val delay = if (retained!=null) retained.due-now else target-wall
        val args = PersistableBundle().apply {
            if (regular) putBoolean("regularDirect",true)
            putLong("base", generation)
            putBoolean("longWatch", longWatch)
            putInt("part", PART)
            putInt("round", round)
            putLong("target", target)
            putLong("due", Math.addExact(now, delay))
        }
        // Never replace a currently running job with another job of the same ID.
        val id = FIRST + round % 2
        val job = JobInfo.Builder(id, ComponentName(context,service)).setExtras(args)
        if (immediate) job.setExpedited(true)
        else {
            // Direct accepts whichever signal wins. Its backup must overlap the watch scan.
            // The original bench promotes a pending job, so keep its late fallback separate.
            val start = delay + if (timedPhone && !direct) 60_000L else 0L
            job.setMinimumLatency(start).setOverrideDeadline(start+2000)
        }
        check(jobs.schedule(job.build()) == JobScheduler.RESULT_SUCCESS)
        // The optional watch backup keeps the watch offset, never the phone's earlier deadline.
        if (timedPhone || (direct && longWatch && watchSignal!=null)) {
            try {
                armSignal(id,generation,round,args.getLong("due"),direct && longWatch,
                    if (regular && timedPhone) target else null)
            } catch (e: RuntimeException) {
                // Only Direct has an on-time job independent of this backup.
                // The original bench needs its signal to promote a much later job.
                if (!direct) {
                    jobs.cancel(id)
                    throw e
                }
                check(due(generation,round)==args.getLong("due"))
            }
        }
        return SyncTiming(slot,target,args.getLong("due"),regular)
    }

    private fun armSignal(id: Int,generation: Long,round: Int,due: Long,exactWatch: Boolean,
                          phoneTarget: Long?) {
        val intent=signalIntent(id).putExtra("base",generation).putExtra("round",round)
        if (phoneTarget!=null) intent.putExtra("target",phoneTarget).putExtra("due",due)
        val operation=PendingIntent.getBroadcast(context,id,intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        try {
            val manager=alarms
            if (exactWatch && manager.canScheduleExactAlarms()) {
                try {
                    manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,due,operation)
                    return
                } catch (_: SecurityException) { /* Exact alarm access may have changed. */ }
            }
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,due,operation)
        } catch (failure: RuntimeException) {
            operation.cancel()
            throw failure
        }
    }

    fun due(generation: Long, round: Int): Long {
        if (round <= 0) return -1
        val job = jobs.getPendingJob(FIRST + round % 2) ?: return -1
        val args = job.extras
        if (job.service!=ComponentName(context,service) || job.isExpedited || args.getLong("base") != generation ||
            args.getInt("part") != PART || args.getInt("round") != round) return -1
        return args.getLong("due", -1)
    }

    /** Untrusted broadcast fields never choose a service, task type or payload. */
    fun signal(intent: Intent) {
        if (signal == null) return
        promote(intent.getLongExtra("base",-1),intent.getIntExtra("round",0),false)
    }

    fun signalListener(generation: Long, round: Int) = promote(generation, round, true)

    /** Construct only. A present job is authoritative even when it fails validation.
     * If Android discarded it, the private immutable alarm can repeat its timing only.
     * ColdReceive must independently claim the matching encrypted appointment. */
    fun recoveryOffer(intent: Intent,wall: Long,now: Long): JobInfo? {
        val generation=intent.getLongExtra("base",-1)
        val round=intent.getIntExtra("round",0)
        if (signal==null || generation<=0L || round<=0) return null
        val id=FIRST+round%2
        val scheduler=jobs
        val expected=ComponentName(context,service)
        if (intent.action!=signalIntent(id).action || scheduler.getPendingJob(RECOVERY)!=null) return null
        val primary=scheduler.getPendingJob(id)
        if (primary!=null) return recoveryCandidate(primary,expected,generation,round,wall,now)
        if (intent.component!=ComponentName(context,signal) || !signalPending(round) ||
            scheduler.getPendingJob(FIRST+1-round%2)!=null) return null
        return timedOffer(expected,generation,round,intent.getLongExtra("target",-1),
            intent.getLongExtra("due",-1),wall,now)
    }

    fun offerRecovery(intent: Intent): Boolean {
        val offer=recoveryOffer(intent,System.currentTimeMillis(),SystemClock.elapsedRealtime()) ?: return false
        val scheduler=jobs
        if (scheduler.getPendingJob(RECOVERY)!=null) return false
        return scheduler.schedule(offer)==JobScheduler.RESULT_SUCCESS
    }

    private fun promote(generation: Long, round: Int, fromListener: Boolean): Boolean {
        if (round <= 0) return false
        val id = FIRST + round % 2
        val pending = jobs.getPendingJob(id) ?: return false
        val args = pending.extras
        if (pending.service != ComponentName(context,service) || pending.isExpedited ||
            args.getInt("part") != PART || args.getInt("round") != round ||
            args.getLong("base") != generation ||
            !SyncSchedule.eligible(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
                args.getLong("target",-1), args.getLong("due",-1), args.getBoolean("longWatch",false))) return false
        val promoted = PersistableBundle(args).apply {
            putBoolean("signal",true)
            putBoolean("listener",fromListener)
        }
        return jobs.schedule(JobInfo.Builder(id, pending.service).setExtras(promoted).setExpedited(true).build()) ==
            JobScheduler.RESULT_SUCCESS
    }

    private fun cancelId(id: Int) {
        try { jobs.cancel(id) } finally { cancelSignal(id) }
    }

    fun cancelWindowSignal(round: Int) = cancelSignal(FIRST + round%2)

    private fun existingSignal(id: Int): PendingIntent? =
        if (receiver==null) null else PendingIntent.getBroadcast(context,id,signalIntent(id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)

    fun signalPending(round: Int): Boolean {
        require(round>0)
        return existingSignal(FIRST+round%2)!=null
    }

    private fun cancelSignal(id: Int) {
        existingSignal(id)?.let {
                // Revoke the operation even if the alarm service is unavailable.
                try { alarms.cancel(it) } catch (_: RuntimeException) {}
                it.cancel()
            }
    }
    fun pending() = (FIRST..FIRST+1).any { jobs.getPendingJob(it) != null } ||
        (signal!=null && jobs.getPendingJob(RECOVERY)?.service==ComponentName(context,service))
    fun cancelWindow(round: Int) = cancelId(FIRST + round%2)
    fun cancelNext(round: Int) = cancelId(FIRST + (round+1)%2)
    fun cancel() {
        returning=null; recorded=false; replacement=0L
        try {
            try { cancelId(FIRST) } finally { cancelId(FIRST+1) }
        } finally {
            if (signal!=null && jobs.getPendingJob(RECOVERY)?.service==ComponentName(context,service))
                jobs.cancel(RECOVERY)
        }
    }

    companion object {
        const val PART = 10
        const val RECOVERY = 616
        private const val FIRST = 610
        fun ownsRound(id: Int,round: Int) = round>0 && id==FIRST+round%2

        /** Construction only. Neither dispatch nor admission is controlled by these arguments. */
        fun recoveryCandidate(primary: JobInfo,expected: ComponentName,generation: Long,
                              round: Int,wall: Long,now: Long): JobInfo? {
            val args=primary.extras
            if (generation<=0L || !ownsRound(primary.id,round) || primary.service!=expected ||
                primary.isExpedited || args.getLong("base",-1)!=generation ||
                args.getInt("round",0)!=round || args.getInt("part")!=PART ||
                !args.getBoolean("regularDirect",false) || args.getBoolean("longWatch",true) ||
                args.getBoolean("signal",false) || args.getBoolean("listener",false) ||
                args.getBoolean("recoveryOffer",false)) return null
            return timedOffer(expected,generation,round,args.getLong("target",-1),args.getLong("due",-1),wall,now)
        }

        private fun timedOffer(expected: ComponentName,generation: Long,round: Int,
                               target: Long,due: Long,wall: Long,now: Long): JobInfo? {
            if (generation/1_000_000L>=due || SyncSchedule.recordedSlot(wall,now,target,due,true)==null ||
                !SyncSchedule.eligible(wall,now,target,due,false)) return null
            val extras=PersistableBundle().apply {
                putInt("part",PART)
                putInt("round",round)
                putLong("base",generation)
                putLong("target",target)
                putLong("due",due)
                putBoolean("longWatch",false)
                putBoolean("regularDirect",true)
                putBoolean("recoveryOffer",true)
            }
            return JobInfo.Builder(RECOVERY,expected).setExtras(extras).setExpedited(true).build()
        }
    }
}
