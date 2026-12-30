package local.health.watch

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.MeasureClient
import androidx.health.services.client.data.*
import androidx.health.services.client.getCapabilities
import kotlinx.coroutines.*
import local.health.model.*
import local.health.protocol.observationId
import local.health.storage.Vault

internal class SpotFailure(val messageId: Int) : Exception()
internal class SpotResult(val bpm: Double, val measured: Long, val received: Long,
                          val elapsed: Long, val accuracy: String)

private fun Context.charging() = getSystemService(BatteryManager::class.java).isCharging

/** Run on the main dispatcher. Health Services delivers events through the main executor. */
internal suspend fun Context.measureSpot(hint: (Int) -> Unit, progress: (Int) -> Unit): SpotResult {
    SpotSession.requireIdle()
    if (!allowed(heartPermission)) throw SpotFailure(R.string.spot_denied)
    if (charging()) throw SpotFailure(R.string.spot_charging)
    val client = HealthServices.getClient(this).measureClient
    val capabilities = withTimeoutOrNull(5_000) { client.getCapabilities() }
        ?: throw SpotFailure(R.string.spot_service)
    if (DataType.HEART_RATE_BPM !in capabilities.supportedDataTypesMeasure)
        throw SpotFailure(R.string.spot_unsupported)
    currentCoroutineContext().ensureActive()
    // Permission and charging state may change during the capability query.
    if (!allowed(heartPermission)) throw SpotFailure(R.string.spot_denied)
    if (charging()) throw SpotFailure(R.string.spot_charging)
    return capture(client, hint=hint, beforeRetry={
        if (!allowed(heartPermission)) throw SpotFailure(R.string.spot_denied)
        if (charging()) throw SpotFailure(R.string.spot_charging)
    }, progress=progress)
}

internal suspend fun Context.capture(client: MeasureClient, hint: (Int) -> Unit = {},
                                     beforeRetry: (() -> Unit)? = null,
                                     progress: (Int) -> Unit): SpotResult {
    val deadline = SystemClock.elapsedRealtime() + SpotGate.TIMEOUT_MS
    val first = captureWindow(client,deadline,beforeRetry!=null,hint,progress)
    if (first!=null) return first
    // The old listener must have detached and unregistered before we get here.
    currentCoroutineContext().ensureActive()
    checkNotNull(beforeRetry).invoke()
    hint(R.string.spot_retrying)
    return checkNotNull(captureWindow(client,deadline,false,hint,progress))
}

private suspend fun Context.captureWindow(client: MeasureClient,deadline: Long,canRetry: Boolean,
                                          hint: (Int) -> Unit,progress: (Int) -> Unit): SpotResult? {
    val started=SystemClock.elapsedRealtime()
    if (started>=deadline) throw SpotFailure(R.string.spot_timeout)
    val type = DataType.HEART_RATE_BPM
    val result = CompletableDeferred<SpotResult>()
    val gate = SpotGate(started)
    var status: Availability? = null
    var hasSamples = false
    var offBody = false
    var resumeAfter = Long.MIN_VALUE
    var startedRun = false
    var reason = R.string.spot_no_samples
    val callback = object : MeasureCallback {
        override fun onRegistrationFailed(throwable: Throwable) {
            result.completeExceptionally(SpotFailure(R.string.spot_service))
        }

        override fun onAvailabilityChanged(dataType: DeltaDataType<*,*>, availability: Availability) {
            if (dataType != type || !result.isActive) return
            // OFF_BODY may be the initial status. Keep the same bounded subscription
            // while the sensor acquires contact. Never carry a streak across a gap.
            if (availability==status) return
            val previous=status
            status=availability
            offBody = availability == DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY
            hint(if (offBody) R.string.spot_contact_wait else R.string.spot_wait)
            if (availability != DataTypeAvailability.AVAILABLE) {
                resumeAfter=SystemClock.elapsedRealtime()
                gate.lostSignal()
                progress(0)
            } else if (previous!=null && previous!=DataTypeAvailability.ACQUIRING) {
                resumeAfter=SystemClock.elapsedRealtime()
            }
            if (availability == DataTypeAvailability.UNAVAILABLE)
                result.completeExceptionally(SpotFailure(R.string.spot_service))
        }

        override fun onDataReceived(data: DataPointContainer) {
            if (!result.isActive) return
            val elapsed = SystemClock.elapsedRealtime()
            if (elapsed>=deadline) return
            val points=data.getData(type)
            if (points.isEmpty()) return
            hasSamples=true
            // Availability and the quality of each sample arrive independently. During
            // ACQUIRING use only new, individually rated points after that status change.
            if (status!=null && status!=DataTypeAvailability.AVAILABLE &&
                status!=DataTypeAvailability.ACQUIRING) return
            val received = System.currentTimeMillis()
            for (point in points.sortedBy { it.timeDurationFromBoot }) {
                val measured = point.timeDurationFromBoot.toMillis()
                if (measured <= resumeAfter) {
                    reason=R.string.spot_old
                    continue
                }
                val accuracy = (point.accuracy as? HeartRateAccuracy)?.sensorStatus?.name ?: "UNKNOWN"
                val accepted = gate.accept(measured,elapsed,point.value,accuracy)
                if (gate.consecutive>0) startedRun=true
                reason=when {
                    startedRun -> R.string.spot_timeout
                    measured>elapsed -> R.string.spot_clock
                    measured<=started || elapsed-measured>4_000L -> R.string.spot_old
                    accuracy=="NO_CONTACT" -> R.string.spot_no_contact
                    accuracy=="UNKNOWN" -> R.string.spot_no_quality
                    else -> R.string.spot_quality
                }
                progress(gate.consecutive)
                if (accepted) {
                    result.complete(SpotResult(point.value,received - (elapsed - measured),received,measured,accuracy))
                    return
                }
            }
        }
    }
    val listener=SpotSession.begin(client,callback)
    try {
        client.registerMeasureCallback(type,mainExecutor,listener)
        if (canRetry) {
            val first=withTimeoutOrNull(12_000L) { result.await() }
            if (first!=null) return first
            if (!hasSamples && !offBody && status!=DataTypeAvailability.ACQUIRING &&
                SystemClock.elapsedRealtime()<deadline) return null
        }
        return withTimeoutOrNull(deadline-SystemClock.elapsedRealtime()) { result.await() }
            ?: throw SpotFailure(when {
                offBody -> R.string.spot_off_body
                startedRun -> R.string.spot_timeout
                status==DataTypeAvailability.ACQUIRING && !hasSamples -> R.string.spot_not_ready
                status!=null && status!=DataTypeAvailability.AVAILABLE &&
                    status!=DataTypeAvailability.ACQUIRING -> R.string.spot_unknown_state
                else -> reason
            })
    } finally {
        gate.close()
        result.cancel()
        if (!SpotSession.release(listener)) throw SpotFailure(R.string.spot_stop_failed)
    }
}

/** Called only after the transient callback is released. The passive subscription is independent. */
internal fun Context.storeSpot(point: SpotResult) {
    if (charging()) throw SpotFailure(R.string.spot_charging)
    if (!allowed(heartPermission)) throw SpotFailure(R.string.spot_denied)
    val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT)
    val vault = Vault.open(this)
    val id = observationId(vault.namespace,boot,Metric.HR,point.elapsed,point.elapsed,Acquisition.SPOT)
    val sample = Sample(id,Metric.HR,point.bpm,Quality.VALID,point.measured,point.measured,
        point.received,boot,point.elapsed,point.elapsed,point.accuracy,Acquisition.SPOT)
    vault.enqueue(listOf(sample))
    FaceUpdates.notify(this,immediate=true)
}
