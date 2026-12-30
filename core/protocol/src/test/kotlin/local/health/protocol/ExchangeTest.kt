package local.health.protocol

import local.health.model.*
import org.junit.Assert.*
import org.junit.Test

class ExchangeTest {
    private val sample = Sample(observationId("synthetic", 4, Metric.HR, 70, 70),
        Metric.HR, 75.125, Quality.VALID, 1000, 1000, 1050, 4, 70, 70, "ACCURACY_HIGH")
    private val line = Exchange.encode(sample)
    @Test fun implicitStringsHideDataAndExplicitFormatsStayStable() {
        val id = "00000000-0000-0000-0000-000000000001"
        val mark = SyncItem.Mark(id, MarkKind.READING, 1000, "UTC", 2000)
        val reading = SyncItem.Reading(sample)
        val activity = SyncItem.Activity(ActivitySignal(id, 4, 1000, 1050, ActivityKind.PASSIVE))
        val plan = PassivePlan(setOf(Metric.HR), true, true, 4)
        assertEquals("Sample(redacted)", sample.toString())
        assertEquals("PassivePlan(redacted)", plan.toString())
        assertEquals("[Reading(redacted), Mark(redacted), Activity(redacted)]",
            listOf(reading, mark, activity).toString())
        assertEquals("4|1|1|HR", plan.encode())
        assertEquals(plan, PassivePlan.decode(plan.encode()))
        assertEquals("1,${sample.id},1970-01-01T00:00:01Z,1970-01-01T00:00:01Z," +
            "1970-01-01T00:00:01.050Z,HR,75.125,bpm,VALID,ACCURACY_HIGH,WearHealthServices,passive,1.1.0,4,70,70", reading.encode())
        assertEquals("M1,$id,READING,1000,UTC,2000", mark.encode())
        assertEquals("A1,$id,4,1000,1050,PASSIVE", activity.encode())
        for (item in listOf(reading, mark, activity)) assertEquals(item, SyncItem.decode(item.encode()))
    }

    private fun parse(s: String) = buildList { Exchange.read(s.reader()) { add(it) } }

    @Test fun roundTrip() {
        assertEquals(listOf(sample), parse(Exchange.header + "\r\n" + line + "\r\n"))
        val missing = sample.copy(value = null, quality = Quality.INVALID)
        assertEquals(missing, Exchange.decode(Exchange.encode(missing)))
    }
    @Test fun passiveAndSpotRemainDistinctInTheSameFile() {
        val spot = sample.copy(id = observationId("synthetic",4,Metric.HR,70,70,Acquisition.SPOT),
            acquisition = Acquisition.SPOT)
        assertNotEquals(sample.id,spot.id)
        assertTrue(line.contains(",passive,"))
        val row = Exchange.encode(spot)
        assertTrue(row.contains(",spot,"))
        assertEquals(listOf(sample,spot),parse(Exchange.header + "\r\n" + line + "\r\n" + row + "\r\n"))
        assertThrows(IllegalArgumentException::class.java) { Exchange.decode(row.replace(",spot,",",unknown,")) }
        assertThrows(IllegalArgumentException::class.java) { spot.copy(quality=Quality.LOW) }
        assertThrows(IllegalArgumentException::class.java) { spot.copy(metric=Metric.STEPS_DAILY) }
        assertThrows(IllegalArgumentException::class.java) { spot.copy(accuracy="NO_CONTACT") }
    }

    @Test fun deliveryTimeDoesNotChangeIdentity() {
        assertEquals(sample.id, sample.copy(receivedMs = 9999).id)
        assertNotEquals(sample.id, observationId("synthetic", 5, Metric.HR, 70, 70))
        assertNotEquals(sample.id, observationId("other", 4, Metric.HR, 70, 70))
    }
    @Test fun malformedInputRejected() {
        listOf(line.replace("bpm","count"), line.replace("75.125","=1+2"),
            line.replace("VALID","UNKNOWN"), line.replace("ACCURACY_HIGH","NO_CONTACT"),
            line.replace("1.1.0","9.9.9"), line + ",").forEach {
            assertThrows(IllegalArgumentException::class.java) { Exchange.decode(it) }
        }
        listOf("", "garbage\r\n", Exchange.header + "\r\n" + line, "x".repeat(513)).forEach {
            assertThrows(IllegalArgumentException::class.java) { parse(it) }
        }
    }
}
