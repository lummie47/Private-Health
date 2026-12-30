package local.health.checks

import android.content.SharedPreferences
import local.health.model.*
import local.health.watch.*
import org.junit.Assert.*
import org.junit.Test

class PassiveRecoveryTest {
    private val prefs=SharedPreferences()
    private val access=PassiveAccess()
    private val boot=PassiveBoot(prefs,access)
    private val plan=PassivePlan(setOf(Metric.HR,Metric.STEPS_DAILY),true,true,7)
    private fun state()=prefs.getString("lastAction",null)
    private fun register(n:Int=7, opt:Boolean=true)=access.change {
        check(prefs.edit().putString("lastAction","registered").putInt("registeredBoot",n)
            .putBoolean("resume",opt).commit())
    }
    private fun pulse(t:Long,boot:Int=8)=Sample("c".repeat(64),Metric.HR,72.0,Quality.VALID,
        t+1,t+1,9_000_000,boot,t,t,"ACCURACY_HIGH")

    @Test fun bootClaimIsSingleUseAndOnlyNewPassiveDataCounts() {
        val old=register()
        var jobs=0
        repeat(2) { boot.prepare(8) { jobs++; true } }
        assertEquals(1,jobs)
        assertFalse(access.applyIfCurrent(old) { fail() })
        val claim=checkNotNull(boot.claim(8,8))
        assertTrue(claim.matches(plan,8))
        assertFalse(claim.matches(plan.copy(afterBoot=false),8))
        assertNull(boot.claim(8,8))
        assertEquals("restart_required",state())
        val hour=PassiveHour(8,5000)
        hour.accept(pulse(2000,7))
        hour.accept(pulse(2000).copy(acquisition=Acquisition.SPOT))
        hour.accept(pulse(5001))
        assertEquals(0,hour.count)
        assertNull(hour.longestIntervalMs)
        check(access.applyIfCurrent(claim.ticket) { register(8) })
        listOf(4000L,3000L,1000L,4000L).forEach { hour.accept(pulse(it)) }
        assertEquals(3,hour.count)
        assertEquals(2000L,hour.longestIntervalMs)
        assertEquals(1000L,hour.sinceLastMs)
        boot.prepare(8) { error("duplicate job") }
        assertEquals("registered",state())
    }

    @Test fun lostGrantStopsOldListenerEvenIfPlatformSkippedItsCallback() {
        for (mask in 0..7) {
            val ticket=register()
            val grant=PassiveGrant(plan,7,mask and 1!=0,mask and 2!=0,mask and 4!=0)
            val withdrawn=boot.missingAccess(ticket,plan,7,grant)
            if (mask==7) {
                assertNull(withdrawn)
                assertEquals("registered",state())
            } else {
                assertNotNull(withdrawn)
                assertFalse(access.applyIfCurrent(ticket) { fail() })
                assertFalse(prefs.getBoolean("resume",true))
                assertTrue(GapNotice.history(prefs))
                boot.prepare(8) { error("revoked registration") }
                assertEquals("permission_lost",state())
                register()
                assertFalse(access.applyIfCurrent(withdrawn!!) { fail() })
            }
        }
    }

    @Test fun lateInspectionAndUnusedPermissionNeverRevokeNewPlan() {
        val old=register()
        val current=register()
        val denied=PassiveGrant(plan,7,false,false,false)
        assertNull(boot.missingAccess(old,plan,7,denied))
        assertNull(boot.missingAccess(current,plan,8,denied))
        val steps=plan.copy(types=setOf(Metric.STEPS_DAILY))
        assertNull(boot.missingAccess(current,steps,7,PassiveGrant(steps,7,false,false,true)))
        assertEquals("registered",state())
    }

    @Test fun cancellationAndFailureCannotRestoreListening() {
        for (mode in 0..5) {
            register(opt=mode!=0)
            prefs.refuseNext=mode==1
            boot.prepare(8) { mode!=2 }
            when (mode) {
                3 -> boot.fail(8)
                4 -> boot.permissionLost()
                5 -> assertNull(boot.claim(8,9))
            }
            assertNull(boot.claim(8,8))
            assertFalse(prefs.getBoolean("resume",true))
            assertNotEquals("registered",state())
        }
    }

    @Test fun qualityBoundariesAndStepSnapshotsAreIndependent() {
        val summary=PassiveHour(8,4_000_000)
        summary.accept(pulse(399999))
        summary.accept(pulse(500000).copy(quality=Quality.NO_CONTACT,accuracy="NO_CONTACT"))
        summary.accept(pulse(600000).copy(quality=Quality.LOW,accuracy="ACCURACY_LOW"))
        summary.accept(pulse(700000).copy(accuracy="UNKNOWN"))
        assertTrue(summary.contactLost && summary.uncertain)
        assertNull(summary.sinceLastMs)
        val step=pulse(800000).copy(metric=Metric.STEPS_DAILY,quality=Quality.UNKNOWN,
            accuracy="UNSPECIFIED",value=0.0)
        summary.accept(step.copy(value=0.5))
        assertFalse(summary.steps)
        summary.accept(step)
        assertTrue(summary.steps)
        summary.accept(pulse(400000))
        summary.accept(pulse(4_000_000))
        assertEquals(3600000L,summary.longestIntervalMs)
        assertEquals("PassiveHour(redacted)",summary.toString())
    }

    @Test fun oneDayOfDelayedPointsDoesNotFillAnOffWristHour() {
        var saved=0
        repeat(24) { h ->
            val now=(h+1)*3600000L
            val summary=PassiveHour(8,now)
            for (minute in 59 downTo 0) {
                val t=h*3600000L+minute*60000L+500
                val point=pulse(500).copy(startMs=t,endMs=t,receivedMs=now,elapsedStart=t,elapsedEnd=t)
                if (h==9) {
                    summary.accept(point.copy(quality=Quality.NO_CONTACT,accuracy="NO_CONTACT"))
                } else {
                    summary.accept(point)
                    summary.accept(point)
                }
            }
            assertEquals(if (h==9) 0 else 60,summary.count)
            assertEquals(h==9,summary.contactLost)
            if (h==9) assertNull(summary.longestIntervalMs) else assertEquals(60000L,summary.longestIntervalMs)
            saved+=summary.count
        }
        assertEquals(1380,saved)
    }
}
