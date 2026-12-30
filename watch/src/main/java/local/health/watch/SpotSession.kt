package local.health.watch

import android.os.Looper
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.MeasureClient
import androidx.health.services.client.data.*
import androidx.health.services.client.unregisterMeasureCallback
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One manual callback for the entire process. All transitions run on the main dispatcher.
 * A failed release keeps only the client and a detached callback for a stop-only retry.
 * Never keep a result, a UI lambda or a reference to an Activity in that callback. */
internal object SpotSession {
    enum class Phase { IDLE, ACTIVE, STOPPING, FAILED }
    private val current=MutableStateFlow(Phase.IDLE)
    val phase=current.asStateFlow()
    private var owner: Listener?=null

    private class Listener(val client: MeasureClient, var target: MeasureCallback?) : MeasureCallback {
        override fun onRegistrationFailed(throwable: Throwable) {
            target?.onRegistrationFailed(throwable)
        }
        override fun onAvailabilityChanged(dataType: DeltaDataType<*,*>, availability: Availability) {
            target?.onAvailabilityChanged(dataType,availability)
        }
        override fun onDataReceived(data: DataPointContainer) {
            target?.onDataReceived(data)
        }
    }

    private fun mainThread() = check(Looper.myLooper()===Looper.getMainLooper())

    fun requireIdle() {
        mainThread()
        if (current.value==Phase.FAILED) throw SpotFailure(R.string.spot_stop_failed)
        if (current.value!=Phase.IDLE || owner!=null) throw SpotFailure(R.string.spot_busy)
    }

    fun begin(client: MeasureClient, target: MeasureCallback): MeasureCallback {
        requireIdle()
        val listener=Listener(client,target)
        owner=listener
        current.value=Phase.ACTIVE
        return listener
    }

    suspend fun release(callback: MeasureCallback): Boolean {
        mainThread()
        check(current.value==Phase.ACTIVE && callback===owner)
        return stop(checkNotNull(owner))
    }

    suspend fun retryStop(): Boolean {
        mainThread()
        if (current.value!=Phase.FAILED) return false
        return stop(checkNotNull(owner))
    }

    private suspend fun stop(listener: Listener): Boolean {
        listener.target=null
        current.value=Phase.STOPPING
        return withContext(NonCancellable) {
            val stopped=try {
                withTimeout(4_000) {
                    listener.client.unregisterMeasureCallback(DataType.HEART_RATE_BPM,listener)
                }
                true
            } catch (_: Exception) { false }
            catch (_: LinkageError) { false }
            if (stopped) owner=null
            current.value=if (stopped) Phase.IDLE else Phase.FAILED
            stopped
        }
    }
}
