package androidx.health.services.client.data

import java.time.Duration
import java.time.Instant

class DataType<T,P> {
    companion object {
        val HEART_RATE_BPM=DataType<Double,Pulse>()
        val STEPS=DataType<Long,IntervalDataPoint<Long>>()
        val STEPS_DAILY=DataType<Long,IntervalDataPoint<Long>>()
        val DISTANCE_DAILY=DataType<Double,IntervalDataPoint<Double>>()
        val ELEVATION_GAIN_DAILY=DataType<Double,IntervalDataPoint<Double>>()
        val FLOORS_DAILY=DataType<Double,IntervalDataPoint<Double>>()
        val CALORIES_DAILY=DataType<Double,IntervalDataPoint<Double>>()
    }
}
class HeartRateAccuracy(val sensorStatus:SensorStatus)
enum class SensorStatus { ACCURACY_HIGH, NO_CONTACT, ACCURACY_LOW }
class Pulse(val timeDurationFromBoot:Duration,val value:Double,val accuracy:Any?)
class IntervalDataPoint<T>(val startDurationFromBoot:Duration,val endDurationFromBoot:Duration,val value:T)
enum class UserActivityState { USER_ACTIVITY_ASLEEP, USER_ACTIVITY_PASSIVE, USER_ACTIVITY_EXERCISE, USER_ACTIVITY_UNKNOWN }
class UserActivityInfo(val userActivityState:UserActivityState,val stateChangeTime:Instant)
class DataPointContainer {
    private val rows=mutableMapOf<DataType<*,*>,List<*>>()
    fun <T,P> put(type:DataType<T,P>, points:List<P>) { rows[type]=points }
    @Suppress("UNCHECKED_CAST")
    fun <T,P> getData(type:DataType<T,P>): List<P> = (rows[type] as List<P>?).orEmpty()
}
class PassiveListenerConfig {
    companion object { fun builder()=PassiveListenerConfig() }
    var selected=emptySet<DataType<*,*>>()
    var sleep=false
    fun setDataTypes(types:Set<DataType<*,*>>) = apply { selected=types }
    fun setShouldUserActivityInfoBeRequested(enabled:Boolean) = apply { sleep=enabled }
    fun build()=this
}
