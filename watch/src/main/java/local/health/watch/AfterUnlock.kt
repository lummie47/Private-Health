package local.health.watch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private const val RESUME_JOB = 745
internal val restoringPassive = MutableStateFlow(false)

private fun Context.currentBoot() = Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT,-1)

class AfterUnlock : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                PassiveBoot(app.control(),passiveAccess).prepare(app.currentBoot()) { boot ->
                    val service = ComponentName(app, ResumePassive::class.java)
                    val extras = PersistableBundle().apply { putInt(RESTORE_BOOT,boot) }
                    val job = JobInfo.Builder(RESUME_JOB, service).setExtras(extras).setMinimumLatency(15000).build()
                    app.getSystemService(JobScheduler::class.java).schedule(job)==JobScheduler.RESULT_SUCCESS
                }
            } catch (_: Exception) {
                // Missing state does not authorize registration.
            } finally { pending.finish() }
        }
    }
}

internal fun Context.cancelPassiveJob() {
    runCatching { getSystemService(JobScheduler::class.java).cancel(RESUME_JOB) }
}

/** One bounded attempt per boot, never ask for new permissions or open a screen here. */
class ResumePassive : JobService() {
    private var running: Job? = null
    private var expected = -1

    override fun onStartJob(params: JobParameters): Boolean {
        val boot = params.extras.getInt(RESTORE_BOOT,-1)
        if (params.jobId!=RESUME_JOB || boot<0 || running!=null) return false
        expected=boot
        restoringPassive.value=true
        running = CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    val claim=PassiveBoot(control(),passiveAccess).claim(boot,currentBoot()) ?: return@withContext
                    withTimeout(45000) { applicationContext.restorePassive(claim) }
                }
            } catch (_: Exception) {
                // An interrupted claim already requires a new manual start.
            } finally {
                if (running===coroutineContext[Job]) {
                    running=null
                    restoringPassive.value=false
                    if (isActive) jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (params.jobId!=RESUME_JOB || expected!=params.extras.getInt(RESTORE_BOOT,-1)) return false
        running?.cancel()
        running=null
        restoringPassive.value=false
        val boot=expected
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { PassiveBoot(control(),passiveAccess).fail(boot) }
        }
        return false
    }
}
