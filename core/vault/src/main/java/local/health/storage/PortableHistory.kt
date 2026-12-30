package local.health.storage

import android.database.Cursor
import local.health.model.LifeEvent
import local.health.protocol.Exchange
import local.health.protocol.MarkKind
import local.health.protocol.SyncItem
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.json.JSONArray
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Phone history only. No Keystore material, trust records, pending jobs or peer cursors. */
internal class PortableHistory(local: SQLiteDatabase, dir: File) : EncryptedSnapshot(local,dir) {
    // Identifiers in all SQL statements come from this closed list, never from the file.
    private enum class Section(val table: String, val columns: String, val types: String) {
        OBS("observations","id,metric,measured,quality,row_data,origin,stored","ssisssi"),
        SLEEP("manual_sleep","seq,id,start,end,state,created,zone,undone,batch","isiisisIS"),
        MARK("quick_marks","seq,id,kind,at_ms,zone,undone","issisI"),
        BOOK("notebook","seq,kind,item,day,body,created","issssi"),
        SOURCE("sync_mark_in","id,received,cancelled,cancellation_received","siII"),
        ACTIVITY("activity_signals","id,changed,body,stored","sisi");

        val insert = "INSERT INTO $table($columns) VALUES(" + types.map { "?" }.joinToString(",") + ")"
        fun validate(a: JSONArray): Array<Any?> {
            require(a.length() == types.length)
            val row = Array<Any?>(a.length()) { i ->
                val type = types[i]
                val v = a.get(i)
                when {
                    a.isNull(i) -> { require(type.isUpperCase()); null }
                    type.lowercaseChar() == 's' -> (v as String).also { require(it.length <= 32768) }
                    else -> { require(v is Int || v is Long); (v as Number).toLong() }
                }
            }
            fun s(i: Int) = row[i] as String
            fun n(i: Int) = row[i] as Long
            fun uuid(i: Int) = require(UUID.fromString(s(i)).toString() == s(i))
            when (this) {
                OBS -> {
                    val sample = Exchange.decode(s(4))
                    require(s(0)==sample.id && s(1)==sample.metric.name && n(2)==sample.endMs &&
                        s(3)==sample.quality.name && s(5) in setOf("csv","sync") && n(6)>0)
                }
                SLEEP -> {
                    uuid(1)
                    if (row[8]!=null) uuid(8)
                    ZoneId.of(s(6))
                    require(n(0)>0 && n(2)<n(3) && n(3)<=n(5) && s(4) in
                        setOf("ASLEEP","AWAKE","READING","CARE","UNKNOWN"))
                }
                MARK -> {
                    require(n(0)>0)
                    SyncItem.Mark(s(1),MarkKind.valueOf(s(2)),n(3),s(4),row[5] as Long?)
                }
                BOOK -> {
                    val day=LocalDate.parse(s(3))
                    require(n(0)>0 && n(5)>0)
                    when (s(1)) {
                        "journal" -> { require(s(2)==day.toString()); decode(day,s(4)) }
                        "event" -> LifeEvent(s(2),day,s(4))
                        else -> error("Invalid revision")
                    }
                }
                SOURCE -> {
                    uuid(0)
                    require(n(1)>0 && (row[2]==null)==(row[3]==null))
                }
                ACTIVITY -> {
                    val item=SyncItem.decode(s(2)) as SyncItem.Activity
                    require(item.key==s(0) && item.signal.changed==n(1) && n(3)>0)
                }
            }
            return row
        }
    }

    override fun dump(append: (String, String) -> Unit) {
        check(local.scalar("SELECT COUNT(*) FROM meta")==1L)
        check(local.scalar("SELECT COUNT(*) FROM sync_mark_in i LEFT JOIN quick_marks q ON i.id=q.id WHERE q.id IS NULL")==0L)
        append("PH1",local.scalar("SELECT cutoff FROM meta").toString())
        for (section in Section.entries) {
            local.rawQuery("SELECT ${section.columns} FROM ${section.table} ORDER BY rowid",none).use { c ->
                while (c.moveToNext()) {
                    val a=JSONArray()
                    for (i in 0 until c.columnCount) when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> a.put(org.json.JSONObject.NULL)
                        Cursor.FIELD_TYPE_INTEGER -> a.put(c.getLong(i))
                        Cursor.FIELD_TYPE_STRING -> a.put(c.getString(i))
                        else -> error("Unexpected field")
                    }
                    append(section.name,a.toString())
                }
            }
        }
    }

    private fun requireIdleDestination() {
        requireUnusedLink()
        check(local.scalar("SELECT COUNT(*) FROM sync_pending")==0L)
        check(local.scalar("SELECT COUNT(*) FROM sync_mark_out")==0L)
    }

    override fun readSnapshot(archive: SQLiteDatabase, restore: Boolean): Int {
        if (!restore) return scan(archive,false)
        return local.atomic {
            requireIdleDestination()
            for (s in Section.entries) check(local.scalar("SELECT COUNT(*) FROM ${s.table}")==0L)
            val count=scan(archive,true)
            requireIdleDestination()
            verifyRestored(archive,count)
            count
        }
    }

    private fun scan(archive: SQLiteDatabase, restore: Boolean): Int {
        var index=0
        var previous=-1
        var ended=false
        archive.rawQuery("SELECT n,section,body FROM snapshot ORDER BY n",none).use { c ->
            while (c.moveToNext()) {
                check(!ended && c.getLong(0)==(++index).toLong())
                val name=c.getString(1)
                val body=c.getString(2)
                require(body.length<=131072)
                if (index==1) {
                    check(name=="PH1" && body.toInt() in 0..1439)
                    if (restore) local.execSQL("UPDATE meta SET cutoff=?",arrayOf<Any>(body.toInt()))
                } else if (name=="END") {
                    check(body==(index-2).toString())
                    ended=true
                } else {
                    val s=Section.valueOf(name)
                    check(s.ordinal>=previous)
                    previous=s.ordinal
                    val row=s.validate(JSONArray(body))
                    if (restore) local.execSQL(s.insert,row)
                }
            }
        }
        check(ended)
        return index-2
    }
}
