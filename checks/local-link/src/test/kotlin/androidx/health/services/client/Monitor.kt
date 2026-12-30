package androidx.health.services.client

import android.content.Context
import androidx.health.services.client.data.*

abstract class PassiveListenerService : Context() {
    abstract fun onUserActivityInfoReceived(info:UserActivityInfo)
    abstract fun onPermissionLost()
    abstract fun onNewDataPointsReceived(dataPoints:DataPointContainer)
}
object HealthServices { fun getClient(context:Context)=context.monitor }
class Monitor {
    val passiveMonitoringClient get()=this
    val supportedDataTypesPassiveMonitoring=mutableSetOf<DataType<*,*>>(DataType.HEART_RATE_BPM,
        DataType.STEPS_DAILY,DataType.STEPS)
    val supportedUserActivityStates=UserActivityState.entries.toSet()
    var registrations=0
    var flushes=0
    var installed:PassiveListenerConfig?=null
    var duringInstall:()->Unit={}
    suspend fun getCapabilities()=this
    suspend fun setPassiveListenerService(type:Class<*>,config:PassiveListenerConfig) {
        require(PassiveListenerService::class.java.isAssignableFrom(type))
        registrations++
        installed=config
        duringInstall()
    }
    suspend fun clearPassiveListenerService() { installed=null }
    suspend fun flush() { flushes++ }
}
