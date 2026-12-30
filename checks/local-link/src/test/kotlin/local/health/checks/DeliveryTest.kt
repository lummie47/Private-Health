package local.health.checks

import java.io.IOException
import java.sql.SQLException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeliveryTest {
    @get:Rule val folder=TemporaryFolder()
    private val dir get()=folder.root.toPath()
    private val watch=Binding(PairTrialTest.wrist).apply { confirm(PairTrialTest.handset.certificate) }
    private val phone=Binding(PairTrialTest.handset).apply { confirm(PairTrialTest.wrist.certificate) }
    private val pair=TrialPair(watch,phone)
    private val now=1_710_000_000_000L
    private fun signal(minute: Long=0, charge: Boolean=false) =
        Signal(minute*60_000, now+minute*60_000, battery=70, charging=charge)

    @Test fun noSessionForEmptyQueueOfflineLowBatteryOrNight() {
        DeliveryTrial(pair,dir).use { t ->
            assertEquals(Status.EMPTY,t.event(signal()))
            t.watch.enqueue(1..5,now)
            assertEquals(Status.OFFLINE,t.event(Signal(0,now,available=false,battery=80)))
            assertEquals(Status.DEFERRED,t.event(Signal(0,now,battery=80,profile=Profile.NIGHT)))
            assertEquals(Status.DEFERRED,t.event(Signal(0,now,battery=20)))
            assertEquals(Status.DEFERRED,t.event(Signal(0,now)))
            assertEquals(Status.DEFERRED,t.event(Signal(0,now,battery=10,manual=true)))
            assertEquals(0,t.sessions)
            assertEquals(5L,t.watch.pending)
            assertEquals(100L,t.watch.oldestAge(now+100))
            assertNull(t.watch.oldestAge(now-2))
            assertEquals(Status.CAUGHT_UP,t.event(signal(2,true)))
            assertEquals(1,t.sessions)
            assertNull(t.watch.oldestAge(now+120000))
        }
    }

    @Test fun boundedWorkThenChargingCatchUpWithMinimumMtu() {
        DeliveryTrial(pair,dir,23,517).use { t ->
            t.watch.enqueue(1..81,now)
            t.watch.enqueue(1..20,now)
            assertEquals(Status.MORE,t.event(signal()))
            assertEquals(41L,t.watch.pending)
            assertEquals(40L,t.phone.count)
            assertEquals(Status.DEFERRED,t.event(signal(14)))
            assertEquals(Status.MORE,t.event(signal(15)))
            assertEquals(Status.CAUGHT_UP,t.event(signal(16,true)))
            assertEquals(81L,t.phone.count)
            assertEquals(81L,t.watch.count)
            assertEquals(5L,t.watch.confirmed)
            assertEquals(0L,t.watch.pending)
        }
    }

    @Test fun restartAtEveryBoundaryPreservesUnconfirmedRowsAndBatchIdentity() {
        for (phase in Phase.entries) {
            val location=folder.newFolder().toPath()
            val original=DeliveryTrial(pair,location).use { t ->
                t.watch.enqueue(0..5,now)
                val result=t.event(signal()) { if (it==phase) throw IOException() }
                assertEquals(Status.INTERRUPTED,result)
                assertEquals(6L,t.watch.pending)
                assertEquals(0L,t.watch.confirmed)
                checkNotNull(t.watch.reserve(now))
            }
            DeliveryTrial(pair,location).use { t ->
                val committed=phase==Phase.AFTER_COMMIT || phase==Phase.BEFORE_MARK
                assertEquals(if (committed) 6L else 0L,t.phone.count)
                assertEquals(if (committed) 1L else 0L,t.phone.confirmed)
                assertEquals(original.id,t.watch.reserve(now+1)?.id)
                t.watch.enqueue(6..8,now+1)
                assertEquals(Status.CAUGHT_UP,t.event(signal(1)))
                assertEquals(9L,t.phone.count)
                assertEquals(9L,t.watch.count)
                assertEquals(2L,t.phone.confirmed)
                assertEquals(2L,t.watch.confirmed)
            }
        }
    }

    @Test fun failureOnSecondBatchResumesAtGapAfterBackoff() {
        DeliveryTrial(pair,dir).use { t ->
            t.watch.enqueue(1..40,now)
            var commits=0
            assertEquals(Status.INTERRUPTED,t.event(signal()) {
                if (it==Phase.BEFORE_COMMIT && ++commits==2) throw IOException()
            })
            assertEquals(20L,t.watch.pending)
            assertEquals(20L,t.phone.count)
            assertEquals(Status.BACKOFF,t.event(signal()))
            assertEquals(1,t.sessions)
            assertEquals(Status.CAUGHT_UP,t.event(signal(1)))
            assertEquals(40L,t.phone.count)
            assertEquals(2L,t.phone.confirmed)
        }
    }

    @Test fun actualCommitFailureDoesNotLeakAcknowledgment() {
        DeliveryTrial(pair,dir).use { t ->
            // The deferred constraint is checked by SQLite at COMMIT, after every insert succeeded.
            java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("synthetic-phone.db")).use { inspector ->
                inspector.createStatement().use { sql ->
                    sql.execute("CREATE TABLE fixture_parent(id INTEGER PRIMARY KEY)")
                    sql.execute("""CREATE TABLE fixture_child(id INTEGER REFERENCES fixture_parent(id)
                        DEFERRABLE INITIALLY DEFERRED)""")
                    sql.execute("""CREATE TRIGGER reject_commit AFTER INSERT ON batches
                        BEGIN INSERT INTO fixture_child VALUES(1); END""")
                }
            }
            t.watch.enqueue(1..10,now)
            val phases=mutableListOf<Phase>()
            assertEquals(Status.BLOCKED,t.event(signal()) { phases.add(it) })
            assertEquals(listOf(Phase.RESERVED,Phase.BEFORE_COMMIT),phases)
            assertEquals(10L,t.watch.pending)
            assertEquals(0L,t.watch.confirmed)
        }
        DeliveryTrial(pair,dir).use { t ->
            assertEquals(0L,t.phone.count)
            assertEquals(0L,t.phone.confirmed)
            assertEquals(10L,t.watch.pending)
        }
    }

    @Test fun storageFaultFailsClosedAndNoReceiptEscapes() {
        DeliveryTrial(pair,dir).use { t ->
            t.watch.enqueue(1..10,now)
            val phases=mutableListOf<Phase>()
            assertEquals(Status.BLOCKED,t.event(signal()) {
                phases.add(it)
                if (it==Phase.BEFORE_COMMIT) throw SQLException()
            })
            assertFalse(Phase.AFTER_COMMIT in phases)
            assertEquals(0L,t.phone.count)
            assertEquals(0L,t.phone.confirmed)
            assertEquals(10L,t.watch.pending)
            assertEquals(Status.BLOCKED,t.event(signal(50,true)))
        }
    }

    @Test fun thirdPartyCannotOpenDeliveryPipeOrAdoptExistingQueue() {
        val other=Binding(PairTrialTest.stranger).apply { confirm(PairTrialTest.wrist.certificate) }
        assertThrows(IllegalStateException::class.java) { TrialPair(watch,other) }
        assertThrows(IllegalStateException::class.java) { TrialPair(Binding(PairTrialTest.wrist),phone) }
        DeliveryTrial(pair,dir).use { it.watch.enqueue(1..2,now) }
        watch.revoke()
        watch.confirm(PairTrialTest.stranger.certificate)
        val replacement=TrialPair(watch,other,pair.id)
        assertThrows(IllegalStateException::class.java) { DeliveryTrial(replacement,dir) }
        assertThrows(IllegalStateException::class.java) { DeliveryTrial(pair,dir) }
    }

    @Test fun revocationEvenWithSameCertificateInvalidatesExistingAuthorization() {
        for (phase in Phase.entries) {
            val trialPair=TrialPair(watch,phone)
            DeliveryTrial(trialPair,folder.newFolder().toPath()).use { t ->
                t.watch.enqueue(1..2,now)
                assertEquals(Status.BLOCKED,t.event(signal()) {
                    if (it==phase) { phone.revoke(); phone.confirm(PairTrialTest.wrist.certificate) }
                })
                assertEquals(2L,t.watch.pending)
                assertEquals(if (phase==Phase.RESERVED || phase==Phase.BEFORE_COMMIT) 0L else 2L,t.phone.count)
                assertEquals(Status.BLOCKED,t.event(signal(3,true)))
                assertEquals(1,t.sessions)
            }
        }
    }

    @Test fun sparseWeekBacklogDrainsOnlyOnAvailableChargingEvents() {
        val records=7*24*12*2
        DeliveryTrial(pair,dir).use { t ->
            t.watch.enqueue(1..records,now)
            assertEquals(Status.OFFLINE,t.event(Signal(0,now,available=false,charging=true)))
            assertEquals(records.toLong(),t.watch.pending)
            assertEquals(7*86_400_000L,t.watch.oldestAge(now+7*86_400_000L))
            val rounds=(records+32*ROW_LIMIT-1)/(32*ROW_LIMIT)
            repeat(rounds) { i ->
                val expected=if (i+1==rounds) Status.CAUGHT_UP else Status.MORE
                assertEquals(expected,t.event(signal(7*24*60L+i,true)))
                assertEquals(records.toLong(),t.phone.count+t.watch.pending)
            }
            assertEquals(records.toLong(),t.watch.count)
            assertEquals(records.toLong(),t.phone.count)
            assertEquals(Status.EMPTY,t.event(signal(8*24*60L,true)))
            assertEquals(rounds,t.sessions)
        }
    }

    @Test fun malformedOrDuplicateRowsCannotPartiallyCommit() {
        val ch=Channel(pair.id,UUID.randomUUID(),64,true)
        val line=payload(listOf(syntheticRow(1)))
        pair.store(dir,false).use { db ->
            for (bad in listOf(line+"\nbroken".encodeToByteArray(),line+"\n".encodeToByteArray()+line,
                ByteArray(100) { 0xFF.toByte() })) {
                val packet=TrialWire.data(ch,Batch(1,UUID.randomUUID(),now,bad))
                val error=runCatching { db.receive(ch,packet) }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException || error is java.nio.charset.CharacterCodingException)
                assertEquals(0L,db.count)
                assertEquals(0L,db.confirmed)
            }
        }
    }

    @Test fun lostReceiptReplayAndConflictAreDistinct() {
        DeliveryTrial(pair,dir).use { t ->
            t.watch.enqueue(1..2,now)
            val batch=checkNotNull(t.watch.reserve(now))
            val old=Channel(pair.id,UUID.randomUUID(),64,true)
            val fresh=Channel(pair.id,UUID.randomUUID(),64,false)
            val packet=TrialWire.data(old,batch)
            val ack=t.phone.receive(old,packet)
            assertThrows(IllegalArgumentException::class.java) { t.phone.receive(fresh,packet) }
            val retry=TrialWire.data(fresh,batch)
            assertThrows(IllegalArgumentException::class.java) { t.watch.accept(fresh,retry,ack) }
            assertEquals(2L,t.watch.pending)
            val current=t.phone.receive(fresh,retry)
            t.watch.accept(fresh,retry,current)
            assertThrows(IllegalArgumentException::class.java) { t.watch.accept(fresh,retry,current) }
            assertEquals(0L,t.watch.pending)
            fun request(sequence: Long, body: ByteArray, id: UUID=UUID.randomUUID()) =
                t.phone.receive(fresh,TrialWire.data(fresh,Batch(sequence,id,now,body)))
            val altered=syntheticRow(2).copy(value=95.0)
            val conflict=payload(listOf(syntheticRow(3),altered))
            assertThrows(IllegalArgumentException::class.java) { request(1,conflict,batch.id) }
            assertThrows(IllegalArgumentException::class.java) { request(3,conflict) }
            assertThrows(IllegalArgumentException::class.java) { request(2,conflict) }
            assertEquals(2L,t.phone.count)
            assertEquals(1L,t.phone.confirmed)
            request(2,payload(listOf(syntheticRow(2),syntheticRow(3))))
            assertEquals(3L,t.phone.count)
        }
    }
}
