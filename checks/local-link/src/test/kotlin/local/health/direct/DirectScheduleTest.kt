package local.health.direct

import local.health.protocol.SyncSchedule
import org.junit.Assert.*
import org.junit.Test

/** Two local planners on simulated clocks. No assumptions about real OS wake behaviour. */
class DirectScheduleTest {
    @Test fun progressCanOnlyExtendOneLiveWindowWithAHardStop() {
        for (phone in listOf(false,true)) {
            val plan=RunPlan(42,phone,true)
            var elapsed=0L
            assertTrue(plan.begin(42,plan.request(10)))
            val window=plan.open({elapsed},{true})
            window.externalPower(!phone)
            val maximum=if (phone) 165000L else 150000L
            while (elapsed<maximum) {
                assertTrue(window.allowed())
                window.confirmed(true)
                assertTrue(window.remainingMs()<=maximum-elapsed)
                elapsed+=5000L
            }
            assertFalse(window.allowed())
            window.confirmed(true)
            assertEquals(0L,window.remainingMs())
            assertTrue(plan.finish("EXPIRED"))
            assertTrue(plan.begin(42,plan.request(1)))
            val replacement=plan.open({elapsed},{true})
            assertEquals(if (phone) 44000L else 35000L,replacement.remainingMs())
            assertFalse(window.allowed())
        }
    }

    @Test fun noProgressOrNoPowerCannotKeepAStreamOpen() {
        for (mode in listOf("stall","expired","empty","battery","disconnect","revoked")) {
            val plan=RunPlan(12,false,true)
            var time=0L
            var live=true
            assertTrue(plan.begin(12,plan.request(1)))
            val w=plan.open({time},{live})
            w.externalPower(mode!="battery")
            time=if (mode=="expired") 35000L else 33000L
            w.confirmed(mode!="empty")
            time=35000L
            if (mode=="revoked") live=false
            if (mode=="disconnect") w.externalPower(false)
            if (mode=="stall") {
                assertEquals(10000L,w.remainingMs())
                time=45000L
            }
            assertFalse(w.allowed())
            w.confirmed(true)
            assertFalse(w.allowed())
        }
    }
    @Test fun nearbyRequiresPendingWorkAndDoesNotRaceTheScheduledJob() {
        for (phone in listOf(true,false)) {
            val plan=RunPlan(42,phone,true)
            assertEquals(0,plan.nearby(1000,200000))
            if (!phone) assertEquals(0,plan.request(0))
            val first=plan.request(1)
            assertEquals(0,plan.nearby(-1,200000))
            assertEquals(0,plan.nearby(1000,96000))
            assertTrue(plan.waiting(42,first))
            assertEquals(first,plan.nearby(1000,96001))
            assertTrue(plan.isNearby())
            assertFalse(plan.begin(42,first))
            assertEquals(0,plan.nearby(1100,200000))
            assertTrue(plan.finish("LOST"))
            assertFalse(plan.isNearby())
            val second=plan.request(1)
            assertEquals(0,plan.nearby(900999,1200000))
            assertEquals(0,plan.nearby(999,1200000))
            assertEquals(second,plan.nearby(901000,1200000))
            assertFalse(plan.finish("PIN_REJECTED"))
            assertFalse(plan.isNearby())
            assertEquals(0,plan.nearby(2000000,2500000))
        }
    }

    @Test fun nearbyCannotStartManualOrClosedSessions() {
        for (manual in listOf(true,false)) {
            val plan=RunPlan(111,true,!manual)
            plan.request(0)
            if (!manual) plan.close()
            assertEquals(0,plan.nearby(1,600000))
            assertFalse(plan.isNearby())
        }
    }

    @Test fun progressDoesNotPrintPreviousResultOrTime() {
        assertEquals("Status(redacted)", RunPlan.Status("READY", 1000L, "previous").toString())
    }

    @Test fun naturalWakeCompetesForOneExistingSlotAndNeverRevivesIt() {
        for (phone in listOf(true,false)) for (lag in listOf(0L,30000L)) {
            val plan=RunPlan(42,phone,true)
            val pending=if (phone) 0L else 1L
            val due=5000L
            assertEquals(0,plan.opportunity(due,due))
            val round=plan.request(pending)
            assertEquals(0,plan.opportunity(due-1,due))
            assertEquals(0,plan.opportunity(due+30001,due))
            assertEquals(round,plan.opportunity(due+lag,due))
            assertFalse(plan.begin(41,round))
            assertTrue(plan.begin(42,round))
            assertEquals(0,plan.opportunity(due+lag,due))
            assertFalse(plan.begin(42,round))
            assertTrue(plan.offerJob(false))
            assertTrue(plan.attachJob(42,round,false))
            assertFalse(plan.attachJob(42,round,false))
            assertTrue(plan.finish("EXPIRED"))
            assertEquals(round+1,plan.request(pending))
            assertFalse(plan.begin(42,round))
            assertTrue(plan.begin(42,round+1))
            assertEquals(0,plan.opportunity(due,due))
            plan.close()
            assertEquals(0,plan.opportunity(due,due))
            val manual=RunPlan(43,phone,false)
            assertEquals(1,manual.request(pending))
            assertEquals(0,manual.opportunity(due,due))
        }
    }

    @Test fun plannedRetriesDifferFromNormalReceptionAndStoppedSessions() {
        for (result in listOf("LOST_TLS","LOST","TIMEOUT_MTU","TIMEOUT_DISCOVER","TIMEOUT_SCAN",
            "READ_ERROR","WRITE_ERROR","JOB_DEFERRED","EXPIRED","LOW_POWER","POWER_UNKNOWN","COOLDOWN","BT_PAUSED")) {
            val retry=RunPlan.Status("SCHEDULED",1000,result)
            assertTrue(retry.retryPlanned())
            assertEquals(RunPlan.Status.WindowKind.RETRY,retry.windowKind())
        }
        for (result in listOf(null,"EMPTY","EVENT_RECEIVED","EVENT_DUPLICATE","EVENT_ACK")) {
            val regular=RunPlan.Status("SCHEDULED",1000,result)
            assertFalse(regular.retryPlanned())
            assertEquals(RunPlan.Status.WindowKind.REGULAR,regular.windowKind())
        }
        for (result in listOf("OFF","BLOCKED","PIN_REJECTED","TLS_REJECTED","STOP_UNCONFIRMED")) {
            val stopped=RunPlan.Status(result)
            assertFalse(stopped.retryPlanned())
            assertThrows(IllegalStateException::class.java) { stopped.windowKind() }
        }
    }

    @Test fun quietReceptionAndMissingPhoneHaveDifferentOutcomes() {
        val receive=RunPlan(42,true,true)
        assertEquals(1,receive.request(0))
        assertTrue(receive.begin(42,1))
        assertTrue(receive.finish("TIMEOUT_READY"))
        assertEquals(2,receive.request(0))
        val scheduled=receive.scheduledStatus(1000)
        assertFalse(scheduled.retryPlanned())
        assertEquals(RunPlan.Status.WindowKind.RECEIVE,scheduled.windowKind())
        assertTrue(receive.begin(42,2))
        assertTrue(receive.finish("LOST_TLS"))
        assertEquals(3,receive.request(0))
        assertTrue(receive.scheduledStatus(2000).retryPlanned())
    }

    @Test fun radioProgressDoesNotClaimSuccessOrDisplayArbitraryValues() {
        assertEquals("Готовим приём",RunPlan.Status.progress(true,"REGISTER"))
        assertEquals("Готовим отправку",RunPlan.Status.progress(false,"unknown"))
        assertEquals("Ждём часы",RunPlan.Status.progress(true,"READY"))
        assertEquals("Ищем телефон",RunPlan.Status.progress(false,"SCAN"))
        for (stage in listOf("CONNECT","MTU","DISCOVER"))
            assertEquals("Подключаемся",RunPlan.Status.progress(false,stage))
        assertEquals("Повторяем подключение",RunPlan.Status.progress(false,"WAIT_CONNECT"))
        for (phone in listOf(true,false))
            assertEquals("Проверка и обмен…",RunPlan.Status.progress(phone,"TLS"))
        for (stage in listOf("EVENT_RECEIVED","EVENT_DUPLICATE"))
            assertEquals("Отправляем ответ",RunPlan.Status.progress(true,stage))
    }

    @Test fun watchListenerAndJobCanClaimOnlyOneWindow() {
        assertFalse(RunPlan(1,false,true).directListener(36))
        assertTrue(RunPlan(1,true,true).directListener(36))
        assertFalse(RunPlan(1,false,false).directListener(37))
        for (first in listOf("JOB","LISTENER","ALARM")) {
            val watch = RunPlan(42,false,true)
            assertTrue(watch.directListener(37))
            assertEquals(0,watch.request(0))
            val round=watch.request(11)
            assertFalse(watch.begin(41,round))
            val signals=listOf(first,"JOB","LISTENER","ALARM")
            assertEquals(listOf(first),signals.filter { watch.begin(42,round) })
            assertTrue(watch.finish("EVENT_ACK"))
            assertFalse(watch.begin(42,round))
            assertEquals(0,watch.request(0))
        }
    }

    @Test fun manualWindowDoesNotClaimSecondRoundOrAcceptAlarm() {
        for (phone in listOf(true,false)) {
            val session=RunPlan(7,phone,false)
            assertFalse(session.directListener(37))
            if (!phone) assertEquals(0,session.request(0))
            val round=session.request(1)
            assertEquals(1,round)
            assertTrue(session.begin(7,round))
            assertFalse(session.begin(7,round))
            assertFalse(session.finish("TIMEOUT_MTU"))
            assertEquals(0,session.request(1))
        }
    }

    @Test fun interruptedJobOrMissingRadioKeepsOnlyAutomaticSessions() {
        for (phone in listOf(false,true)) for (reason in listOf("JOB_DEFERRED","BT_PAUSED")) {
            val auto = RunPlan(7,phone,true)
            assertTrue(auto.begin(7,auto.request(3)))
            assertTrue(auto.finish(reason))
            assertFalse(auto.running(7,1))
            assertFalse(auto.finish(reason))
            assertEquals(2,auto.request(3))
            assertEquals(reason,auto.scheduledStatus(3600000).previous())
            assertFalse(auto.begin(7,1))
            assertTrue(auto.begin(7,2))
            assertFalse(auto.finish("NO_BT"))
            assertFalse(auto.canSchedule())
            val manual = RunPlan(8,phone,false)
            assertTrue(manual.begin(8,manual.request(3)))
            assertFalse(manual.finish(reason))
            assertEquals(0,manual.request(3))
        }
    }

    @Test fun restoredProcessCannotUseOldJobsOrRetryTrustFailures() {
        for (reason in listOf("BLOCKED","NO_TRUST","PIN_REJECTED","TLS_REJECTED","KEY_ERROR","HANDSHAKE_FAILED")) {
            val restored = RunPlan(99,false,true)
            assertEquals(0,restored.request(0))
            assertEquals(1,restored.request(1))
            assertFalse(restored.begin(98,1))
            assertTrue(restored.begin(99,1))
            assertFalse(restored.finish(reason))
            assertEquals(0,restored.request(3))
        }
    }

    @Test fun sevenDaysOfIrregularInsertsAndMissedOpportunities() {
        val phone = RunPlan(1,true,true)
        val watch = RunPlan(2,false,true)
        var pending = 0L
        var sent = 0L
        var created = 0L
        var attempts = 0
        var empty = 0
        var wall = 10_000L
        repeat(7*48) { n ->
            val slot = SyncSchedule.next(wall,false)
            val phoneRound = phone.request(0)
            assertEquals(n+1,phoneRound)
            assertTrue(phone.begin(1,phoneRound))
            val createdNow = if (n%5==1 && n<320) 29L else 0L
            pending += createdNow
            created += createdNow
            val round = watch.request(pending)
            if (pending==0L) {
                assertEquals(0,round)
                assertTrue(phone.finish("TIMEOUT_READY"))
                empty++
            } else {
                attempts++
                assertEquals(attempts,round)
                repeat(40) { assertEquals(0,watch.request(pending)) }
                assertEquals(slot,watch.scheduledStatus(slot).slot())
                assertFalse(watch.begin(2,round-1))
                assertTrue(watch.begin(2,round))
                val late = if (n%11==1) 60_000L else 50L
                val due = slot+3000
                val ready = SyncSchedule.eligible(due+late,due+late,due,due,true)
                when {
                    !ready -> {
                        assertTrue(watch.finish("EXPIRED"))
                        assertTrue(phone.finish("TIMEOUT_READY"))
                    }
                    n%7==1 -> {
                        assertTrue(watch.finish("TIMEOUT_SCAN"))
                        assertTrue(phone.finish("TIMEOUT_READY"))
                    }
                    else -> {
                        val batch = minOf(pending,24L)
                        pending -= batch
                        sent += batch
                        assertTrue(phone.finish("EVENT_RECEIVED"))
                        assertTrue(watch.finish("EVENT_ACK"))
                    }
                }
            }
            assertEquals(created,sent+pending)
            wall = slot+65_000
        }
        assertTrue(empty>0 && attempts>0)
        assertEquals(0L,pending)
        assertEquals(1856L,sent)
    }

    @Test fun outcomeIsLocalToOneExplicitSession() {
        val old = RunPlan(30,false,true)
        assertEquals(1,old.request(1))
        assertTrue(old.begin(30,1))
        assertTrue(old.finish("LOW_POWER"))
        assertEquals(2,old.request(1))
        assertEquals("LOW_POWER",old.scheduledStatus(3600000).previous())
        old.close()
        val fresh = RunPlan(31,false,true)
        assertEquals(1,fresh.request(1))
        assertNull(fresh.scheduledStatus(3600000).previous())
        assertFalse(fresh.begin(30,1))
        assertTrue(fresh.begin(31,1))
        assertFalse(fresh.finish("PIN_REJECTED"))
        assertFalse(fresh.canSchedule())
    }
}
