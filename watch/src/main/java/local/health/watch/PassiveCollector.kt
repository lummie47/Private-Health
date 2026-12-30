package local.health.watch

import android.Manifest.permission.ACTIVITY_RECOGNITION
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.health.services.client.*
import androidx.health.services.client.data.*
import local.health.model.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import local.health.protocol.observationId
import local.health.storage.Vault

val heartPermission get() = if (Build.VERSION.SDK_INT >= 36)
    "android.permission.health.READ_HEART_RATE" else "android.permission.BODY_SENSORS"
val backgroundPermission get() = if (Build.VERSION.SDK_INT >= 36)
    "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND" else "android.permission.BODY_SENSORS_BACKGROUND"

fun Context.allowed(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
fun Context.control() = getSharedPreferences("control", Context.MODE_PRIVATE)

private val configurationLock = kotlinx.coroutines.sync.Mutex()
internal val sensorTypes by lazy {
    mapOf<Metric, DataType<*, *>>(
        Metric.HR to DataType.HEART_RATE_BPM, Metric.STEPS to DataType.STEPS,
        Metric.STEPS_DAILY to DataType.STEPS_DAILY, Metric.DISTANCE_DAILY to DataType.DISTANCE_DAILY,
        Metric.ELEVATION_GAIN_DAILY to DataType.ELEVATION_GAIN_DAILY, Metric.FLOORS_DAILY to DataType.FLOORS_DAILY,
        Metric.CALORIES_DAILY to DataType.CALORIES_DAILY)
}

private suspend fun Context.available(): Pair<Set<Metric>,Boolean> {
    val caps = HealthServices.getClient(this).passiveMonitoringClient.getCapabilities()
    val activity = allowed(ACTIVITY_RECOGNITION)
    val heart = allowed(heartPermission) && allowed(backgroundPermission)
    val supported = sensorTypes.filter { (metric,type) ->
        type in caps.supportedDataTypesPassiveMonitoring && (if (metric == Metric.HR) heart else activity)
    }.keys
    val states = caps.supportedUserActivityStates
    return supported to (activity && UserActivityState.USER_ACTIVITY_ASLEEP in states &&
        UserActivityState.USER_ACTIVITY_PASSIVE in states)
}

internal fun Context.bootCount() = Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT)

private suspend fun Context.register(plan: PassivePlan, ticket: Any): String {
    val client = HealthServices.getClient(this).passiveMonitoringClient
    val vault = Vault.open(this)
    val selected = plan.types.map { sensorTypes.getValue(it) }.toSet()
    val prefs = control()
    val operation=currentCoroutineContext()
    try {
        check(passiveAccess.applyIfCurrent(ticket) {
            operation.ensureActive()
            check(prefs.getString("lastAction",null)=="restart_required")
        })
        vault.activitySession()
        operation.ensureActive()
        client.setPassiveListenerService(PassiveCollector::class.java,
            PassiveListenerConfig.builder().setDataTypes(selected).setShouldUserActivityInfoBeRequested(plan.sleep).build())
        check(passiveAccess.applyIfCurrent(ticket) {
            operation.ensureActive()
            check(prefs.getString("lastAction", null)=="restart_required")
            val grant = grantFor(plan)
            check(grant.metrics==plan.types && (!plan.sleep || grant.sleep))
            if (plan.sleep) vault.activitySession(plan.boot)
            vault.setPassivePlan(plan)
            operation.ensureActive()
            check(prefs.edit().putString("lastAction","registered").putInt("registeredBoot",plan.boot)
                .putBoolean("resume",plan.afterBoot).commit())
        })
    } catch (e: Exception) {
        passiveAccess.applyIfCurrent(ticket) {
            prefs.edit().putBoolean("resume",false).putString("lastAction","restart_required").apply()
        }
        withContext(NonCancellable) {
            runCatching { withTimeout(5000) { client.clearPassiveListenerService() } }
            runCatching { vault.activitySession() }
        }
        throw e
    }
    return getString(R.string.registered)
}

fun PassivePlan.description(context: Context) =
    buildList {
        if (Metric.HR in types) add(context.getString(R.string.hr))
        if (Metric.STEPS in types || Metric.STEPS_DAILY in types) add(context.getString(R.string.steps))
        if (sleep) add(context.getString(R.string.sleep_signal))
        if (Metric.DISTANCE_DAILY in types) add(context.getString(R.string.total_distance))
        if (Metric.ELEVATION_GAIN_DAILY in types) add(context.getString(R.string.total_climb))
        if (Metric.FLOORS_DAILY in types) add(context.getString(R.string.total_floors))
        if (Metric.CALORIES_DAILY in types) add(context.getString(R.string.total_energy))
    }.joinToString(" · ")

internal suspend fun Context.restorePassive(claim: PassiveBoot.Claim) = configurationLock.withLock {
    if (passiveAccess.snapshot()!==claim.ticket) return@withLock
    val plan = checkNotNull(Vault.open(this).passivePlan())
    val boot = bootCount()
    check(claim.matches(plan,boot))
    val (supported,sleep) = available()
    check(plan.canResume(boot,supported,sleep))
    register(plan.copy(boot = boot), claim.ticket)
}

private fun Context.closePassiveAdmission(): Pair<Any,Boolean> {
    val prefs=control()
    var durable=false
    val ticket=passiveAccess.change {
        durable=prefs.edit().putBoolean("resume",false).remove("types").remove("restoreBoot")
            .putString("lastAction","restart_required").commit()
    }
    cancelPassiveJob()
    return ticket to durable
}

suspend fun Context.configure(start: Boolean, activityTotals: Boolean = false, sleep: Boolean = false,
                              resume: Boolean = false): String {
    if (!start) {
        // Withdraw before waiting behind a pending capability query or registration.
        val (ticket,disabled)=closePassiveAdmission()
        val prefs = control()
        return configurationLock.withLock {
            check(passiveAccess.snapshot()===ticket)
            try {
                HealthServices.getClient(this).passiveMonitoringClient.clearPassiveListenerService()
            } finally {
                val vault=Vault.open(this)
                vault.activitySession()
                vault.setPassivePlan(null)
            }
            check(disabled)
            check(passiveAccess.applyIfCurrent(ticket) {
                check(prefs.edit().putString("lastAction", "stopped").commit())
            })
            getString(R.string.stopped)
        }
    }
    val initial=passiveAccess.snapshot()
    return configurationLock.withLock {
        val (supported,sleepSupported) = available()
        if (sleep && !sleepSupported) return@withLock getString(R.string.no_sleep_signal)
        val selected = supported.filterTo(mutableSetOf()) { !it.activityTotal || activityTotals }
        if (Metric.STEPS_DAILY in selected) selected.remove(Metric.STEPS)
        if (activityTotals) check(selected.any { it.activityTotal })
        val plan=PassivePlan(selected,sleep,resume,bootCount())
        val (ticket,durable)=synchronized(passiveAccess) {
            check(passiveAccess.snapshot()===initial)
            closePassiveAdmission()
        }
        check(durable)
        register(plan,ticket)
    }
}

private fun Context.grantFor(plan: PassivePlan?) = PassiveGrant(plan,bootCount(),
    allowed(heartPermission),allowed(backgroundPermission),allowed(ACTIVITY_RECOGNITION))

private fun Context.withdrawPassive(ticket: Any) {
    runCatching {
        val vault=Vault.open(this)
        passiveAccess.applyIfCurrent(ticket) {
            vault.setPassivePlan(null)
            vault.activitySession()
        }
    }
    FaceUpdates.notify(this,immediate=true)
}

internal fun Context.reviewPassiveAccess() {
    val prefs=control()
    val ticket=passiveAccess.current { prefs.getString("lastAction",null)=="registered" } ?: return
    val plan=Vault.open(this).passivePlan() ?: return
    val lost=PassiveBoot(prefs,passiveAccess).missingAccess(ticket,plan,bootCount(),grantFor(plan)) ?: return
    withdrawPassive(lost)
}

// Only an open collection screen may request a single pending batch after boot.
// No new subscription, scheduled wake, repeating flush or active measurement.
internal val passiveRevision = kotlinx.coroutines.flow.MutableStateFlow(Any())
internal suspend fun Context.flushAfterBoot(plan: PassivePlan) {
    val boot=bootCount()
    val prefs=control()
    if (boot!=plan.boot || !plan.afterBoot || SystemClock.elapsedRealtime()>15*60_000L ||
        prefs.getString("lastAction",null)!="registered" || prefs.getInt("registeredBoot",-1)!=boot ||
        grantFor(plan).metrics!=plan.types) return
    synchronized(passiveAccess) {
        if (prefs.getInt("inspectedBoot",-1)==boot ||
            !prefs.edit().putInt("inspectedBoot",boot).commit()) return
    }
    withTimeout(5000) { HealthServices.getClient(this@flushAfterBoot).passiveMonitoringClient.flush() }
}

class PassiveCollector : PassiveListenerService() {
    private fun registered() = control().getString("lastAction",null)=="registered"

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        try {
            val ticket = passiveAccess.current(::registered) ?: return
            val kind=when (info.userActivityState) {
                UserActivityState.USER_ACTIVITY_ASLEEP -> ActivityKind.ASLEEP
                UserActivityState.USER_ACTIVITY_PASSIVE -> ActivityKind.PASSIVE
                UserActivityState.USER_ACTIVITY_EXERCISE -> ActivityKind.EXERCISE
                else -> ActivityKind.UNKNOWN
            }
            val vault=Vault.open(this)
            passiveAccess.applyIfCurrent(ticket) {
                if (!registered()) return@applyIfCurrent
                val plan=vault.passivePlan() ?: return@applyIfCurrent
                if (grantFor(plan).sleep) vault.saveActivity(plan.boot,info.stateChangeTime.toEpochMilli(),kind)
            }
        } catch (_: Exception) { markGap() }
    }

    override fun onPermissionLost() {
        withdrawPassive(PassiveBoot(control(),passiveAccess).permissionLost())
    }

    private fun markGap() {
        GapNotice.record(control().edit())
    }

    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        // Health Services invokes this callback on its binder thread. Finish the batch before returning.
        try {
            val ticket=passiveAccess.current(::registered) ?: return
            val elapsed = SystemClock.elapsedRealtime()
            val received = System.currentTimeMillis()
            val origin = received - elapsed
            val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT)
            val vault = Vault.open(this)
            val rows = mutableListOf<Sample>()
            fun record(metric: Metric, start: Long, end: Long, value: Double?, quality: Quality, accuracy: String) {
                if (start !in 0..end || end > elapsed) {
                    markGap()
                    return
                }
                rows.add(Sample(observationId(vault.namespace, boot, metric, start, end), metric,
                    value, quality, origin + start, origin + end, received, boot, start, end, accuracy))
            }
            dataPoints.getData(DataType.HEART_RATE_BPM).forEach {
                val status = (it.accuracy as? HeartRateAccuracy)?.sensorStatus?.name ?: "UNKNOWN"
                val time = it.timeDurationFromBoot.toMillis()
                record(Metric.HR, time, time, it.value.takeIf(Double::isFinite), hrQuality(it.value, status), status)
            }
            fun steps(point: IntervalDataPoint<Long>, metric: Metric) {
                if (point.value !in 0..9007199254740991L) { markGap(); return }
                record(metric, point.startDurationFromBoot.toMillis(), point.endDurationFromBoot.toMillis(),
                    point.value.toDouble(), Quality.UNKNOWN, "UNSPECIFIED")
            }
            dataPoints.getData(DataType.STEPS).forEach { steps(it, Metric.STEPS) }
            dataPoints.getData(DataType.STEPS_DAILY).forEach { steps(it, Metric.STEPS_DAILY) }
            fun total(point: IntervalDataPoint<Double>, metric: Metric) {
                if (point.value !in 0.0..9007199254740991.0) { markGap(); return }
                record(metric,point.startDurationFromBoot.toMillis(),point.endDurationFromBoot.toMillis(),
                    point.value,Quality.UNKNOWN,"UNSPECIFIED")
            }
            dataPoints.getData(DataType.DISTANCE_DAILY).forEach { total(it, Metric.DISTANCE_DAILY) }
            dataPoints.getData(DataType.ELEVATION_GAIN_DAILY).forEach { total(it, Metric.ELEVATION_GAIN_DAILY) }
            dataPoints.getData(DataType.FLOORS_DAILY).forEach { total(it, Metric.FLOORS_DAILY) }
            dataPoints.getData(DataType.CALORIES_DAILY).forEach { total(it, Metric.CALORIES_DAILY) }
            if (rows.isEmpty()) return
            var notifyFace=false
            passiveAccess.applyIfCurrent(ticket) {
                if (!registered()) return@applyIfCurrent
                val grant=grantFor(vault.passivePlan())
                val accepted=rows.filter { it.metric in grant.metrics }
                if (accepted.size!=rows.size) markGap()
                notifyFace=accepted.isNotEmpty() && vault.enqueue(accepted) { passiveRevision.value=Any() }>0 &&
                    accepted.any { it.metric==Metric.HR && it.quality==Quality.VALID }
            }
            if (notifyFace) FaceUpdates.notify(this,immediate=false)
        } catch (_: Exception) {
            markGap()
        } catch (_: LinkageError) {
            markGap()
        }
    }
}
