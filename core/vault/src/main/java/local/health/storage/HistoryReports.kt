package local.health.storage

import java.io.Writer
import local.health.protocol.Exchange
import net.zetetic.database.sqlcipher.SQLiteDatabase

/** Only formats the supplied database. File access is handled by the local document picker. */
internal class HistoryReports(private val db: SQLiteDatabase) {
    fun exportEdits(out: Writer): Int {
        var count = 0
        out.write("record_id,start_utc,end_utc,state,created_utc,timezone,undone_utc,author,batch_id\r\n")
        db.rawQuery("SELECT id,start,end,state,created,zone,undone,COALESCE(batch,id) FROM manual_sleep ORDER BY seq", emptyArray<String>()).use { c ->
            while (c.moveToNext()) {
                fun iso(i: Int) = if (c.isNull(i)) "" else java.time.Instant.ofEpochMilli(c.getLong(i)).toString()
                out.write(listOf(c.getString(0), iso(1), iso(2), c.getString(3), iso(4), c.getString(5),
                    iso(6), "user",c.getString(7)).joinToString(",") + "\r\n")
                count++
            }
        }
        out.flush()
        return count
    }

    fun exportCsv(out: Writer): Int {
        var count = 0
        out.write(Exchange.header + "\r\n")
        db.rawQuery("SELECT row_data FROM observations ORDER BY measured,id", emptyArray<String>()).use { c ->
            while (c.moveToNext()) {
                out.write(c.getString(0))
                out.write("\r\n")
                count++
            }
        }
        out.flush()
        return count
    }
}
