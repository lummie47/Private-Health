package local.health.analytics

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import local.health.model.*

class PeriodTest {
    private val date = LocalDate.of(2024,3,1)
    private fun day(offset: Int, n: Double = 10.0) = Day(date.plusDays(offset.toLong()),n,"synthetic","one","min")

    @Test fun shiftWrapsAtMidnight() {
        val first = java.time.LocalTime.of(23,50)
        val next = java.time.LocalTime.of(0,20)
        assertEquals(30.0,onsetShift(first,next))
        assertEquals(30.0,onsetShift(next,first))
        assertNull(onsetShift(null,next))
    }

    @Test fun unequalPeriodsCanIncludeTheEventOrSkipAnAdaptationGap() {
        val p = Periods(date,DateSpan(date.minusDays(28),date.minusDays(2)),DateSpan(date,date.plusDays(6)))
        val c = compare(listOf(day(-28,3.0),day(-2,7.0),day(-1,500.0),day(0,6.0),day(7)),p)
        assertEquals(27,c.before.expected)
        assertEquals(5.0,c.before.mean)
        assertEquals(3.0,c.before.low)
        assertEquals(7.0,c.before.high)
        assertEquals(20.0,c.percent)
        assertEquals(date,Periods.around(date,7,false).after.first)
        assertThrows(IllegalArgumentException::class.java) { p.copy(after=p.before) }
        assertThrows(IllegalArgumentException::class.java) { DateSpan(date,date.minusDays(1)) }
    }

    @Test fun matchingTakesClosestValidDaysOfEachWeekdayAndKeepsRawCoverage() {
        val c = compare(listOf(day(-14,50.0),day(-7,4.0),day(-1),day(7,2.0),day(3)),
            Periods.around(date,14),matchWeekdays=true,ratio=false)
        assertEquals(3,c.before.valid)
        assertEquals(1,c.before.used)
        assertEquals(1,c.after.used)
        assertEquals(-2.0,c.difference)
        assertNull(c.percent)
        assertNull(compare(listOf(day(-1),day(1)),Periods.around(date,7),true).difference)
    }

    @Test fun completeMovingWeeksOnly() {
        val rows = (-8..8).filter { it != 3 }.map { day(it,it+10.0) }
        val c = compare(rows,date,8)
        assertEquals(listOf(5.0,6.0),c.before.rolling.filterNotNull())
        assertTrue(c.after.rolling.all { it==null })
        assertThrows(IllegalArgumentException::class.java) { compare(listOf(day(1,Double.NaN)),date,7) }
    }

    @Test fun unknownIsNeitherNoNorZeroAndAnswersAreReversible() {
        val entry = JournalEntry(date)
        val k = JournalField.WORKOUT
        assertNull(entry.value(k))
        assertEquals(0.0,entry.toggle(k,0).value(k))
        assertEquals(100.0,entry.toggle(k,1).value(k))
        assertEquals(entry,entry.toggle(k,0).toggle(k,0))
        assertThrows(IllegalArgumentException::class.java) { entry.toggle(k,2) }
        assertThrows(IllegalArgumentException::class.java) { entry.toggle(JournalField.ENERGY,0) }
        assertFalse(entry.copy(note="private").toString().contains("private"))
    }
}
