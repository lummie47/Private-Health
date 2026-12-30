package local.health.storage

import local.health.model.ActivitySignal
import local.health.protocol.SyncItem
import net.zetetic.database.sqlcipher.SQLiteDatabase

internal val activitySchema=listOf(
    """CREATE TABLE activity_signals(id TEXT PRIMARY KEY NOT NULL,changed INTEGER NOT NULL,
       body TEXT NOT NULL,stored INTEGER NOT NULL)""",
    """CREATE TABLE activity_session(id TEXT PRIMARY KEY NOT NULL,boot INTEGER NOT NULL,since INTEGER NOT NULL)""",
    """CREATE INDEX activity_time ON activity_signals(changed)""",
    """CREATE TRIGGER activity_ack AFTER DELETE ON sync_pending WHEN substr(OLD.id,1,2)='A:'
       BEGIN DELETE FROM sync_mark_out WHERE id=OLD.id; END"""
)

internal fun storeActivity(db: SQLiteDatabase, signal: ActivitySignal, outbound: Boolean): Boolean {
    val item=SyncItem.Activity(signal)
    val stored=System.currentTimeMillis()
    db.rawQuery("SELECT body FROM activity_signals WHERE id=?",arrayOf(item.key)).use { c ->
        if (c.moveToFirst()) {
            val previous=(SyncItem.decode(c.getString(0)) as SyncItem.Activity).signal
            check(previous.copy(received=signal.received)==signal)
            return false
        }
    }
    db.execSQL("INSERT INTO activity_signals VALUES(?,?,?,?)",arrayOf<Any>(item.key,signal.changed,item.encode(),stored))
    if (outbound) db.execSQL("INSERT INTO sync_mark_out VALUES(?,?,?,?)",
        arrayOf<Any>(item.key,item.encode(),signal.changed,stored))
    return true
}
