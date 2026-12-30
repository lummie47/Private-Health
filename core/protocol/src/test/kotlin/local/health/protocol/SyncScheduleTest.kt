package local.health.protocol

import org.junit.Assert.*
import org.junit.Test

class SyncScheduleTest {
    @Test fun replacingAnAppointmentCannotReopenAPreviousSlot() {
        val first=SyncSchedule.PERIOD*5
        val next=first+SyncSchedule.PERIOD
        assertTrue(SyncSchedule.maySchedule(first,false,first))
        assertFalse(SyncSchedule.maySchedule(first,true,first))
        assertTrue(SyncSchedule.maySchedule(first,true,next))
        for (used in listOf(false,true)) {
            for (older in listOf(first,first-SyncSchedule.PERIOD,0L,Long.MIN_VALUE))
                assertFalse(SyncSchedule.maySchedule(next,used,older))
            assertFalse(SyncSchedule.maySchedule(first,used,next+1))
            assertFalse(SyncSchedule.maySchedule(first-1,used,next))
            assertFalse(SyncSchedule.maySchedule(0,used,next))
            assertTrue(SyncSchedule.maySchedule(next,used,next+SyncSchedule.PERIOD*4))
        }
    }

    @Test fun encryptedAppointmentKeepsTheOriginalLimitOnBothClocks() {
        val slot=SyncSchedule.PERIOD*5
        val due=5000000L
        for (phone in listOf(false,true)) {
            val target=SyncSchedule.directTarget(slot,phone)
            val tolerance=if (phone) 2000L else 5000L
            for (lag in listOf(-5000L,-4999L,-1L,0L,1L,29999L,30000L,30001L)) {
                for (offset in listOf(-tolerance-1,-tolerance,0L,tolerance,tolerance+1)) {
                    val wall=target+lag+offset
                    val now=due+lag
                    val value=SyncSchedule.recordedSlot(wall,now,target,due,phone)
                    val valid=offset in -tolerance..tolerance && lag<=30000 && lag+offset<=30000
                    assertEquals(if (valid) slot else null,value)
                    assertEquals(valid && lag>=0,SyncSchedule.eligible(wall,now,target,due,!phone))
                    assertNull(SyncSchedule.recordedSlot(wall,now,target,due,!phone))
                }
            }
            assertNull(SyncSchedule.recordedSlot(target,0,target,0,phone))
            assertNull(SyncSchedule.recordedSlot(target,due,target+1,due,phone))
            assertNull(SyncSchedule.recordedSlot(1,1,Long.MAX_VALUE,Long.MAX_VALUE,phone))
        }
    }

    @Test fun replacementKeepsAnExistingSlotInsideTheNormalGuard() {
        val slot=SyncSchedule.PERIOD*3
        val due=5000000L
        for (phone in listOf(true,false)) {
            val target=SyncSchedule.directTarget(slot,phone)
            for (untilSlot in listOf(45000L,44999L,30000L,10000L,9000L,7000L)) {
                val wall=slot-untilSlot
                val elapsed=due-(target-wall)
                assertEquals(if (untilSlot<45000) slot+SyncSchedule.PERIOD else slot,SyncSchedule.next(wall,false))
                val kept=SyncSchedule.returningSlot(wall,elapsed,target,due,phone)
                if (target-wall>=5000) assertEquals(slot,kept) else assertNull(kept)
                assertFalse(SyncSchedule.eligible(wall,elapsed,target,due,!phone))
            }
        }
    }

    @Test fun replacementRejectsDriftPastOrOffCadenceDeadlines() {
        val slot=SyncSchedule.PERIOD*5
        val due=6000000L
        for (phone in listOf(true,false)) {
            val target=SyncSchedule.directTarget(slot,phone)
            val tolerance=if (phone) 2000L else 5000L
            fun retain(wallLeft: Long, elapsedLeft: Long)=
                SyncSchedule.returningSlot(target-wallLeft,due-elapsedLeft,target,due,phone)
            assertEquals(slot,retain(5000,5000))
            assertEquals(slot,retain(20000,20000+tolerance))
            assertEquals(slot,retain(20000,20000-tolerance))
            assertNull(retain(20000,20001+tolerance))
            assertNull(retain(20000,19999-tolerance))
            for (left in listOf(-30000L,-1L,0L,4999L,SyncSchedule.PERIOD+SyncSchedule.EARLY_GUARD)) {
                assertNull(retain(left,left))
                assertNull(retain(left,5000))
                assertNull(retain(5000,left))
            }
            assertNull(SyncSchedule.returningSlot(target-20000,due-20000,target,due,!phone))
            assertNull(SyncSchedule.returningSlot(target-19999,due-20000,target+1,due,phone))
            assertNull(SyncSchedule.returningSlot(0,0,Long.MAX_VALUE,Long.MAX_VALUE,phone))
            assertNull(SyncSchedule.returningSlot(-1,0,target,due,phone))
        }
    }

    @Test fun naturalWakeRetiresExpiredOrDisplacedDeadlinesWithoutAdmittingEarlyRadio() {
        for (watch in listOf(false,true)) {
            val tolerance=if (watch) 5000L else 2000L
            for (lag in listOf(-90000L,-1L,0L,1L,29999L,30000L,30001L,368317L)) {
                for (offset in listOf(-3600000L,-tolerance-1,-tolerance,0L,tolerance,tolerance+1,3600000L)) {
                    val target=5000000L
                    val elapsed=100000L+lag
                    val wall=target+lag+offset
                    val state=SyncSchedule.onWake(wall,elapsed,target,100000L,watch)
                    if (lag>=0) assertEquals(SyncSchedule.timing(wall,elapsed,target,100000L,watch),state)
                    else assertEquals(if (kotlin.math.abs(offset)>tolerance) SyncSchedule.Timing.CLOCK_SHIFT
                        else SyncSchedule.Timing.EARLY,state)
                    assertEquals(SyncSchedule.eligible(wall,elapsed,target,100000L,watch),state==SyncSchedule.Timing.READY)
                }
            }
        }
    }

    @Test fun wakeInspectionRejectsInvalidTimesAndHandlesExtremeRemainingDurations() {
        fun result(wall: Long, elapsed: Long,target: Long,due: Long)=
            SyncSchedule.onWake(wall,elapsed,target,due,false)
        assertEquals(SyncSchedule.Timing.INVALID,result(100,300,-1,400))
        assertEquals(SyncSchedule.Timing.INVALID,result(100,-1,300,400))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,result(Long.MAX_VALUE,0,0,1))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,result(0,0,Long.MAX_VALUE,1))
        assertEquals(SyncSchedule.Timing.EARLY,result(0,0,Long.MAX_VALUE,Long.MAX_VALUE))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,result(0,0,1,Long.MAX_VALUE))
    }

    @Test fun directOffsetsKeepTheOriginalSlotAndReceiverLead() {
        val now=SyncSchedule.PERIOD-SyncSchedule.EARLY_GUARD
        val slot=SyncSchedule.next(now,false)
        val receive=SyncSchedule.directTarget(slot,true)
        val send=SyncSchedule.directTarget(slot,false)
        assertEquals(SyncSchedule.PERIOD,slot)
        assertTrue(now<receive && receive<send && send<slot)
        assertEquals(2000L,slot-send)
        assertTrue(SyncSchedule.eligible(slot,slot,send,send,true))
        assertFalse(SyncSchedule.eligible(slot+30000,slot+30000,send,send,true))
        assertEquals(2000L,send-receive)
        assertEquals(slot,SyncSchedule.next(now-1,false))
        assertEquals(slot+SyncSchedule.PERIOD,SyncSchedule.next(now+1,false))
        assertThrows(IllegalArgumentException::class.java) { SyncSchedule.directTarget(0,false) }
    }

    @Test fun expiredWindowsHaveDistinctReasons() {
        fun result(delta: Long, late: Long) =
            SyncSchedule.timing(10000+delta,10000+late,10000,10000,true)
        assertEquals(SyncSchedule.Timing.INVALID,result(-10001,0))
        assertEquals(SyncSchedule.Timing.EARLY,result(0,-1))
        assertEquals(SyncSchedule.Timing.LATE,result(30001,30001))
        assertEquals(SyncSchedule.Timing.WALL_LATE,result(30001,25001))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,result(-5001,0))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,result(5001,0))
        assertEquals(SyncSchedule.Timing.READY,result(30000,30000))
        assertEquals(SyncSchedule.Timing.READY,result(-5000,0))
        assertEquals(SyncSchedule.Timing.CLOCK_SHIFT,SyncSchedule.timing(0,30000,Long.MAX_VALUE,0,true))
    }

    @Test fun reportingDoesNotWidenAnyBoundary() {
        for (watch in listOf(false,true)) {
            val tolerance=if (watch) 5000L else 2000L
            for (late in listOf(-1L,0L,1L,25000L,30000L,30001L)) {
                for (delta in listOf(-tolerance-1,-tolerance,late-tolerance-1,late-tolerance,
                        late+tolerance,late+tolerance+1,30000L,30001L)) {
                    val expected=late in 0..30000L && delta in -tolerance..30000L &&
                        kotlin.math.abs(delta-late)<=tolerance
                    assertEquals(expected,SyncSchedule.eligible(50000+delta,50000+late,50000,50000,watch))
                }
            }
        }
    }

    @Test fun rollingScheduleHasNoCatchupOrLimit() {
        var wall = 7L
        repeat(1024) { i ->
            val next = SyncSchedule.next(wall, false)
            assertTrue(next-wall >= SyncSchedule.EARLY_GUARD)
            assertEquals(0L, next % SyncSchedule.PERIOD)
            assertTrue(SyncSchedule.keep(true,true,true,0,false,i+1))
            wall = next + if (i%2==0) 300 else 7*SyncSchedule.PERIOD
        }
        assertThrows(ArithmeticException::class.java) { SyncSchedule.next(Long.MAX_VALUE,false) }
    }
    @Test fun stopOnRevocationEmptyQueueOrEndOfDiagnostic() {
        assertFalse(SyncSchedule.keep(true,false,true,0,false,1))
        assertFalse(SyncSchedule.keep(false,true,false,5,false,1))
        assertFalse(SyncSchedule.keep(true,true,false,0,false,1))
        assertTrue(SyncSchedule.keep(true,true,false,1,true,1))
        assertFalse(SyncSchedule.keep(true,true,true,0,true,2))
        assertTrue(SyncSchedule.next(0,true)>EventPolicy.POWER_QUIET_MS+8000)
    }
    @Test fun frozenHeadIsSeparate() {
        assertEquals(0L, SyncSchedule.batches(0,0))
        assertEquals(1L, SyncSchedule.batches(8,0))
        assertEquals(2L, SyncSchedule.batches(8,3))
        assertEquals(2L, SyncSchedule.batches(11,8))
        assertEquals(3L, SyncSchedule.batches(12,3))
        assertThrows(IllegalArgumentException::class.java) { SyncSchedule.batches(2,3) }
    }
    @Test fun watchCorrectionOnlyOnScheduledLongWindows() {
        assertTrue(SyncSchedule.eligible(6556,10000,10000,10000,true))
        assertFalse(SyncSchedule.eligible(6556,10000,10000,10000))
        assertFalse(SyncSchedule.eligible(6556,9999,10000,10000,true))
        assertFalse(SyncSchedule.eligible(4999,10000,10000,10000,true))
        assertFalse(SyncSchedule.eligible(40001,40001,10000,10000,true))
        assertFalse(SyncSchedule.eligible(40001,35001,10000,10000,true))
    }
    @Test fun checkBothClocks() {
        assertTrue(SyncSchedule.eligible(4000,3000,3500,2500))
        assertFalse(SyncSchedule.eligible(4000,3000,3500,3100))
        assertFalse(SyncSchedule.eligible(10000,3000,3500,2500))
        assertFalse(SyncSchedule.eligible(40000,40000,3500,3500))
        assertFalse(SyncSchedule.eligible(-1,0,0,0))
    }
}
