package local.health.protocol

import local.health.model.*
import org.junit.Assert.*
import org.junit.Test

class SyncBatchTest {
    @Test fun existingMarksAndCancellationsStillRoundTrip() {
        assertEquals(listOf("BEDTIME","READING","AWAKE","UP","NAP"),MarkKind.editable.map { it.name })
        for (suffix in listOf("","2000")) {
            val line="M1,00000000-0000-4000-8000-000000000001,CARE,1000,UTC,$suffix"
            assertEquals(line,SyncItem.decode(line).encode())
        }
    }

    @Test fun dailyMetricsRoundTripWithTheirUnits() {
        for (metric in Metric.entries.filter { it.activityTotal }) {
            val total=row(1).copy(metric=metric,value=12.25,quality=Quality.UNKNOWN,accuracy="UNSPECIFIED")
            val encoded=Exchange.encode(total)
            assertEquals(total,Exchange.decode(encoded))
            assertThrows(IllegalArgumentException::class.java) {
                Exchange.decode(encoded.replace(",${metric.unit},",",bpm,"))
            }
            assertThrows(IllegalArgumentException::class.java) { total.copy(value=-0.1) }
            assertThrows(IllegalArgumentException::class.java) { total.copy(quality=Quality.VALID) }
            assertThrows(IllegalArgumentException::class.java) {
                Exchange.decode(Exchange.encode(total.copy(metric=Metric.STEPS_DAILY)))
            }
        }
    }

    private fun row(n: Int) = Sample(observationId("fixture",1,Metric.HR,n.toLong(),n.toLong()),
        Metric.HR,72.0,Quality.VALID,1000L+n,1000L+n,2000,1,n.toLong(),n.toLong(),"ACCURACY_HIGH")
    private val batch=SyncBatch.of(1,(1..8).map(::row))

    @Test fun directBatchKeepsOldBytesAndRejectsMismatchedVersions() {
        val entries=(1..33).map { SyncItem.Reading(row(it)) }
        for (size in 1..32) {
            val rows=entries.take(size)
            val packet=SyncBatch.direct(11,rows)
            val bytes=packet.bytes()
            assertEquals(rows,SyncBatch.readDirect(bytes).rows)
            assertEquals(10L+size,packet.last)
            if (size<=8) assertArrayEquals(SyncBatch.fromItems(11,rows).bytes(),bytes)
            else assertThrows(IllegalArgumentException::class.java) { SyncBatch.read(bytes) }
            assertThrows(IllegalArgumentException::class.java) {
                SyncBatch.readDirect(bytes.clone().apply { this[3]=if (size<=8) 4 else 1 })
            }
        }
        assertThrows(IllegalArgumentException::class.java) { SyncBatch.direct(1,entries) }
        val mixed=listOf(mark)+entries.take(30)+mark.copy(cancelled=mark.at+1)
        val raw=SyncBatch.direct(1,mixed).bytes()
        assertEquals(mixed,SyncBatch.readDirect(raw).rows)
        assertThrows(IllegalArgumentException::class.java) { SyncBatch.direct(1,mixed.reversed()) }
    }

    private val mark = SyncItem.Mark("11111111-2222-4333-8444-555555555555",
        MarkKind.AWAKE, 1700000000000L, "Europe/Moscow")

    @Test fun marksAndCancellationsAreVersioned() {
        val entries = listOf(mark, SyncItem.Reading(row(2)), mark.copy(cancelled = mark.at+1))
        val mixed = SyncBatch.fromItems(9, entries)
        assertEquals(1, batch.bytes()[3].toInt())
        assertEquals(2, mixed.bytes()[3].toInt())
        assertEquals(entries, SyncBatch.read(mixed.bytes()).rows)
        assertTrue(mixed.isNew(8, null))
        assertFalse(mixed.isNew(11, mixed.fingerprint()))
        assertThrows(IllegalArgumentException::class.java) {
            SyncBatch.read(mixed.bytes().apply { this[3] = 1 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncBatch.read(batch.bytes().apply { this[3] = 2 })
        }
    }

    @Test fun neverCoerceAnInvalidMark() {
        for (invalid in listOf(mark.encode()+"extra",mark.encode().replace("AWAKE", "NOTE"),
                mark.encode().replace("Europe/Moscow","bad-zone"),mark.encode().replace("M1,", "M2,"),
                mark.encode().replace(",1700", ",01700"),mark.encode().replace("1111","X"))) {
            assertThrows(IllegalArgumentException::class.java) { SyncItem.decode(invalid) }
        }
        val undo = mark.copy(cancelled = mark.at+1)
        for (entries in listOf(listOf(undo,mark), listOf(mark,mark), listOf(mark,undo.copy(at=1)))) {
            assertThrows(IllegalArgumentException::class.java) { SyncBatch.fromItems(1,entries) }
        }
    }

    @Test fun packetAndRetry() {
        val decoded=SyncBatch.read(batch.bytes())
        assertEquals(batch.rows,decoded.rows)
        assertEquals(8L,decoded.last)
        assertTrue(decoded.isNew(0,null))
        assertFalse(decoded.isNew(8,batch.fingerprint()))
        assertThrows(IllegalArgumentException::class.java) { decoded.isNew(8,"other") }
        assertThrows(IllegalArgumentException::class.java) { decoded.isNew(9,null) }
        assertThrows(IllegalArgumentException::class.java) { SyncBatch.fromItems(10,batch.rows).isNew(8,null) }
        assertTrue(SyncBatch.fromItems(9,batch.rows).isNew(8,null))
    }

    @Test fun fixedChallengeAndPacket() {
        val a=ByteArray(16)
        assertArrayEquals(batch.receipt(a),SyncBatch.read(batch.bytes()).receipt(a))
        assertFalse(batch.receipt(a).contentEquals(batch.receipt(ByteArray(16) { 1 })))
        assertFalse(batch.receipt(a).contentEquals(SyncBatch.fromItems(2,batch.rows).receipt(a)))
        assertThrows(IllegalArgumentException::class.java) { batch.receipt(ByteArray(0)) }
    }

    @Test fun strictSchema() {
        val bytes=batch.bytes()
        for (invalid in listOf(bytes.copyOf(bytes.size-1),bytes+0.toByte(),bytes.copyOf(12),
                bytes.clone().apply { this[0]=0 },bytes.clone().apply { this[12]=9 },
                bytes.clone().apply { this[13]=127 },bytes.clone().apply { this[15]=0 })) {
            assertThrows(IllegalArgumentException::class.java) { SyncBatch.read(invalid) }
        }
        for (rows in listOf(emptyList(),listOf(row(1),row(1)),(1..9).map(::row))) {
            assertThrows(IllegalArgumentException::class.java) { SyncBatch.of(1,rows) }
        }
        assertThrows(ArithmeticException::class.java) { SyncBatch.fromItems(Long.MAX_VALUE,batch.rows) }
    }

    @Test fun radioOnlyForEligibleChanges() {
        fun decide(n:Long=3,age:Long=0,trust:Boolean=true,pct:Int=85,plug:Boolean=false,
                   since:Long?=null,event:Opportunity=Opportunity.INSERT)=
            EventPolicy.decide(n,age,event,trust,pct,plug,since)
        assertEquals(Decision.EMPTY,decide(0,plug=true))
        assertEquals(Decision.NO_TRUST,decide(trust=false))
        for (pct in listOf(0,10,20)) assertEquals(Decision.LOW_POWER,decide(pct=pct))
        assertEquals(Decision.BATCHING,decide(2))
        assertEquals(Decision.SEND,decide(1,age=900000))
        assertEquals(Decision.SEND,decide(pct=21))
        assertEquals(Decision.SEND,decide(1,plug=true,event=Opportunity.POWER))
        assertEquals(Decision.SEND,decide(1,event=Opportunity.READY))
        for (elapsed in listOf(-1L,0L,899999L)) assertEquals(Decision.COOLDOWN,decide(since=elapsed))
        assertEquals(Decision.SEND,decide(since=900000))
        assertEquals(Decision.COOLDOWN,decide(plug=true,since=59999))
        assertEquals(Decision.SEND,decide(plug=true,since=60000))
    }

    @Test fun batteryThresholdDoesNotOverrideTrustOrEmptyQueue() {
        for (pct in (-3..103).toList()+listOf(Int.MIN_VALUE,Int.MAX_VALUE)) for (charging in listOf(true,false)) {
            fun check(pending: Long, trusted: Boolean) =
                EventPolicy.decide(pending,0,Opportunity.READY,trusted,pct,charging,null)
            assertEquals(Decision.EMPTY,check(0,true))
            assertEquals(Decision.NO_TRUST,check(1,false))
            assertEquals(when {
                pct<0 || pct>100 -> Decision.POWER_UNKNOWN
                pct<=20 -> Decision.LOW_POWER
                else -> Decision.SEND
            },check(1,true))
        }
    }
}
