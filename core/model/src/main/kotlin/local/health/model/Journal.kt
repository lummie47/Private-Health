package local.health.model

import java.time.LocalDate

enum class JournalField(val rating: Boolean) {
    ENERGY(true), MOOD(true), STRESS(true), REST(true),
    CAFFEINE(false), ALCOHOL(false), ILLNESS(false), WORKOUT(false), CARE(false);

    // Keep retired keys readable in existing revisions and portable backups.
    companion object {
        val editable = listOf(ENERGY, MOOD, STRESS, REST, CAFFEINE, ILLNESS, WORKOUT)
    }
}

/** A missing key is unanswered. Only an explicit "no" is stored as zero. */
data class JournalEntry(
    val date: LocalDate, val answers: Map<JournalField, Int> = emptyMap(),
    val tags: String = "", val note: String = ""
) {
    init {
        require(tags.length <= 240 && note.length <= 4000)
        require(answers.all { (key,n) -> n in (if (key.rating) 1..5 else 0..1) })
    }

    val empty get() = answers.isEmpty() && tags.isBlank() && note.isBlank()

    fun toggle(key: JournalField, n: Int): JournalEntry {
        require(key in JournalField.editable)
        return copy(answers = if (answers[key] == n) answers - key else answers + (key to n))
    }

    fun value(key: JournalField): Double? = answers[key]?.let { if (key.rating) it.toDouble() else it * 100.0 }

    override fun toString() = "JournalEntry(redacted)"
}

data class LifeEvent(val id: String, val date: LocalDate, val title: String) {
    init { require(id.isNotBlank() && title.isNotBlank() && title.length <= 80) }
    override fun toString() = "LifeEvent(redacted)"
}
