package local.health.storage

import local.health.protocol.SyncItem
import net.zetetic.database.sqlcipher.SQLiteDatabase

// Keep the bytes of a queued creation unchanged if the owner subsequently cancels it.
// The watch stages only active pre-migration marks. No inferred events or sleep intervals.
internal val markSchema = listOf(
    """CREATE TABLE sync_mark_out(id TEXT PRIMARY KEY NOT NULL, row_data TEXT NOT NULL,
       measured INTEGER NOT NULL, stored INTEGER NOT NULL)""",
    """CREATE TABLE sync_mark_in(id TEXT PRIMARY KEY NOT NULL, received INTEGER NOT NULL,
       cancelled INTEGER, cancellation_received INTEGER)""",
    """CREATE TRIGGER mark_enqueue AFTER INSERT ON sync_mark_out
       BEGIN INSERT INTO sync_pending(id) VALUES(NEW.id); END""",
    """CREATE TRIGGER mark_ack AFTER DELETE ON sync_pending
       WHEN substr(OLD.id,1,2) IN ('M:','U:')
       BEGIN DELETE FROM sync_mark_out WHERE id=OLD.id; END""",
    """CREATE VIEW transfer_rows AS SELECT p.seq,p.id,
       COALESCE(o.row_data,m.row_data) AS row_data,
       COALESCE(o.measured,m.measured) AS measured,
       COALESCE(o.stored,m.stored) AS stored
       FROM sync_pending p LEFT JOIN observations o ON o.id=p.id
       LEFT JOIN sync_mark_out m ON m.id=p.id"""
)

internal val watchMarkSchema = listOf(
    """INSERT INTO sync_mark_out
       SELECT 'M:'||id,'M1,'||id||','||kind||','||at_ms||','||zone||',',at_ms,at_ms
       FROM quick_marks WHERE undone IS NULL ORDER BY seq""",
    """CREATE TRIGGER mark_created AFTER INSERT ON quick_marks WHEN NEW.undone IS NULL
       BEGIN INSERT INTO sync_mark_out VALUES('M:'||NEW.id,
         'M1,'||NEW.id||','||NEW.kind||','||NEW.at_ms||','||NEW.zone||',',NEW.at_ms,NEW.at_ms); END""",
    """CREATE TRIGGER mark_cancelled AFTER UPDATE OF undone ON quick_marks
       WHEN OLD.undone IS NULL AND NEW.undone IS NOT NULL
       BEGIN INSERT INTO sync_mark_out VALUES('U:'||NEW.id,
         'M1,'||NEW.id||','||NEW.kind||','||NEW.at_ms||','||NEW.zone||','||NEW.undone,
         NEW.undone,NEW.undone); END"""
)

/** Called under the same transaction as the authenticated incoming batch and its cursor. */
internal fun receiveMark(db: SQLiteDatabase, mark: SyncItem.Mark) {
    val now = System.currentTimeMillis()
    val cancelled = mark.cancelled
    if (cancelled == null) {
        db.execSQL("INSERT INTO quick_marks(id,kind,at_ms,zone) VALUES(?,?,?,?)",
            arrayOf<Any>(mark.id,mark.kind.name,mark.at,mark.zone))
        db.requireAffected()
        db.execSQL("INSERT INTO sync_mark_in(id,received) VALUES(?,?)",arrayOf<Any>(mark.id,now))
        db.requireAffected()
    } else {
        // A remote cancellation may never hide a local phone mark, even with a matching ID.
        val active=db.rawQuery("""SELECT kind,at_ms,zone,undone FROM quick_marks JOIN sync_mark_in USING(id)
            WHERE id=? AND cancelled IS NULL""",arrayOf(mark.id)).use {
            check(it.moveToFirst() && it.getString(0)==mark.kind.name &&
                it.getLong(1)==mark.at && it.getString(2)==mark.zone)
            it.isNull(3)
        }
        db.execSQL("UPDATE sync_mark_in SET cancelled=?,cancellation_received=? WHERE id=?",
            arrayOf<Any>(cancelled,now,mark.id))
        db.requireAffected()
        if (active) {
            db.execSQL("UPDATE quick_marks SET undone=? WHERE id=? AND undone IS NULL",arrayOf<Any>(cancelled,mark.id))
            db.requireAffected()
        }
    }
}
