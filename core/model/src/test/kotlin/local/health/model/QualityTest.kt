package local.health.model
import org.junit.Assert.*
import org.junit.Test

class QualityTest {
    @Test fun noContactAndMissingStatusAreNotValid() {
        assertEquals(Quality.NO_CONTACT, hrQuality(72.0, "NO_CONTACT"))
        assertEquals(Quality.UNKNOWN, hrQuality(72.0, "UNKNOWN"))
        assertEquals(Quality.LOW, hrQuality(72.0, "ACCURACY_LOW"))
    }
    @Test fun rejectsBrokenNumbers() {
        listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertEquals(Quality.INVALID, hrQuality(it, "ACCURACY_HIGH"))
        }
        assertEquals(Quality.VALID, hrQuality(72.0, "ACCURACY_MEDIUM"))
    }
}
