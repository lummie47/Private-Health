package local.health.storage

import local.health.model.Sample
import local.health.model.Series
import local.health.protocol.Exchange
import local.health.model.ActivitySignal
import local.health.protocol.SyncItem
import net.zetetic.database.sqlcipher.SQLiteDatabase

/** Short-lived view for browsing while BLE appends, never persisted across screens or deletion.
 * The insertion boundary includes delayed measurements without relying on the watch's wall clock.
 * No open cursor or read transaction is retained between pages. */
class ObservationHistory internal constructor(private val db: SQLiteDatabase) {
    // Both cutoffs come from one SQLite statement, including a BLE batch with mixed records.
    private val boundary = db.rawQuery("""SELECT COALESCE((SELECT MAX(rowid) FROM observations),0),
        COALESCE((SELECT MAX(rowid) FROM activity_signals),0)""",emptyArray<String>()).use {
        check(it.moveToFirst())
        it.getLong(0) to it.getLong(1)
    }
    private val lastRow = boundary.first

    fun newerEvents(from: Long, until: Long): Boolean {
        require(from < until)
        return db.rawQuery("""SELECT 1 FROM activity_signals NOT INDEXED
            WHERE rowid>? AND changed>=? AND changed<? LIMIT 1""",
            arrayOf(boundary.second.toString(),from.toString(),until.toString())).use { it.moveToFirst() }
    }

    /** Half-open graph window. Never draw the first 4096 points as a complete record. */
    fun events(from: Long, until: Long): List<ActivitySignal>? {
        require(from < until)
        return db.rawQuery("""SELECT body FROM activity_signals WHERE rowid<=? AND changed>=? AND changed<?
            ORDER BY changed LIMIT 4097""",arrayOf(boundary.second.toString(),from.toString(),until.toString())).use { c ->
            if (c.count>4096) return@use null
            buildList { while (c.moveToNext()) add((SyncItem.decode(c.getString(0)) as SyncItem.Activity).signal) }
        }
    }

    fun hasNewer(series: Series, from: Long, until: Long): Boolean {
        require(from < until)
        // Check just the appended tail, even for an unbounded history range.
        val sql = "SELECT 1 FROM observations NOT INDEXED WHERE rowid>? AND measured>=? AND measured<? AND ${historyPredicate(series)} LIMIT 1"
        return db.rawQuery(sql,arrayOf(lastRow.toString(),from.toString(),until.toString())).use { it.moveToFirst() }
    }

    private fun historyPredicate(series: Series) = when (series) {
        Series.ALL -> "1"
        Series.PULSE -> "metric='HR' AND instr(row_data,',WearHealthServices,passive,')>0"
        Series.SPOT -> "metric='HR' AND instr(row_data,',WearHealthServices,spot,')>0"
        Series.STEPS -> "metric IN ('STEPS','STEPS_DAILY')"
        Series.DISTANCE, Series.ELEVATION, Series.FLOORS, Series.CALORIES ->
            "metric='${requireNotNull(series.total).name}'"
        Series.SLEEP -> error("Sleep is derived separately")
    }

    /** Streaming scan on the caller's IO dispatcher, never hydrate the whole range. */
    fun scanTrend(series: Series, from: Long, until: Long, visit: (Sample) -> Unit) {
        require(from < until && series != Series.ALL)
        val predicate = historyPredicate(series)
        val sql = "SELECT row_data FROM observations WHERE rowid<=? AND measured>=? AND measured<? AND $predicate ORDER BY measured,id"
        db.rawQuery(sql,arrayOf(lastRow.toString(),from.toString(),until.toString())).use { c ->
            while (c.moveToNext()) visit(Exchange.decode(c.getString(0)))
        }
    }

    /** Stable cursor includes id because many observations may share an end time. */
    fun historyPage(series: Series, from: Long, until: Long, before: Sample?): List<Sample> {
        require(from < until)
        val predicate = historyPredicate(series)
        val cursor = if (before == null) "" else "AND (measured,id)<(?,?)"
        val args = mutableListOf(lastRow.toString(),from.toString(),until.toString())
        if (before != null) { args.add(before.endMs.toString()); args.add(before.id) }
        val sql = "SELECT row_data FROM observations WHERE rowid<=? AND measured>=? AND measured<? AND $predicate $cursor ORDER BY measured DESC,id DESC LIMIT 51"
        return db.rawQuery(sql,args.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(Exchange.decode(c.getString(0))) }
        }
    }
}
