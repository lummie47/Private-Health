package local.health.storage

import android.database.Cursor
import local.health.model.Sample
import local.health.protocol.*
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.util.function.BooleanSupplier
import javax.net.ssl.SSLException

internal val syncSchema = listOf(
    """CREATE TABLE sync_pending(seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE NOT NULL)""",
    """INSERT INTO sync_pending(id) SELECT id FROM observations WHERE origin='local' ORDER BY rowid""",
    """CREATE TRIGGER sync_enqueue AFTER INSERT ON observations WHEN NEW.origin='local'
       BEGIN INSERT INTO sync_pending(id) VALUES(NEW.id); END""",
    """CREATE TABLE sync_state(slot INTEGER PRIMARY KEY CHECK(slot=1), peer TEXT, sender INTEGER,
       committed INTEGER NOT NULL DEFAULT 0, flight INTEGER, digest TEXT, confirmed INTEGER,
       attempt_boot INTEGER, attempt_elapsed INTEGER)""",
    """INSERT INTO sync_state(slot) VALUES(1)"""
)

/** Frozen changes are part of pending, never additional rows. No ACK implies no conclusion about receipt. */
data class SyncStatus(val pending: Long, val confirmed: Long?, val committed: Long, val frozen: Long = 0) {
    override fun toString() = "SyncStatus(redacted)"
}
data class SavedAuto(val start: Long, val afterUnlock: Boolean, val cleanupRequired: Boolean) {
    override fun toString() = "SavedAuto(redacted)"
}
data class PowerState(val percent: Int, val charging: Boolean, val boot: Int, val elapsedMs: Long) {
    override fun toString() = "PowerState(redacted)"
}
private val hexDigest=Regex("[0-9a-f]{64}")

// Both queue views read one SQLite snapshot. Never coerce broken progress to a zero,
// truncate a fractional boundary, or show an empty outbox after a missing tail.
internal fun Cursor.queueStatus(watch: Boolean): SyncStatus {
    fun number(i: Int): Long {
        check(getType(i)==Cursor.FIELD_TYPE_INTEGER)
        return getLong(i)
    }
    val pending=number(0)
    val committed=number(2)
    check(pending>=0 && committed>=0)
    val confirmed=if (isNull(1)) null else number(1).also { check(it>0) }
    check((committed==0L)==(confirmed==null))
    val frozen=if (isNull(3)) 0L else {
        val last=number(3)
        check(watch && last>committed && last-committed<=minOf(pending,SyncBatch.DIRECT_LIMIT.toLong()))
        last-committed
    }
    if (watch) {
        check(pending<=Long.MAX_VALUE-committed)
        val end=committed+pending
        if (pending==0L) check(isNull(4) && isNull(5))
        else check(number(4)==committed+1 && number(5)==end)
        // AUTOINCREMENT is not rewound on ACK. No sequence row is valid only before the first insert.
        check(if (isNull(6)) end==0L else number(6)==end)
    }
    return SyncStatus(pending,confirmed,committed,frozen)
}

// SQLite column affinity does not exclude REAL or TEXT values. Never let a
// numeric cursor conversion repair a broken retry count or elapsed timestamp.
private const val validAutoRow="""typeof(s.started)='integer' AND s.started>0
    AND typeof(s.boot)='integer' AND s.boot BETWEEN 0 AND 2147483647
    AND typeof(s.ticket)='blob' AND length(s.ticket)>0
    AND typeof(s.since)='integer' AND s.since>=0
    AND typeof(s.attempts)='integer' AND s.attempts BETWEEN 0 AND 2"""

/** Process-local invalidation only. No values, intents, persistent listener or polling. */
object SyncChanges {
    private val callbacks = java.util.concurrent.CopyOnWriteArraySet<Runnable>()
    fun observe(callback: Runnable): AutoCloseable {
        callbacks.add(callback)
        return AutoCloseable { callbacks.remove(callback) }
    }
    internal fun committed() {
        for (callback in callbacks) runCatching { callback.run() }
    }
}

/** Call immediately after the statement, inside its transaction on the same connection.
 * SQLite counts the direct changes separately from the outbox triggers. */
internal fun SQLiteDatabase.requireAffected(expected: Int = 1) {
    compileStatement("SELECT changes()").use { check(it.simpleQueryForLong()==expected.toLong()) }
}

/** The time and current outbox come from SQLCipher. The historical snapshot is
 * known only if this process witnessed the same committed acknowledgement. */
data class WatchDelivery(val state: SyncStatus, val emptiedAtAck: Boolean?, val confirmedRows: Int?=null) {
    override fun toString() = "WatchDelivery(redacted)"
}

private class AckSnapshot(val last: Long, val empty: Boolean, val rows: Int)
private class AckObserver {
    @Volatile var latest: AckSnapshot? = null
}

/** SQLCipher, single trusted peer. Only the authenticated transport may pass a scope. */
class SyncQueue private constructor(
    private val db: SQLiteDatabase,
    private val dir: File,
    private val watch: Boolean,
    private val insert: (Sample, String) -> Boolean,
    private val admission: BooleanSupplier?,
    private val observer: AckObserver
) : SyncSession.Storage {
    internal constructor(db: SQLiteDatabase, dir: File, watch: Boolean, insert: (Sample, String) -> Boolean) :
        this(db,dir,watch,insert,null,AckObserver())

    // Per stream, never change the shared queue. The check must be local and non-blocking.
    fun guarded(live: BooleanSupplier): SyncSession.Storage {
        check(admission==null)
        return SyncQueue(db,dir,watch,insert,live,observer)
    }

    // Each guarded queue belongs to exactly one authenticated stream.
    private var confirmedRows=0

    fun watchDelivery(): WatchDelivery {
        check(watch)
        val state = status()
        val ack=observer.latest?.takeIf { it.last==state.committed }
        return WatchDelivery(state,ack?.empty,ack?.rows)
    }

    private fun requireAdmission() {
        if (admission?.asBoolean==false) throw SSLException("Inactive window")
    }

    override fun pendingCount() = status().pending
    // The prepared prefix is immutable until its own ACK. Do not count the
    // entire outbox for every batch of a long transfer.
    override fun hasTail(prepared: Int): Boolean {
        requireAdmission()
        check(watch)
        return db.rawQuery("""SELECT flight-committed,
            EXISTS(SELECT 1 FROM sync_pending WHERE seq>sync_state.flight)
            FROM sync_state WHERE slot=1""",emptyArray<String>()).use {
            check(it.moveToFirst() && !it.isNull(0) && it.getLong(0)==prepared.toLong())
            it.getInt(1)!=0
        }
    }
    override fun committedCount() = status().committed

    private inline fun <T> write(block: () -> T): T {
        // A nested endTransaction would return before the outer commit and could leak a receipt.
        check(!db.inTransaction())
        db.beginTransaction()
        try {
            // Waiting for the writer or processing a batch may outlive this window.
            requireAdmission()
            val value = block()
            requireAdmission()
            db.setTransactionSuccessful()
            return value
        } finally { db.endTransaction() }
    }

    fun status(): SyncStatus = db.rawQuery("""SELECT (SELECT COUNT(*) FROM sync_pending),confirmed,committed,flight,
        (SELECT MIN(seq) FROM sync_pending),(SELECT MAX(seq) FROM sync_pending),
        (SELECT seq FROM sqlite_sequence WHERE name='sync_pending')
        FROM sync_state WHERE slot=1""", emptyArray<String>()).use {
        check(it.moveToFirst())
        it.queueStatus(watch)
    }

    // Local to the encrypted database. No transfer, archive or OS extras contain the ticket.
    // A row alone never starts a service. Boot recovery needs a separate opt-in.
    @JvmOverloads fun startAuto(start: Long, boot: Int, now: Long, ticket: ByteArray, redelivery: Boolean,
                                afterUnlock: Boolean = false, fromBoot: Boolean = false): Boolean = write {
        require(start > 0 && boot >= 0 && now >= 0 && ticket.isNotEmpty())
        db.execSQL("""CREATE TABLE IF NOT EXISTS auto_session(
            slot INTEGER PRIMARY KEY CHECK(slot=1), started INTEGER NOT NULL, boot INTEGER NOT NULL,
            ticket BLOB NOT NULL, since INTEGER NOT NULL, attempts INTEGER NOT NULL)""")
        db.execSQL("CREATE TABLE IF NOT EXISTS auto_boot(slot INTEGER PRIMARY KEY CHECK(slot=1), started INTEGER NOT NULL)")
        // A pending withdrawal is never a request to resume, even for an old
        // start command that was already queued before the user stopped sync.
        val grant=savedAuto()
        if (grant?.cleanupRequired==true || (fromBoot && grant?.afterUnlock!=true)) return@write false
        if (fromBoot && !redelivery) {
            if (bootSession(boot,ticket)!=start) return@write false
            clearWindow()
            db.execSQL("UPDATE auto_session SET boot=?,since=?,attempts=0 WHERE slot=1 AND started=?",
                arrayOf<Any>(boot,now,start))
            db.requireAffected()
            return@write true
        }
        if (!redelivery) {
            clearWindow()
            db.execSQL("DELETE FROM auto_boot")
            check(!db.rawQuery("SELECT 1 FROM auto_boot WHERE slot=1",emptyArray<String>()).use { it.moveToFirst() })
            if (afterUnlock) {
                db.execSQL("INSERT INTO auto_boot VALUES(1,?)",arrayOf<Any>(start))
                db.requireAffected()
            }
            db.execSQL("INSERT OR REPLACE INTO auto_session VALUES(1,?,?,?,?,0)",
                arrayOf<Any>(start, boot, ticket, now))
            db.requireAffected()
            return@write true
        }
        spendRestart(start,boot,now,ticket)
    }

    // Must run in the caller's write transaction after checking the withdrawal marker.
    private fun spendRestart(start: Long,boot: Int,now: Long,ticket: ByteArray): Boolean {
        val update = db.rawQuery(
            "SELECT ticket,since,attempts FROM auto_session s WHERE slot=1 AND started=? AND boot=? AND $validAutoRow",
            arrayOf(start.toString(),boot.toString())).use {
            if (!it.moveToFirst()) return false
            val stored=it.getBlob(0)
            try { if (!MessageDigest.isEqual(stored,ticket)) return false } finally { stored.fill(0) }
            val since = it.getLong(1)
            val attempts = it.getLong(2)
            if (since !in 0..now || attempts !in 0L..2L) return false
            when {
                now-since >= 1_800_000L -> arrayOf<Any>(now,1)
                attempts < 2 -> arrayOf<Any>(since,attempts+1)
                else -> return false
            }
        }
        db.execSQL("UPDATE auto_session SET since=?,attempts=? WHERE slot=1",update)
        db.requireAffected()
        return true
    }

    /** A scheduled wake has no authority of its own. Recheck the exact user start
     * in one database snapshot, without renewing it or spending a restart attempt. */
    fun permitsAuto(start: Long, boot: Int, now: Long, ticket: ByteArray): Boolean = write {
        admitted(start,boot,now,ticket)
    }

    fun sameBootSession(boot: Int, now: Long, ticket: ByteArray): Long = write {
        val start=savedAuto()?.start ?: return@write 0L
        if (admitted(start,boot,now,ticket)) start else 0L
    }

    // The owner opted in to persistent sync for the live pair on upgrade.
    // Never recreate a withdrawn grant or change the ticket, token or restart budget.
    fun restoreAuto(start: Long, boot: Int, now: Long, ticket: ByteArray): Boolean = write {
        if (!admitted(start,boot,now,ticket)) return@write false
        if (savedAuto()?.afterUnlock!=true) {
            db.execSQL("CREATE TABLE IF NOT EXISTS auto_boot(slot INTEGER PRIMARY KEY CHECK(slot=1), started INTEGER NOT NULL)")
            db.execSQL("INSERT INTO auto_boot VALUES(1,?)",arrayOf<Any>(start))
            db.requireAffected()
        }
        check(savedAuto()?.afterUnlock==true && admitted(start,boot,now,ticket))
        true
    }

    private fun admitted(start: Long, boot: Int, now: Long, ticket: ByteArray): Boolean {
        if (start<=0 || boot<0 || now<0 || ticket.isEmpty()) return false
        val saved=savedAuto() ?: return false
        if (saved.cleanupRequired || saved.start!=start) return false
        return db.rawQuery("""SELECT s.ticket,s.since FROM auto_session s
            WHERE s.slot=1 AND s.started=? AND s.boot=? AND $validAutoRow""",
            arrayOf(start.toString(),boot.toString())).use {
            if (!it.moveToFirst() || it.getLong(1)>now) return false
            val stored=it.getBlob(0)
            try { MessageDigest.isEqual(stored,ticket) } finally { stored.fill(0) }
        }
    }

    // At most one private appointment. No ticket, payload, alarm or external command here.
    private data class Appointment(val timing: SyncTiming,val used: Boolean) {
        override fun toString() = "Appointment(redacted)"
    }

    private fun appointment(start: Long,boot: Int): Appointment? {
        if (!autoTable("auto_window")) return null
        return db.rawQuery("SELECT started,boot,target,due,used FROM auto_window WHERE slot=1",emptyArray<String>()).use {
            if (!it.moveToFirst()) return null
            check((0..4).all { i -> it.getType(i)==Cursor.FIELD_TYPE_INTEGER })
            check(it.getLong(0)==start && it.getLong(1)==boot.toLong() && it.getLong(4) in 0L..1L)
            val target=it.getLong(2)
            val slot=Math.addExact(target,if (watch) 2000L else 4000L)
            check(slot>0 && slot%SyncSchedule.PERIOD==0L && it.getLong(3)>0)
            Appointment(SyncTiming(slot,target,it.getLong(3)),it.getLong(4)==1L)
        }
    }

    fun retireWindow(start: Long, boot: Int, now: Long, ticket: ByteArray) = write {
        check(admitted(start,boot,now,ticket))
        clearWindow()
    }

    private fun clearWindow() {
        if (!autoTable("auto_window")) return
        db.execSQL("DELETE FROM auto_window")
        check(!db.rawQuery("SELECT 1 FROM auto_window",emptyArray<String>()).use { it.moveToFirst() })
    }

    fun savedWindow(start: Long,boot: Int,wall: Long,now: Long,ticket: ByteArray): SyncTiming? = write {
        if (!admitted(start,boot,now,ticket)) return@write null
        val row=appointment(start,boot) ?: return@write null
        row.timing.takeIf { !row.used && SyncSchedule.recordedSlot(wall,now,it.target,it.due,!watch)==it.slot }
    }

    fun rememberWindow(start: Long,boot: Int,wall: Long,now: Long,ticket: ByteArray,timing: SyncTiming): Boolean = write {
        if (!timing.regular || !admitted(start,boot,now,ticket) ||
            SyncSchedule.recordedSlot(wall,now,timing.target,timing.due,!watch)!=timing.slot) return@write false
        val old=appointment(start,boot)
        if (old!=null && !SyncSchedule.maySchedule(old.timing.slot,old.used,timing.slot)) return@write false
        if (old?.timing==timing) return@write true
        // A new appointment must be in the future. Only the exact saved one may be resumed.
        if (timing.due<=now || timing.target<=wall) return@write false
        db.execSQL("""CREATE TABLE IF NOT EXISTS auto_window(
            slot INTEGER PRIMARY KEY CHECK(slot=1), started INTEGER NOT NULL, boot INTEGER NOT NULL,
            target INTEGER NOT NULL, due INTEGER NOT NULL, used INTEGER NOT NULL CHECK(used IN (0,1)))""")
        db.execSQL("INSERT OR REPLACE INTO auto_window VALUES(1,?,?,?,?,0)",
            arrayOf<Any>(start,boot,timing.target,timing.due))
        db.requireAffected()
        check(appointment(start,boot)==Appointment(timing,false))
        true
    }

    /** Commit consumption before radio startup. A process loss cannot spend this slot twice. */
    fun claimWindow(start: Long,boot: Int,wall: Long,now: Long,ticket: ByteArray,timing: SyncTiming): Boolean = write {
        if (!canClaim(start,boot,wall,now,ticket,timing)) return@write false
        consumeWindow(start,boot,timing)
        true
    }

    /** A phone job taking over from a lost service must spend both rights or neither.
     * The caller still checks process exit, peer identity, permissions and power before BLE. */
    fun claimRecoveredReceive(start: Long,boot: Int,wall: Long,now: Long,ticket: ByteArray,timing: SyncTiming): Boolean = write {
        if (watch || !canClaim(start,boot,wall,now,ticket,timing) ||
            !spendRestart(start,boot,now,ticket)) return@write false
        consumeWindow(start,boot,timing)
        check(admitted(start,boot,now,ticket))
        true
    }

    private fun canClaim(start: Long,boot: Int,wall: Long,now: Long,ticket: ByteArray,timing: SyncTiming) =
        timing.regular && admitted(start,boot,now,ticket) &&
            SyncSchedule.eligible(wall,now,timing.target,timing.due,watch) &&
            appointment(start,boot)==Appointment(timing,false)

    private fun consumeWindow(start: Long,boot: Int,timing: SyncTiming) {
        db.execSQL("UPDATE auto_window SET used=1 WHERE slot=1 AND used=0")
        db.requireAffected()
        check(appointment(start,boot)==Appointment(timing,true))
    }

    private fun autoTable(name: String) = db.rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",arrayOf(name)).use { it.moveToFirst() }

    // Kept separately from the grant. Even if neither UPDATE nor DELETE on
    // auto_session works, a committed stop still wins on the next process start.
    private fun pendingStop(): Long? {
        if (!autoTable("auto_stop")) return null
        return db.rawQuery("SELECT started FROM auto_stop WHERE slot=1",emptyArray<String>()).use {
            if (it.moveToFirst()) it.getLong(0).also { id -> check(it.getType(0)==Cursor.FIELD_TYPE_INTEGER && id>0) } else null
        }
    }

    /** Visible even after process loss. Never read or return a binding to the UI. */
    fun savedAuto(): SavedAuto? {
        pendingStop()?.let { return SavedAuto(it,false,true) }
        val bootTable=autoTable("auto_boot")
        val opted=if (bootTable) """CASE
            WHEN NOT EXISTS(SELECT 1 FROM auto_boot WHERE slot=1) THEN 0
            WHEN EXISTS(SELECT 1 FROM auto_boot b WHERE b.slot=s.slot AND typeof(b.started)='integer'
                AND b.started=s.started) THEN 1 ELSE -1 END""" else "0"
        if (autoTable("auto_session")) db.rawQuery("SELECT s.started,$opted,($validAutoRow) FROM auto_session s WHERE s.slot=1",
            emptyArray<String>()).use {
            if (it.moveToFirst()) {
                check(it.getType(0)==Cursor.FIELD_TYPE_INTEGER && it.getLong(0)>0)
                val cleanup=it.getInt(2)!=1 || it.getInt(1)<0
                return SavedAuto(it.getLong(0),!cleanup && it.getInt(1)==1,cleanup)
            }
        }
        for (table in listOf("auto_boot","auto_window")) if (autoTable(table))
            db.rawQuery("SELECT started FROM $table WHERE slot=1",emptyArray<String>()).use {
            if (it.moveToFirst()) {
                check(it.getType(0)==Cursor.FIELD_TYPE_INTEGER && it.getLong(0)>0)
                return SavedAuto(it.getLong(0),false,true)
            }
        }
        return null
    }

    /** An old stop must never cancel a later session. If DELETE is silently skipped,
     * commit the invalidation anyway and report any leftover metadata after the commit. */
    fun stopAuto(start: Long) {
        require(start>0)
        // Persist the user's intent before touching either grant table. A stale
        // notification must not create a stop for a newer start. On storage
        // failure still try the original two independent invalidation paths.
        try {
            write {
                if (savedAuto()?.start==start && pendingStop()==null) {
                    db.execSQL("""CREATE TABLE IF NOT EXISTS auto_stop(
                        slot INTEGER PRIMARY KEY CHECK(slot=1), started INTEGER NOT NULL CHECK(started>0))""")
                    db.execSQL("INSERT INTO auto_stop VALUES(1,?)",arrayOf<Any>(start))
                    check(pendingStop()==start)
                }
            }
        } catch (_: RuntimeException) {
            // A failed INSERT is not evidence that the stop succeeded.
        }
        // A later failure or process death during cleanup cannot roll back a committed withdrawal.
        fun invalidate(sql: String) = write {
            if (autoTable("auto_session")) {
                db.execSQL(sql,arrayOf<Any>(start))
                db.rawQuery("SELECT length(ticket) FROM auto_session WHERE slot=1 AND started=?",
                    arrayOf(start.toString())).use { check(!it.moveToFirst() || it.getLong(0)==0L) }
            }
        }
        try {
            invalidate("UPDATE auto_session SET ticket=zeroblob(0) WHERE slot=1 AND started=?")
        } catch (_: RuntimeException) {
            // If UPDATE failed or was silently skipped, remove only this start
            // in a separate transaction before touching any boot preference.
            invalidate("DELETE FROM auto_session WHERE slot=1 AND started=?")
        }
        val cleared=write {
            var clean=true
            if (autoTable("auto_session")) {
                db.execSQL("DELETE FROM auto_session WHERE slot=1 AND started=?",arrayOf<Any>(start))
                clean=db.rawQuery("SELECT 1 FROM auto_session WHERE slot=1 AND started=?",
                    arrayOf(start.toString())).use { !it.moveToFirst() }
            }
            if (autoTable("auto_boot")) {
                db.execSQL("DELETE FROM auto_boot WHERE slot=1 AND started=?",arrayOf<Any>(start))
                clean=clean && db.rawQuery("SELECT 1 FROM auto_boot WHERE slot=1 AND started=?",
                    arrayOf(start.toString())).use { !it.moveToFirst() }
            }
            if (autoTable("auto_window")) {
                db.execSQL("DELETE FROM auto_window WHERE slot=1 AND started=?",arrayOf<Any>(start))
                clean=clean && db.rawQuery("SELECT 1 FROM auto_window WHERE slot=1 AND started=?",
                    arrayOf(start.toString())).use { !it.moveToFirst() }
            }
            if (clean && pendingStop()==start) {
                db.execSQL("DELETE FROM auto_stop WHERE slot=1 AND started=?",arrayOf<Any>(start))
                clean=pendingStop()==null
            }
            clean
        }
        check(cleared)
    }

    /** A cold start requires explicit consent, an earlier boot and the identical active binding. */
    fun bootSession(boot: Int, ticket: ByteArray): Long {
        if (boot<=0 || ticket.isEmpty() || pendingStop()!=null) return 0L
        db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('auto_session','auto_boot')",
            emptyArray<String>()).use { if (!it.moveToFirst() || it.getInt(0)!=2) return 0L }
        return db.rawQuery("""SELECT s.started,s.ticket FROM auto_session s
            JOIN auto_boot b ON b.slot=s.slot AND b.started=s.started
            WHERE s.slot=1 AND typeof(b.started)='integer' AND s.boot<? AND $validAutoRow""",arrayOf(boot.toString())).use {
            if (it.moveToFirst() && MessageDigest.isEqual(ticket,it.getBlob(1))) it.getLong(0) else 0L
        }
    }

    /** A new pairing cannot silently adopt another peer's cursor or frozen packet. */
    fun accepts(scope: String): Boolean = matchesBinding(scope,allowEmpty=true)

    private fun matchesBinding(scope: String,allowEmpty: Boolean): Boolean {
        require(scope.matches(hexDigest))
        return db.rawQuery("""SELECT peer,sender,committed,flight,digest,confirmed,attempt_boot,attempt_elapsed
            FROM sync_state WHERE slot=1""",emptyArray<String>()).use { row ->
            fun integer(i: Int) = row.getType(i)==Cursor.FIELD_TYPE_INTEGER
            if (!row.moveToFirst() || !integer(2)) return@use false
            val committed=row.getLong(2)
            // Only a pristine cursor can take its first binding. Do not repair
            // contradictory state here: there may still be an unanswered batch.
            if (row.isNull(0)) return@use allowEmpty && committed==0L && row.isNull(1) &&
                (3..7).all { row.isNull(it) }
            if (row.getType(0)!=Cursor.FIELD_TYPE_STRING || row.getString(0)!=scope ||
                !integer(1) || row.getLong(1)!=(if (watch) 1L else 0L) || committed<0) return@use false
            if (committed==0L) {
                if (!row.isNull(5)) return@use false
            } else if (!integer(5) || row.getLong(5)<=0) return@use false
            if (!watch) {
                val receipt=if (committed==0L) row.isNull(4) else
                    row.getType(4)==Cursor.FIELD_TYPE_STRING && row.getString(4).matches(hexDigest)
                return@use receipt && row.isNull(3) && row.isNull(6) && row.isNull(7)
            }
            val attempt=if (row.isNull(6)) row.isNull(7) else
                integer(6) && integer(7) && row.getLong(6) in 0L..Int.MAX_VALUE.toLong() && row.getLong(7)>=0
            val flight=row.isNull(3) || (integer(3) && row.getLong(3)>committed &&
                row.getLong(3)-committed<=SyncBatch.DIRECT_LIMIT)
            attempt && flight && row.isNull(4)
        }
    }

    private fun bound(scope: String, sender: Boolean) {
        check(sender == watch)
        check(accepts(scope))
        val role = if (sender) 1 else 0
        db.execSQL("UPDATE sync_state SET peer=?,sender=? WHERE slot=1 AND peer IS NULL",
            arrayOf<Any>(scope,role))
        check(matchesBinding(scope,allowEmpty=false))
    }

    /** Reserve at most one radio attempt across races and process restarts. */
    fun reserve(scope: String, event: Opportunity, power: PowerState, trusted: Boolean): Decision = write {
        if (!trusted) return@write Decision.NO_TRUST
        require(power.boot >= 0 && power.elapsedMs >= 0)
        val since = db.rawQuery("SELECT attempt_boot,attempt_elapsed FROM sync_state WHERE slot=1",
            emptyArray<String>()).use {
            check(it.moveToFirst())
            if (it.isNull(0) || it.getInt(0)!=power.boot) null else power.elapsedMs-it.getLong(1)
        }
        val count = db.rawQuery("SELECT COUNT(*) FROM (SELECT seq FROM sync_pending LIMIT 3)",
            emptyArray<String>()).use { check(it.moveToFirst()); it.getLong(0) }
        val age = db.rawQuery("""SELECT stored FROM transfer_rows
            ORDER BY seq LIMIT 1""", emptyArray<String>()).use {
            if (it.moveToFirst()) System.currentTimeMillis()-it.getLong(0) else 0L
        }
        val result = EventPolicy.decide(count,age,event,trusted,power.percent,power.charging,since)
        if (result==Decision.SEND) {
            bound(scope,true)
            db.execSQL("UPDATE sync_state SET attempt_boot=?,attempt_elapsed=? WHERE slot=1",
                arrayOf<Any>(power.boot,power.elapsedMs))
            db.requireAffected()
        }
        result
    }

    private fun head(limit: Int): SyncBatch {
        val (cursor,flight) = db.rawQuery("SELECT committed,flight FROM sync_state WHERE slot=1",
            emptyArray<String>()).use {
            check(it.moveToFirst())
            it.getLong(0) to if (it.isNull(1)) null else it.getLong(1)
        }
        val rows=mutableListOf<SyncItem>()
        db.rawQuery("""SELECT seq,row_data,id FROM transfer_rows
            WHERE seq<=? ORDER BY seq LIMIT ?""", arrayOf((flight ?: Long.MAX_VALUE).toString(),limit.toString())).use {
            while (it.moveToNext()) {
                check(it.getLong(0)==cursor+rows.size+1)
                val item = SyncItem.decode(it.getString(1))
                check(item.key == it.getString(2))
                rows += item
            }
        }
        return SyncBatch.direct(cursor+1,rows).also {
            check(flight == null || flight == it.last)
        }
    }

    /** Freeze the boundary, so an ACK loss followed by another insertion resends identical bytes. */
    override fun prepare(scope: String): ByteArray = freeze(scope,SyncBatch.LIMIT)
    override fun prepareDirect(scope: String): ByteArray = freeze(scope,SyncBatch.DIRECT_LIMIT)

    private fun freeze(scope: String, limit: Int): ByteArray {
        var prepared: ByteArray?=null
        try {
            return write {
                bound(scope,true)
                val batch=head(limit)
                db.execSQL("UPDATE sync_state SET flight=? WHERE slot=1",arrayOf<Any>(batch.last))
                db.requireAffected()
                batch.bytes().also { prepared=it }
            }
        } catch (failure: Throwable) {
            prepared?.fill(0)
            throw failure
        }
    }

    /** The caller can send the receipt only after endTransaction has returned successfully. */
    override fun receive(scope: String, challenge: ByteArray, payload: ByteArray): ByteArray {
        val batch=SyncBatch.readDirect(payload)
        require(challenge.size==SyncBatch.NONCE)
        val changed=write {
            check(dir.usableSpace > 64L*1024*1024)
            bound(scope,false)
            val fresh=db.rawQuery("SELECT committed,digest FROM sync_state WHERE slot=1",
                emptyArray<String>()).use {
                check(it.moveToFirst())
                batch.isNew(it.getLong(0), if (it.isNull(1)) null else it.getString(1))
            }
            if (fresh) {
                for (row in batch.rows) when (row) {
                    is SyncItem.Reading -> if (insert(row.sample,"sync")) db.requireAffected()
                    is SyncItem.Mark -> receiveMark(db,row)
                    is SyncItem.Activity -> if (storeActivity(db,row.signal,false)) db.requireAffected()
                }
                db.execSQL("UPDATE sync_state SET committed=?,digest=?,confirmed=? WHERE slot=1",
                    arrayOf<Any>(batch.last,batch.fingerprint(),System.currentTimeMillis()))
                db.requireAffected()
            }
            fresh
        }
        // A retransmission needs another receipt, but must not invalidate an unchanged UI.
        if (changed) SyncChanges.committed()
        return batch.receipt(challenge)
    }

    override fun acknowledge(scope: String, challenge: ByteArray, receipt: ByteArray) {
        val ack=write {
            bound(scope,true)
            val batch=head(SyncBatch.DIRECT_LIMIT)
            val hasTail=db.rawQuery("SELECT flight,EXISTS(SELECT 1 FROM sync_pending WHERE seq>sync_state.flight) FROM sync_state WHERE slot=1",emptyArray<String>()).use {
                check(it.moveToFirst() && !it.isNull(0) && it.getLong(0)==batch.last)
                it.getInt(1)!=0
            }
            val expected=batch.receipt(challenge)
            try { check(MessageDigest.isEqual(expected,receipt)) } finally { expected.fill(0) }
            db.execSQL("DELETE FROM sync_pending WHERE seq<=?",arrayOf<Any>(batch.last))
            db.requireAffected(batch.rows.size)
            db.execSQL("UPDATE sync_state SET committed=?,flight=NULL,confirmed=? WHERE slot=1",
                arrayOf<Any>(batch.last,System.currentTimeMillis()))
            db.requireAffected()
            AckSnapshot(batch.last,!hasTail,confirmedRows+batch.rows.size)
        }
        confirmedRows=ack.rows
        observer.latest=ack
        SyncChanges.committed()
    }
}
