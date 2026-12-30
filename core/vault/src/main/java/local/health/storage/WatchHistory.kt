package local.health.storage

import local.health.protocol.SyncItem
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/**
 * One-time migration of a watch which has never transmitted. No cursors, collector
 * configuration, installation namespace, boot tickets or trust records cross this boundary.
 */
internal class WatchHistory(local: SQLiteDatabase, dir: File) : EncryptedSnapshot(local,dir) {
    private fun preflight() {
        requireUnusedLink()
        check(local.scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name IN ('mark_created','mark_cancelled')")==2L)
        for (table in listOf("passive_plan","manual_sleep","notebook","sync_mark_in"))
            check(local.scalar("SELECT COUNT(*) FROM $table")==0L)
    }

    override fun dump(append: (String,String) -> Unit) {
        preflight()
        val pending=local.scalar("SELECT COUNT(*) FROM sync_pending")
        val archived=local.scalar("""SELECT COUNT(*) FROM quick_marks q WHERE undone IS NOT NULL AND
            NOT EXISTS (SELECT 1 FROM sync_pending WHERE id='M:'||q.id)""")
        check(pending+archived>0)
        append("WQ1","$pending:$archived")
        var count=0L
        var readings=0L
        var marks=0L
        var cancelled=0L
        var signals=0L
        // The queue is interleaved. Ordering by measurement time or by table would reorder events.
        local.rawQuery("""SELECT t.seq,t.id,t.row_data,t.measured,t.stored,o.metric,o.quality,o.origin,
            q.seq,q.kind,q.at_ms,q.zone,q.undone,a.body,a.changed,a.stored
            FROM transfer_rows t
            LEFT JOIN observations o ON o.id=t.id
            LEFT JOIN quick_marks q ON q.id=substr(t.id,3) AND substr(t.id,1,2) IN ('M:','U:')
            LEFT JOIN activity_signals a ON a.id=t.id ORDER BY t.seq""",none).use { c ->
            while (c.moveToNext()) {
                check(c.getLong(0)==++count)
                val item=SyncItem.decode(c.getString(2))
                val stored=c.getLong(4)
                check(item.key==c.getString(1) && stored>0)
                val seq=when (item) {
                    is SyncItem.Reading -> {
                        val s=item.sample
                        check(s.endMs==c.getLong(3) && s.metric.name==c.getString(5) &&
                            s.quality.name==c.getString(6) && c.getString(7)=="local")
                        readings++
                        0L
                    }
                    is SyncItem.Activity -> {
                        check(item.encode()==c.getString(13) && item.signal.changed==c.getLong(14) &&
                            item.signal.changed==c.getLong(3) && stored==c.getLong(15))
                        signals++
                        0L
                    }
                    is SyncItem.Mark -> {
                        check(item.kind.name==c.getString(9) && item.at==c.getLong(10) &&
                            item.zone==c.getString(11) && stored==(item.cancelled ?: item.at) &&
                            stored==c.getLong(3) && c.getLong(8)>0)
                        if (item.cancelled==null) marks++ else {
                            check(item.cancelled==c.getLong(12))
                            cancelled++
                        }
                        c.getLong(8)
                    }
                }
                append("ROW","$stored:$seq:${item.encode()}")
            }
        }
        check(count==pending && readings==local.scalar("SELECT COUNT(*) FROM observations"))
        check(signals==local.scalar("SELECT COUNT(*) FROM activity_signals"))
        check(marks+cancelled+signals==local.scalar("SELECT COUNT(*) FROM sync_mark_out"))
        check(marks+archived==local.scalar("SELECT COUNT(*) FROM quick_marks"))
        check(cancelled+archived==local.scalar("SELECT COUNT(*) FROM quick_marks WHERE undone IS NOT NULL"))
        // Before v7, cancelled marks were history only. Never synthesize a create/cancel pair for them.
        local.rawQuery("""SELECT seq,id,kind,at_ms,zone,undone FROM quick_marks q WHERE undone IS NOT NULL AND
            NOT EXISTS (SELECT 1 FROM sync_pending WHERE id='M:'||q.id) ORDER BY q.seq""",none).use { c ->
            while (c.moveToNext()) {
                val mark=SyncItem.Mark(c.getString(1),QuickKind.valueOf(c.getString(2)),
                    c.getLong(3),c.getString(4),c.getLong(5))
                append("PAST","0:${c.getLong(0)}:${mark.encode()}")
            }
        }
    }

    // A drained queue does not imply a fresh installation. Check before requesting
    // the old app's copy and again inside the transaction that consumes it.
    fun requireEmptyTarget() {
        preflight()
        for (table in listOf("observations","quick_marks","activity_signals","sync_pending","sync_mark_out"))
            check(local.scalar("SELECT COUNT(*) FROM $table")==0L)
        check(local.scalar("SELECT COALESCE(MAX(seq),0) FROM sqlite_sequence WHERE name='sync_pending'")==0L)
    }

    override fun readSnapshot(archive: SQLiteDatabase, restore: Boolean): Int {
        if (!restore) return scan(archive,false)
        return local.atomic {
            requireEmptyTarget()
            val count=scan(archive,true)
            verifyRestored(archive,count)
            count
        }
    }

    private fun scan(archive: SQLiteDatabase, restore: Boolean): Int {
        archive.rawQuery("SELECT n,section,body FROM snapshot ORDER BY n",none).use { c ->
            check(c.moveToNext() && c.getLong(0)==1L && c.getString(1)=="WQ1")
            val fields=c.getString(2).split(':')
            require(fields.size==2)
            val pending=fields[0].toInt()
            val past=fields[1].toInt()
            require(pending>=0 && past>=0 && pending.toLong()+past in 1..Int.MAX_VALUE-2L)
            val rows=pending+past
            for (index in 1..rows) {
                val old=index>pending
                check(c.moveToNext() && c.getLong(0)==index+1L && c.getString(1)==(if (old) "PAST" else "ROW"))
                val body=c.getString(2)
                require(body.length<=560)
                val (time,number,wire)=body.split(':',limit=3)
                val stored=time.toLong()
                val seq=number.toLong()
                val item=SyncItem.decode(wire)
                require(if (old) stored==0L && item is SyncItem.Mark && item.cancelled!=null else stored>0)
                require(if (item is SyncItem.Mark) seq>0 else seq==0L)
                if (restore) replay(item,stored,seq,old)
            }
            check(c.moveToNext() && c.getLong(0)==rows+2L && c.getString(1)=="END" &&
                c.getString(2)==rows.toString() && !c.moveToNext())
            return rows
        }
    }

    private fun replay(item: SyncItem, stored: Long, seq: Long, old: Boolean) {
        when (item) {
            is SyncItem.Reading -> with(item.sample) {
                local.execSQL("INSERT INTO observations VALUES(?,?,?,?,?,?,?)",arrayOf<Any>(
                    id,metric.name,endMs,quality.name,item.encode(),"local",stored))
            }
            is SyncItem.Activity -> {
                val row=arrayOf<Any>(item.key,item.signal.changed,item.encode(),stored)
                local.execSQL("INSERT INTO activity_signals VALUES(?,?,?,?)",row)
                local.execSQL("INSERT INTO sync_mark_out VALUES(?,?,?,?)",
                    arrayOf<Any>(item.key,item.encode(),item.signal.changed,stored))
            }
            is SyncItem.Mark -> with(item) {
                if (cancelled==null || old) {
                    local.execSQL("INSERT INTO quick_marks(seq,id,kind,at_ms,zone,undone) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any?>(seq,id,kind.name,at,zone,cancelled))
                } else {
                    local.compileStatement("""UPDATE quick_marks SET undone=? WHERE seq=? AND id=? AND
                        kind=? AND at_ms=? AND zone=? AND undone IS NULL""").use { s ->
                        s.bindLong(1,requireNotNull(cancelled))
                        s.bindLong(2,seq)
                        s.bindString(3,id)
                        s.bindString(4,kind.name)
                        s.bindLong(5,at)
                        s.bindString(6,zone)
                        check(s.executeUpdateDelete()==1)
                    }
                }
            }
        }
    }
}
