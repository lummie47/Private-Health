package local.health.model

import org.junit.Assert.*
import org.junit.Test

class FacePulseTest {
    private val t=1_720_000_000_000L
    private val s=Sample("0".repeat(64),Metric.HR,68.0,Quality.VALID,t,t,t,3,2000,2000,"ACCURACY_HIGH")
    @Test fun noReadingOnBootChangeFutureOrClockJump() {
        assertNull(s.faceExpiry(t,2000,4))
        assertNull(s.faceExpiry(t-1,2000,3))
        assertNull(s.faceExpiry(t,1999,3))
        assertNull(s.faceExpiry(t+120000,2000,3))
        assertNull(s.copy(receivedMs=t+100).faceExpiry(t,2000,3))
    }
    @Test fun goodSpotAndPassiveExpireEvenWithoutNewData() {
        for (method in Acquisition.entries) {
            val row=s.copy(acquisition=method)
            assertEquals(t+FACE_TTL_MS-1,row.faceExpiry(t,2000,3))
            assertEquals(t+FACE_TTL_MS-51,row.faceExpiry(t,2050,3))
            assertNull(row.faceExpiry(t+FACE_TTL_MS,2000+FACE_TTL_MS,3))
        }
    }
    @Test fun rejectUnreliableAndWrongMetric() {
        assertNull(s.copy(quality=Quality.NO_CONTACT).faceExpiry(t,2000,3))
        assertNull(s.copy(metric=Metric.STEPS).faceExpiry(t,2000,3))
    }
}
