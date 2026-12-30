package local.health.storage

import java.security.MessageDigest
import local.health.model.MeasurementCutoff
import net.zetetic.database.sqlcipher.SQLiteDatabase

// Health Services can deliver a pre-deletion passive batch after the transaction.
// Compare the sensor's monotonic measurement time, never its arrival or local date.
internal const val cutoffTable="""CREATE TABLE IF NOT EXISTS measurement_cutoff(
    slot INTEGER PRIMARY KEY CHECK(slot=1), boot INTEGER NOT NULL CHECK(boot>=0),
    elapsed INTEGER NOT NULL CHECK(elapsed>=0))"""

internal fun cutoff(db:SQLiteDatabase):MeasurementCutoff? =
    db.rawQuery("SELECT boot,elapsed FROM measurement_cutoff WHERE slot=1",emptyArray<String>()).use {
        if (it.moveToFirst()) MeasurementCutoff(it.getInt(0),it.getLong(1)) else null
    }

// Caller holds the same write transaction as the queue check. Never truncate the
// cursor, force a receipt, alter pairing state, or touch sleep and watch marks.
internal fun eraseReadings(db:SQLiteDatabase, boundary:MeasurementCutoff?) {
    if (boundary!=null) {
        db.execSQL("INSERT OR REPLACE INTO measurement_cutoff(slot,boot,elapsed) VALUES(1,?,?)",
            arrayOf<Any>(boundary.boot,boundary.elapsed))
    } else {
        db.execSQL("DELETE FROM notebook WHERE kind IN ('journal','event')")
        db.rawQuery("SELECT EXISTS(SELECT 1 FROM notebook)",emptyArray<String>()).use {
            check(it.moveToFirst() && it.getInt(0)==0)
        }
    }
    db.execSQL("DELETE FROM observations")
    db.rawQuery("SELECT EXISTS(SELECT 1 FROM observations)",emptyArray<String>()).use {
        check(it.moveToFirst() && it.getInt(0)==0)
    }
}

/** Volatile preview only. A changed set must be presented to the owner again. */
class RemovalPreview internal constructor(val from: Long, val until: Long, val count: Long,
                                         internal val fingerprint: ByteArray)

internal class HistoryRemoval(private val db: SQLiteDatabase) {
    private val where = """origin IN ('csv','sync') AND measured>=? AND measured<?
        AND NOT EXISTS (SELECT 1 FROM sync_pending p WHERE p.id=observations.id)"""

    fun preview(from: Long, until: Long): RemovalPreview {
        require(from < until)
        var count=0L
        val digest=MessageDigest.getInstance("SHA-256")
        db.rawQuery("SELECT id,row_data,origin,stored FROM observations WHERE $where ORDER BY id",
            arrayOf(from.toString(),until.toString())).use { c ->
            while (c.moveToNext()) {
                for (i in 0..3) {
                    digest.update(c.getString(i).encodeToByteArray())
                    digest.update(0.toByte())
                }
                count++
            }
        }
        return RemovalPreview(from,until,count,digest.digest())
    }

    fun applyRemoval(plan: RemovalPreview): Long {
        require(plan.count>0)
        db.beginTransaction()
        try {
            val current=preview(plan.from,plan.until)
            check(current.count==plan.count && current.fingerprint.contentEquals(plan.fingerprint))
            db.execSQL("DELETE FROM observations WHERE $where",arrayOf<Any>(plan.from,plan.until))
            db.rawQuery("SELECT changes()",emptyArray<String>()).use {
                check(it.moveToFirst() && it.getLong(0)==plan.count)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return plan.count
    }
}
