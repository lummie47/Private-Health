package local.health.checks

import android.Manifest.permission.ACTIVITY_RECOGNITION
import android.os.SystemClock
import androidx.health.services.client.data.*
import java.time.Duration
import kotlinx.coroutines.runBlocking
import local.health.model.*
import local.health.watch.*
import org.junit.Assert.*
import org.junit.Test

/** Call the production configuration, boot restore and listener against a synthetic provider. */
class CollectorIntegrationTest {
    private val watch=PassiveCollector()
    private val boot=PassiveBoot(watch.prefs,passiveAccess)
    private fun state()=watch.prefs.getString("lastAction",null)
    private suspend fun start() {
        watch.permissions+=setOf(heartPermission,backgroundPermission,ACTIVITY_RECOGNITION)
        watch.configure(true,resume=true)
        assertEquals("registered",state())
        assertEquals(setOf(DataType.HEART_RATE_BPM,DataType.STEPS_DAILY),watch.monitor.installed?.selected)
    }
    private fun nextBoot():PassiveBoot.Claim {
        watch.boot++
        watch.monitor.installed=null
        boot.prepare(watch.boot) { true }
        return checkNotNull(boot.claim(watch.boot,watch.boot))
    }
    private fun packet(seconds:Long)=DataPointContainer().apply {
        val t=Duration.ofSeconds(seconds)
        put(DataType.HEART_RATE_BPM,listOf(Pulse(t,71.0,HeartRateAccuracy(SensorStatus.ACCURACY_HIGH))))
        put(DataType.STEPS_DAILY,listOf(IntervalDataPoint(Duration.ZERO,t,12L)))
    }
    @Test fun delayedFirstPacketAfterRebootAndDuplicateDelivery() = runBlocking {
        start()
        watch.onNewDataPointsReceived(packet(40))
        val claim=nextBoot()
        watch.onNewDataPointsReceived(packet(43))
        assertEquals(2,watch.vault.rows.size)
        watch.restorePassive(claim)
        assertEquals("registered",state())
        val plan=checkNotNull(watch.vault.passivePlan())
        assertEquals(2,plan.boot)
        repeat(3) { watch.flushAfterBoot(plan) }
        assertEquals(1,watch.monitor.flushes)
        repeat(2) { watch.onNewDataPointsReceived(packet(40)) }
        assertEquals(4,watch.vault.rows.size)
        val hour=PassiveHour(2,90000L)
        watch.vault.rows.values.forEach(hour::accept)
        assertEquals(1,hour.count)
        assertTrue(hour.steps)
        assertTrue(runCatching { watch.restorePassive(claim) }.isFailure)
        assertEquals(2,watch.monitor.registrations)
    }
    @Test fun permissionCallbackBlocksNewDataAndAutomaticRestart() = runBlocking {
        start()
        watch.onNewDataPointsReceived(packet(10))
        watch.permissions-=ACTIVITY_RECOGNITION
        watch.onPermissionLost()
        assertEquals("permission_lost",state())
        assertNull(watch.vault.passivePlan())
        watch.permissions+=ACTIVITY_RECOGNITION
        watch.onNewDataPointsReceived(packet(20))
        boot.prepare(2) { error("must stay closed") }
        assertEquals(2,watch.vault.rows.size)
        watch.configure(true,resume=true)
        watch.onNewDataPointsReceived(packet(30))
        assertEquals(4,watch.vault.rows.size)
    }
    @Test fun missedCallbackIsCaughtOnReturnAndRegrantIsNotConsent() = runBlocking {
        for (permission in listOf(heartPermission,backgroundPermission,ACTIVITY_RECOGNITION)) {
            start()
            watch.permissions-=permission
            watch.reviewPassiveAccess()
            watch.permissions+=permission
            watch.reviewPassiveAccess()
            watch.onNewDataPointsReceived(packet(15))
            assertEquals("permission_lost",state())
            assertTrue(watch.vault.rows.isEmpty())
            assertFalse(watch.prefs.getBoolean("resume",true))
        }
    }
    @Test fun revocationInFlightAndMissingCapabilityDenyRestoration() = runBlocking {
        start()
        val claim=nextBoot()
        watch.monitor.duringInstall={ watch.onPermissionLost() }
        assertTrue(runCatching { watch.restorePassive(claim) }.isFailure)
        assertNull(watch.monitor.installed)
        assertEquals("permission_lost",state())
        watch.monitor.duringInstall={}
        start()
        val another=nextBoot()
        watch.monitor.supportedDataTypesPassiveMonitoring.remove(DataType.STEPS_DAILY)
        assertTrue(runCatching { watch.restorePassive(another) }.isFailure)
        assertEquals("restart_required",state())
        assertNull(watch.monitor.installed)
        watch.onNewDataPointsReceived(packet(50))
        assertTrue(watch.vault.rows.isEmpty())
    }
    @Test fun invalidTimingAndNoContactDoNotCreateReliableObservations() = runBlocking {
        start()
        watch.onNewDataPointsReceived(packet(91))
        assertTrue(watch.vault.rows.isEmpty())
        assertTrue(GapNotice.history(watch.prefs))
        watch.onNewDataPointsReceived(DataPointContainer().apply {
            put(DataType.HEART_RATE_BPM,listOf(Pulse(Duration.ofSeconds(60),0.0,HeartRateAccuracy(SensorStatus.NO_CONTACT))))
        })
        val hour=PassiveHour(1,90000)
        watch.vault.rows.values.forEach(hour::accept)
        assertTrue(hour.contactLost)
        assertEquals(0,hour.count)
    }

    @Test fun lostBackgroundPermissionFiltersBatchBeforeTheNextForegroundCheck() = runBlocking {
        start()
        watch.permissions-=backgroundPermission
        watch.onNewDataPointsReceived(packet(19))
        assertEquals(Metric.STEPS_DAILY,watch.vault.rows.values.single().metric)
        watch.reviewPassiveAccess()
        assertEquals("permission_lost",state())
        watch.onNewDataPointsReceived(packet(20))
        assertEquals(1,watch.vault.rows.size)
    }

    @Test fun aStopDuringRecoveryCannotBeUndoneByALateJob() = runBlocking {
        start()
        val claim=nextBoot()
        watch.configure(false)
        watch.restorePassive(claim)
        watch.onNewDataPointsReceived(packet(20))
        assertTrue(watch.vault.rows.isEmpty())
        assertNull(watch.vault.passivePlan())
        assertNull(watch.monitor.installed)
        assertEquals("stopped",state())
    }

    @Test fun fullDayAfterBootWithBatchedCallbacksOffWristAndRevocation() = runBlocking {
        start()
        watch.onNewDataPointsReceived(packet(1))
        watch.restorePassive(nextBoot())
        val bootNumber=watch.boot
        val removed=7
        val revoked=14
        repeat(24) { hour ->
            if (hour==revoked) {
                watch.permissions-=backgroundPermission
                watch.reviewPassiveAccess()
                assertEquals("permission_lost",state())
                assertFalse(watch.prefs.getBoolean("resume",true))
            }
            if (hour==revoked+1) start()
            val before=watch.vault.rows.size
            repeat(12) { block ->
                // Restore the permission halfway through the gap. Only explicit
                // reconfiguration at the start of the next hour may reopen the listener.
                if (hour==revoked && block==6) watch.permissions+=backgroundPermission
                val base=hour*3_600_000L+block*300_000L
                val batch=DataPointContainer().apply {
                    val status=if (hour==removed) SensorStatus.NO_CONTACT else SensorStatus.ACCURACY_HIGH
                    put(DataType.HEART_RATE_BPM,(59 downTo 0).map { n ->
                        Pulse(Duration.ofMillis(base+n*5000L+1000L),if (hour==removed) 0.0 else 71.0,
                            HeartRateAccuracy(status))
                    })
                    put(DataType.STEPS_DAILY,listOf(IntervalDataPoint(Duration.ZERO,
                        Duration.ofMillis(base+299_000L),hour*120L+block*10L)))
                }
                SystemClock.at(base+300_000L) {
                    val previous=passiveRevision.value
                    watch.onNewDataPointsReceived(batch)
                    val first=passiveRevision.value
                    if (hour==revoked) assertSame(previous,first) else assertNotSame(previous,first)
                    watch.onNewDataPointsReceived(batch)
                    assertSame(first,passiveRevision.value)
                }
            }
            val summary=PassiveHour(bootNumber,(hour+1)*3_600_000L)
            watch.vault.rows.values.forEach(summary::accept)
            val reliable=hour!=removed && hour!=revoked
            assertEquals(if (reliable) 720 else 0,summary.count)
            assertEquals(hour==removed,summary.contactLost)
            assertEquals(hour!=revoked,summary.steps)
            assertEquals(if (reliable) 5000L else null,summary.longestIntervalMs)
            assertEquals(if (hour==revoked) 0 else 732,watch.vault.rows.size-before)
        }
        assertEquals(2+23*732,watch.vault.rows.size)
        assertEquals(3,watch.monitor.registrations)
        assertEquals(0,watch.monitor.flushes)
        assertEquals("registered",state())
        assertTrue(watch.prefs.getBoolean("resume",false))
    }
}
