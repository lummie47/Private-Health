package local.health.storage

import local.health.model.*
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.json.JSONObject
import java.io.Writer
import java.time.LocalDate

data class Revision<T>(val value: T, val seq: Long, val canUndo: Boolean) {
    override fun toString() = "Revision(redacted)"
}

private fun JournalEntry.json() = JSONObject().apply {
    put("date", date.toString())
    put("answers", JSONObject().also { obj -> answers.forEach { (k,n) -> obj.put(k.name,n) } })
    put("tags", tags)
    put("note", note)
}

internal fun decode(date: LocalDate, body: String): JournalEntry {
    val obj = JSONObject(body)
    check(obj.getString("date") == date.toString())
    val answers = obj.getJSONObject("answers")
    return JournalEntry(date, answers.keys().asSequence().associate {
        JournalField.valueOf(it) to answers.getInt(it)
    }, obj.getString("tags"), obj.getString("note"))
}

class Notebook internal constructor(private val db: SQLiteDatabase) {
    private val latest = """SELECT n.item,n.day,n.body,n.seq,g.versions,n.created FROM notebook n JOIN
        (SELECT MAX(seq) AS current_seq,COUNT(*) AS versions FROM notebook
         WHERE kind=? AND item BETWEEN ? AND ? GROUP BY item) g ON n.seq=g.current_seq"""

    fun events(): List<Revision<LifeEvent>> =
        db.rawQuery("$latest ORDER BY n.day DESC,n.seq DESC",arrayOf("event","","~")).use { c ->
            buildList {
                while (c.moveToNext()) add(Revision(LifeEvent(c.getString(0), LocalDate.parse(c.getString(1)),
                    c.getString(2)),c.getLong(3),c.getInt(4)>1))
            }
        }

    fun journal(first: LocalDate, last: LocalDate): List<Revision<JournalEntry>> =
        db.rawQuery(latest,arrayOf("journal",first.toString(),last.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(Revision(decode(LocalDate.parse(c.getString(1)),c.getString(2)),
                    c.getLong(3),c.getInt(4)>1))
            }
        }

    fun recent(): List<LocalDate> = db.rawQuery(
        "SELECT DISTINCT item FROM notebook WHERE kind='journal' ORDER BY item DESC LIMIT 14",
        emptyArray<String>()).use { c ->
        buildList { while (c.moveToNext()) add(LocalDate.parse(c.getString(0))) }
    }

    fun save(entry: JournalEntry, expected: Long?) {
        require(!entry.empty && entry.date <= LocalDate.now())
        change("journal",entry.date.toString(),expected,entry.date,entry.json().toString())
    }

    fun save(event: LifeEvent, expected: Long?) {
        require(java.util.UUID.fromString(event.id).toString() == event.id)
        change("event",event.id,expected,event.date,event.title)
    }

    fun remove(entry: Revision<JournalEntry>, undo: Boolean) =
        change("journal",entry.value.date.toString(),entry.seq,undo=undo)

    fun removeEvent(event: Revision<LifeEvent>, undo: Boolean) =
        change("event",event.value.id,event.seq,undo=undo)

    private fun change(kind: String, item: String, expected: Long?, day: LocalDate? = null,
                       body: String? = null, undo: Boolean = false) {
        db.beginTransaction()
        try {
            db.rawQuery("SELECT MAX(seq),COUNT(*) FROM notebook WHERE kind=? AND item=?",arrayOf(kind,item)).use {
                check(it.moveToFirst())
                check((if (it.isNull(0)) null else it.getLong(0)) == expected)
                if (undo) check(it.getInt(1)>1)
            }
            when {
                day != null -> db.execSQL("INSERT INTO notebook(kind,item,day,body,created) VALUES(?,?,?,?,?)",
                    arrayOf<Any>(kind,item,day.toString(),requireNotNull(body),System.currentTimeMillis()))
                undo -> db.execSQL("DELETE FROM notebook WHERE seq=?",arrayOf(requireNotNull(expected)))
                else -> db.execSQL("DELETE FROM notebook WHERE kind=? AND item=?",arrayOf(kind,item))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun export(out: Writer): Int {
        var count = 0
        out.write("""{"version":1,"rating":[1,5],"no":0,"yes":1,"entries":[""")
        db.rawQuery("$latest ORDER BY n.day",arrayOf("journal","","~")).use { c ->
            while (c.moveToNext()) {
                if (count++ > 0) out.write(",")
                val obj = decode(LocalDate.parse(c.getString(1)),c.getString(2)).json()
                out.write(obj.put("savedUtc",java.time.Instant.ofEpochMilli(c.getLong(5)).toString()).toString())
            }
        }
        out.write("]}")
        return count
    }
}
