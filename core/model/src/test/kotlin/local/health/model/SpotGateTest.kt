package local.health.model

import org.junit.Assert.*
import org.junit.Test

class SpotGateTest {
    private val gate = SpotGate(1000)
    private fun feed(ms: Long, accuracy: String = "ACCURACY_MEDIUM", bpm: Double = 74.0, now: Long = ms) =
        gate.accept(ms,now,bpm,accuracy)

    @Test fun onlyOneResultAfterThreeDistinctReliablePoints() {
        assertFalse(feed(2000))
        assertFalse(feed(3000))
        assertTrue(feed(4000,"ACCURACY_HIGH"))
        assertFalse(feed(5000))
    }

    @Test fun timestampsCannotBeReused() {
        assertFalse(feed(999,now=2000))
        assertFalse(feed(1000))
        assertFalse(feed(2500,now=2000))
        assertFalse(feed(2000))
        assertFalse(feed(2000))
        assertFalse(feed(1900,now=2500))
        assertEquals(1,gate.consecutive)
        assertFalse(feed(3000,now=8000))
        assertEquals(0,gate.consecutive)
    }

    @Test fun invalidContactOrQualityRestartsTheRun() {
        var time = 1500L
        for (status in listOf("NO_CONTACT","UNRELIABLE","UNKNOWN","ACCURACY_LOW")) {
            assertFalse(feed(time++))
            assertFalse(feed(time++,status))
            assertEquals(0,gate.consecutive)
        }
        assertFalse(feed(time++,bpm=Double.NaN))
        assertFalse(feed(time++,bpm=0.0))
        assertFalse(feed(time++))
        gate.lostSignal()
        assertFalse(feed(time++))
        assertFalse(feed(time+5000))
        assertEquals(1,gate.consecutive)
    }

    @Test fun cancellationAndDeadlineAreTerminal() {
        assertFalse(feed(29000))
        assertFalse(feed(30000))
        assertFalse(feed(31000))
        assertFalse(feed(30500))
        val cancelled = SpotGate(0)
        cancelled.close()
        repeat(5) { assertFalse(cancelled.accept(1L+it,1L+it,80.0,"ACCURACY_HIGH")) }
    }
}
