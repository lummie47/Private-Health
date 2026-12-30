package local.health.model

import org.junit.Assert.*
import org.junit.Test

class PassivePlanTest {
    private val plan = PassivePlan(setOf(Metric.HR, Metric.STEPS_DAILY), true, true, 6)

    @Test fun noSilentExpansionOrFallback() {
        val more = plan.types + Metric.FLOORS_DAILY
        assertTrue(plan.canResume(7, more, true))
        assertEquals(plan, PassivePlan.decode(plan.encode()))
        assertFalse(plan.canResume(7, more - Metric.HR, true))
        assertFalse(plan.canResume(7, more - Metric.STEPS_DAILY + Metric.STEPS, true))
        assertFalse(plan.canResume(7, more, false))
        assertFalse(plan.copy(afterBoot = false).canResume(7, more, true))
        assertFalse(plan.canResume(6, more, true))
        assertFalse(plan.canResume(-1, more, true))
    }

    @Test fun rejectInvalidOrAmbiguousConfiguration() {
        for (text in listOf("6|2|0|HR", "6|1|0|", "6|1|1|HR,HR", "6|1|1|STEPS,STEPS_DAILY",
            "6|1|1|OTHER", "6|1|0|HR|ignore", "-1|1|1|HR")) {
            assertThrows(IllegalArgumentException::class.java) { PassivePlan.decode(text) }
        }
    }
}
