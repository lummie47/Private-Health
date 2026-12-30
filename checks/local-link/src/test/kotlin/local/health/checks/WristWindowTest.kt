package local.health.checks

import local.health.model.*
import local.health.watch.WristWindow
import local.health.watch.PassiveAccess
import local.health.watch.PassiveGrant
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class WristWindowTest {
    @Test fun revokedPermissionAndPreviousListenerCannotAdmitLatePoints() {
        val plan=PassivePlan(setOf(Metric.HR,Metric.STEPS_DAILY),true,true,3)
        val listener=PassiveAccess()
        val ticket=checkNotNull(listener.current { true })
        val newTicket=listener.change { }
        assertFalse(listener.applyIfCurrent(ticket) { fail("old callback persisted data") })
        assertTrue(listener.applyIfCurrent(newTicket) { })
        assertNull(listener.current { false })
        for (mask in 0..7) {
            val pulse=mask and 1 != 0
            val background=mask and 2 != 0
            val steps=mask and 4 != 0
            val grant=PassiveGrant(plan,3,pulse,background,steps)
            assertEquals(pulse && background,Metric.HR in grant.metrics)
            assertEquals(steps,Metric.STEPS_DAILY in grant.metrics)
            assertEquals(steps,grant.sleep)
            for (missing in listOf(null,plan.copy(boot=2))) {
                val denied=PassiveGrant(missing,3,pulse,background,steps)
                assertTrue(denied.metrics.isEmpty())
                assertFalse(denied.sleep)
            }
        }
    }

    @Test fun fullSyntheticDayWithDelayedBatchesAndMissingHour() {
        val hour=3600000L
        val w=WristWindow(3,0,24*hour,listOf(0L until 24*hour),ZoneOffset.UTC)
        for (minute in (0 until 1440).reversed()) {
            val t=minute*60000L+1000
            if (minute/60!=12) {
                val point=Sample("b".repeat(64),Metric.HR,65.0,Quality.VALID,
                    t,t,24*hour,3,t,t,"ACCURACY_HIGH")
                w.accept(point)
                w.accept(point)
            }
        }
        assertEquals(1380,w.count)
        assertEquals(1380,w.offCount)
        assertEquals(hour+60000L,w.maxGap)
    }

    private fun window() = WristWindow(3,1000,9000,listOf(2000L until 4000,5000L until 8000),ZoneOffset.UTC)
    private fun hr(t: Long) = Sample("a".repeat(64),Metric.HR,65.0,Quality.VALID,
        t,t,12000,3,t,t,"ACCURACY_HIGH")
    private fun daily(t: Long,n: Long) = hr(t).copy(metric=Metric.STEPS_DAILY,value=n.toDouble(),
        quality=Quality.UNKNOWN,accuracy="UNSPECIFIED",elapsedStart=0,startMs=1)

    @Test fun delayedAndReorderedUseMeasurementTimeOnly() {
        val w=window()
        listOf(9000L,999,4000,2000,2000,5000,8000).forEach { w.accept(hr(it)) }
        w.accept(hr(3000).copy(boot=2))
        w.accept(hr(3300).copy(acquisition=Acquisition.SPOT))
        assertEquals(4,w.count)
        assertEquals(2,w.offCount)
        assertEquals(5000L,w.offDuration)
        assertEquals(2000L,w.meanInterval)
        assertEquals(3000L,w.maxGap)
    }

    @Test fun missingContactIsNotAReadingAndEdgesCount() {
        val w=window()
        w.accept(hr(5000).copy(quality=Quality.NO_CONTACT,accuracy="NO_CONTACT"))
        w.accept(hr(6000).copy(quality=Quality.LOW,accuracy="ACCURACY_LOW"))
        assertEquals(1,w.noContact)
        assertEquals(1,w.uncertain)
        assertNull(w.maxGap)
        assertNull(w.steps)
        w.accept(hr(2500))
        assertNull(w.meanInterval)
        assertEquals(6500L,w.maxGap)
    }

    @Test fun offGrowthRequiresTwoSnapshotsInSameOffPeriod() {
        val w=window()
        w.accept(daily(2200,124))
        w.accept(daily(5200,190))
        w.accept(daily(5300,20).copy(metric=Metric.STEPS))
        assertNull(w.offIncrease)
        w.accept(daily(7500,210))
        w.accept(daily(6900,198))
        assertEquals(20L,w.offIncrease)
        assertEquals(210L,w.steps)
        w.accept(daily(7500,211))
        assertNull(w.offIncrease)
        assertNull(w.steps)
    }

    @Test fun resetOrMidnightDoesNotInventSteps() {
        val w=window()
        w.accept(daily(2000,100))
        w.accept(daily(2500,90))
        w.accept(daily(3800,120))
        w.accept(daily(5000,140))
        w.accept(daily(5500,155).copy(endMs=86400001,receivedMs=86400002))
        assertNull(w.offIncrease)
    }
}
