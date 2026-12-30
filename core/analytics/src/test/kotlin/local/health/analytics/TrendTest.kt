package local.health.analytics

import java.time.*
import local.health.model.*
import org.junit.Assert.*
import org.junit.Test

class TrendTest {
    @Test fun activitySnapshotsNeverAccumulateOrInventMissingDays() {
        val window=ChartWindow(date,date.plusDays(2),ZoneId.of("UTC"))
        for (series in listOf(Series.DISTANCE,Series.ELEVATION,Series.FLOORS,Series.CALORIES)) {
            val b=TrendBuilder(series,window)
            fun total(t:Long,n:Double) = Sample("a".repeat(64),requireNotNull(series.total),n,
                Quality.UNKNOWN,t,t,t,0,1,1,"UNSPECIFIED")
            b.observe(total(window.from+200,2.25))
            b.observe(total(window.from+10,5.75))
            b.observe(point(window.from+300,15.0,Metric.STEPS_DAILY))
            b.observe(total(window.until-1,0.0))
            val trend=b.finish()
            assertEquals(listOf(2.25,null,0.0),trend.buckets.map { it.value })
            assertEquals(1.125,trend.mean!!,0.00001)
        }
    }

    private val date = LocalDate.of(2025,2,4)
    private val day = ChartWindow(date,date,ZoneId.of("UTC"))
    private fun point(t:Long,n:Double,metric:Metric=Metric.HR) =
        Sample("a".repeat(64),metric,n,Quality.VALID,t,t,t,0,1,1,"ACCURACY_HIGH")

    @Test fun noInterpolationAndNoMixOfModes() {
        val b = TrendBuilder(Series.PULSE,day)
        b.observe(point(day.from-1,200.0))
        b.observe(point(day.from,60.0))
        b.observe(point(day.from+10,90.0))
        b.observe(point(day.from+20,110.0).copy(acquisition=Acquisition.SPOT))
        b.observe(point(day.from+30,30.0).copy(quality=Quality.LOW))
        b.observe(point(day.until-1,60.0))
        b.observe(point(day.until,180.0))
        val t = b.finish()
        assertEquals(3L,t.count)
        assertEquals(70.0,t.mean!!,0.001)
        assertEquals(60.0,t.buckets.first().low)
        assertEquals(90.0,t.buckets.first().high)
        assertNull(t.buckets[1].value)
        val spot = TrendBuilder(Series.SPOT,day)
        spot.observe(point(day.from,60.0))
        assertEquals(0L,spot.finish().count)
    }

    @Test fun dailyTotalsUseLatestEvenIfLower() {
        val b = TrendBuilder(Series.STEPS,day)
        b.observe(point(day.from+200,22.0,Metric.STEPS_DAILY))
        b.observe(point(day.from,100.0,Metric.STEPS_DAILY))
        b.observe(point(day.from+300,89.0,Metric.STEPS))
        assertEquals(22.0,b.finish().buckets.first().value)
        assertNull(b.finish().buckets.last().value)
    }

    @Test fun springAndAutumnRespectElapsedHours() {
        val z = ZoneId.of("Europe/Berlin")
        fun hours(d: LocalDate) = ChartWindow(d,d,z).edges(true).size-1
        assertEquals(23,hours(LocalDate.of(2025,3,30)))
        assertEquals(25,hours(LocalDate.of(2025,10,26)))
    }

    @Test fun missingSleepDiffersFromConfirmedZero() {
        val b = TrendBuilder(Series.SLEEP,ChartWindow(date,date.plusDays(2),day.zone))
        b.sleep(0,null)
        b.sleep(1,Duration.ZERO)
        b.sleep(2,Duration.ofMinutes(400))
        val t = b.finish()
        assertNull(t.buckets.first().value)
        assertEquals(0.0,t.buckets[1].value)
        assertEquals(200.0,t.mean)
    }

    @Test fun fullRangeBeyondFirstPage() {
        val b = TrendBuilder(Series.PULSE,day)
        repeat(50000) { b.observe(point(day.from+it,if (it==1) 151.0 else 76.0)) }
        val result = b.finish()
        assertEquals(50000L,result.count)
        assertEquals(151.0,result.max)
        assertEquals(24,result.buckets.size)
    }
}
