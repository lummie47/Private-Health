package local.health.model

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class JournalTest {
    @Test fun previousAnswersSurviveEditsWithoutBecomingNewChoices() {
        val old = mapOf(JournalField.valueOf("ALCOHOL") to 0, JournalField.valueOf("CARE") to 1)
        val saved = JournalEntry(LocalDate.of(2026,1,7),old)
        assertEquals(listOf("CAFFEINE","ILLNESS","WORKOUT"),
            JournalField.editable.filterNot { it.rating }.map { it.name })
        for (key in old.keys) {
            assertThrows(IllegalArgumentException::class.java) { saved.toggle(key,1) }
        }
        val changed = saved.toggle(JournalField.REST,4)
        assertEquals(old + (JournalField.REST to 4),changed.answers)
        assertEquals(saved,changed.toggle(JournalField.REST,4))
        assertTrue(JournalEntry(saved.date).answers.isEmpty())
    }
}
