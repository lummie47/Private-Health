package local.health.model

import org.junit.Assert.*
import org.junit.Test

class MeasurementCutoffTest {
    private val cutoff=MeasurementCutoff(3,2000)
    private val sample=Sample("0".repeat(64),Metric.HR,68.0,Quality.VALID,5000,5000,9000,3,2000,2000,"ACCURACY_HIGH")

    @Test fun delayedSamplesAndEarlierBootCannotReappear() {
        assertFalse(cutoff.accepts(sample))
        assertFalse(cutoff.accepts(sample.copy(elapsedStart=1500,elapsedEnd=1500)))
        assertFalse(cutoff.accepts(sample.copy(boot=2,elapsedEnd=5000)))
        assertFalse(cutoff.accepts(sample.copy(acquisition=Acquisition.SPOT)))
    }

    @Test fun newerSampleAndNextBootSurviveWallClockChanges() {
        assertTrue(cutoff.accepts(sample.copy(startMs=200,endMs=200,elapsedStart=2001,elapsedEnd=2001)))
        assertTrue(cutoff.accepts(sample.copy(boot=4,elapsedStart=1,elapsedEnd=1)))
        assertTrue(cutoff.accepts(sample.copy(metric=Metric.STEPS_DAILY,elapsedStart=1,elapsedEnd=2001,
            quality=Quality.UNKNOWN,accuracy="UNSPECIFIED")))
    }
}
