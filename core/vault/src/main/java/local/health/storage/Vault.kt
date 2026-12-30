package local.health.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.Reader
import java.io.Writer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import local.health.model.*
import local.health.protocol.*
import net.zetetic.database.sqlcipher.SQLiteDatabase

internal fun insertObservation(db: SQLiteDatabase, s: Sample, origin: String): Boolean {
    val row = Exchange.encode(s)
    val previous = db.rawQuery("SELECT row_data FROM observations WHERE id=?", arrayOf(s.id)).use {
        if (it.moveToFirst()) Exchange.decode(it.getString(0)) else null
    }
    if (previous != null) {
        // A repeated delivery can have a different wall clock estimate.
        check(previous == s || (origin == "local" && previous == s.copy(
            startMs = previous.startMs, endMs = previous.endMs, receivedMs = previous.receivedMs)))
        return false
    }
    check(Exchange.decode(row) == s)
    db.execSQL("INSERT INTO observations VALUES(?,?,?,?,?,?,?)",
        arrayOf<Any>(s.id, s.metric.name, s.endMs, s.quality.name, row, origin, System.currentTimeMillis()))
    return true
}

private const val alias = "health.v1"
private fun passphrase(context: Context, existing: Boolean): ByteArray {
    val wrapped = AtomicFile(File(context.noBackupFilesDir, "key.v1"))
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    if (wrapped.baseFile.exists()) {
        val blob = wrapped.readFully()
        check(blob.size == 72)
        val key = store.getKey(alias, null) as SecretKey
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }
    check(!existing)
    val key = store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
    }.generateKey()
    cipher.init(Cipher.ENCRYPT_MODE, key)
    check(cipher.iv.size == 12)
    val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val secret = Base64.encode(random, Base64.NO_WRAP)
    random.fill(0)
    try {
        val blob = cipher.iv + cipher.doFinal(secret)
        val output = wrapped.startWrite()
        try {
            output.write(blob)
            wrapped.finishWrite(output)
        } catch (e: Exception) {
            wrapped.failWrite(output)
            throw e
        }
        check(wrapped.readFully().contentEquals(blob))
        return secret
    } catch (e: Exception) {
        secret.fill(0)
        throw e
    }
}

typealias QuickKind = MarkKind
data class QuickMark(val id: String, val kind: QuickKind, val at: Long, val zone: String) {
    override fun toString() = "QuickMark(redacted)"
}
enum class QueueWait { EMPTY, UNKNOWN, FUTURE, RECENT, WEEK }

data class QueueInfo(val count: Long, val oldest: Long?, val confirmed: Long?,
                     val committed: Long, val frozen: Long, val queuedAt: Long?) {
    override fun toString() = "QueueInfo(redacted)"
    val batches: Long get() = SyncSchedule.batches(count, frozen)
    fun waitAt(now: Long): QueueWait = when {
        count == 0L -> QueueWait.EMPTY
        queuedAt == null || queuedAt <= 0L || now <= 0L -> QueueWait.UNKNOWN
        queuedAt > now -> QueueWait.FUTURE
        now - queuedAt >= 7 * 86_400_000L -> QueueWait.WEEK
        else -> QueueWait.RECENT
    }
}
data class QueueCounts(val heart: Long, val reliable: Long, val steps: Long) {
    override fun toString() = "QueueCounts(redacted)"
}
data class History(val total: Long, val heart: Sample?, val steps: Sample?) {
    override fun toString() = "History(redacted)"
}
data class ManualInterval(val id: String, val start: Long, val end: Long, val state: String,
                          val created: Long, val zone: String, val batch: String = id, val undone: Long? = null) {
    override fun toString() = "ManualInterval(redacted)"
}

class Vault private constructor(context: Context) {
    private val watch = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH)
    private val dir = context.noBackupFilesDir
    private val db: SQLiteDatabase
    val namespace: String

    init {
        System.loadLibrary("sqlcipher")
        val file = File(dir, "health.db")
        val key = passphrase(context, file.exists())
        db = try {
            SQLiteDatabase.openOrCreateDatabase(file, key, null) { _, _ ->
                throw IllegalStateException("Encrypted database unavailable")
            }
        } finally { key.fill(0) }
        try {
            db.rawQuery("PRAGMA cipher_version", emptyArray<String>()).use { check(it.moveToFirst() && it.getString(0).isNotBlank()) }
            db.execSQL("PRAGMA synchronous=FULL")
            transaction {
                initializeSchema(db,watch)
            }
            namespace = db.rawQuery("SELECT namespace FROM meta", emptyArray<String>()).use {
                check(it.moveToFirst())
                it.getString(0)
            }
        } catch (e: Exception) {
            db.close()
            throw e
        }
    }

    val notebook by lazy { Notebook(db) }

    private fun <T> transaction(body: () -> T): T = db.writeTransaction(body)

    private fun insert(s: Sample, origin: String): Boolean = insertObservation(db,s,origin)

    val sync by lazy { SyncQueue(db, dir, watch, ::insert) }

    @Synchronized fun passivePlan(): PassivePlan? {
        check(watch)
        return db.rawQuery("SELECT plan FROM passive_plan WHERE slot=1",emptyArray<String>()).use {
            if (it.moveToFirst()) PassivePlan.decode(it.getString(0)) else null
        }
    }

    @Synchronized fun setPassivePlan(plan: PassivePlan?) = transaction {
        check(watch)
        db.execSQL("DELETE FROM passive_plan")
        if (plan != null) db.execSQL("INSERT INTO passive_plan VALUES(1,?)", arrayOf<Any>(plan.encode()))
    }

    @Synchronized fun activitySession(boot: Int? = null) = transaction {
        check(watch)
        db.execSQL("DELETE FROM activity_session")
        if (boot!=null) {
            require(boot>=0)
            db.execSQL("INSERT INTO activity_session VALUES(?,?,?)",
                arrayOf<Any>(UUID.randomUUID().toString(),boot,System.currentTimeMillis()))
        }
    }

    @Synchronized fun saveActivity(boot: Int, changed: Long, kind: ActivityKind) = transaction {
        check(watch)
        db.rawQuery("SELECT id FROM activity_session WHERE boot=? AND since<=?",
            arrayOf(boot.toString(),changed.toString())).use { c ->
            c.moveToFirst() && storeActivity(db,ActivitySignal(c.getString(0),boot,changed,
                System.currentTimeMillis(),kind),true)
        }
    }.also { if (it) SyncChanges.committed() }

    @Synchronized fun previewRemoval(from: Long, until: Long): RemovalPreview {
        check(!watch)
        return HistoryRemoval(db).preview(from,until)
    }

    @Synchronized fun confirmRemoval(plan: RemovalPreview): Long {
        check(!watch)
        return HistoryRemoval(db).applyRemoval(plan).also { SyncChanges.committed() }
    }

    @Synchronized fun erasePhoneReadingsAndJournal() {
        check(!watch)
        transaction {
            check(sync.status().pending==0L)
            eraseReadings(db,null)
        }
        SyncChanges.committed()
    }

    @Synchronized fun eraseWatchReadings(boot:Int):Boolean {
        check(watch)
        val erased=transaction {
            if (sync.status().pending!=0L) return@transaction false
            eraseReadings(db,MeasurementCutoff(boot,android.os.SystemClock.elapsedRealtime()))
            true
        }
        if (erased) SyncChanges.committed()
        return erased
    }

    @Synchronized fun writeArchive(out: java.io.OutputStream, password: ByteArray): Int = try {
        check(!watch && verifyPages())
        PortableHistory(db,dir).write(out,password)
    } finally { password.fill(0) }

    @Synchronized fun readArchive(input: java.io.InputStream, password: ByteArray, restore: Boolean): Int = try {
        check(!watch && verifyPages())
        PortableHistory(db,dir).load(input,password,restore).also {
            if (restore) SyncChanges.committed()
        }
    } finally { password.fill(0) }

    @Synchronized fun writeWatchCopy(out: java.io.OutputStream, password: ByteArray): Int = try {
        check(watch && verifyPages())
        WatchHistory(db,dir).write(out,password)
    } finally { password.fill(0) }

    @Synchronized fun requireWatchRestoreTarget() {
        check(watch)
        WatchHistory(db,dir).requireEmptyTarget()
    }

    @Synchronized fun restoreWatchCopy(input: java.io.InputStream, password: ByteArray): Int = try {
        check(watch && verifyPages())
        WatchHistory(db,dir).load(input,password,true)
    } finally { password.fill(0) }

    /** Dispatch only a committed change. A duplicate or rollback must never wake the radio. */
    @JvmOverloads fun enqueue(rows: List<Sample>, onChange: Runnable? = null): Int {
        val added = append(rows)
        if (added > 0) {
            SyncChanges.committed()
            onChange?.run()
        }
        return added
    }

    @Synchronized private fun append(rows: List<Sample>): Int = transaction {
        check(dir.usableSpace > 32L * 1024 * 1024)
        val boundary=if (watch) cutoff(db) else null
        rows.count { (boundary==null || boundary.accepts(it)) && insert(it, "local") }
    }

    @Synchronized fun importCsv(input: Reader): Int = transaction {
        check(dir.usableSpace > 64L * 1024 * 1024)
        var added = 0
        Exchange.read(input) { if (insert(it, "csv")) added++ }
        added
    }

    fun queue(): QueueInfo {
        check(watch)
        return watchQueue(db)
    }

    /** The CSV source is retained history, independent of delivery or its acknowledgement. */
    fun hasObservations(): Boolean = db.rawQuery(
        "SELECT EXISTS(SELECT 1 FROM observations)", emptyArray<String>()
    ).use {
        check(it.moveToFirst())
        it.getInt(0) != 0
    }

    /** Count observations only. Never return sensor values, identifiers or individual times. */
    fun counts(from: Long = 0, until: Long = Long.MAX_VALUE, atWrite: Boolean = false): QueueCounts {
        require(from in 0 until until)
        val column = if (atWrite) "stored" else "measured"
        return db.rawQuery(
            """SELECT COUNT(CASE WHEN metric='HR' THEN 1 END),
               COUNT(CASE WHEN metric='HR' AND quality='VALID' THEN 1 END),
               COUNT(CASE WHEN metric IN ('STEPS','STEPS_DAILY') THEN 1 END)
               FROM observations WHERE origin='local' AND $column>=? AND $column<?""",
            arrayOf(from.toString(), until.toString())
        ).use {
            check(it.moveToFirst())
            QueueCounts(it.getLong(0), it.getLong(1), it.getLong(2))
        }
    }

    fun verifyPages(): Boolean {
        db.rawQuery("PRAGMA cipher_integrity_check", emptyArray<String>()).use {
            if (it.moveToFirst()) return false
        }
        return db.rawQuery("PRAGMA quick_check", emptyArray<String>()).use {
            it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()
        }
    }

    private fun query(where: String, args: Array<String>, limit: Int): List<Sample> =
        db.rawQuery("SELECT row_data FROM observations $where ORDER BY measured DESC,id DESC LIMIT $limit", args).use { c ->
            buildList { while (c.moveToNext()) add(Exchange.decode(c.getString(0))) }
        }

    fun observations() = ObservationHistory(db)

    /** One indexed, bounded read on the collection screen. Never infer absence from a partial scan. */
    fun passiveHour(boot: Int, elapsed: Long, wall: Long): local.health.model.PassiveHour? {
        check(watch)
        val hour=local.health.model.PassiveHour(boot,elapsed)
        val from=wall-minOf(elapsed,3_600_000L)
        return db.rawQuery("""SELECT row_data FROM observations
            WHERE measured>=? AND measured<=? AND origin='local'
            AND metric IN ('HR','STEPS','STEPS_DAILY') AND instr(row_data,',WearHealthServices,passive,')>0
            ORDER BY measured DESC LIMIT 4097""",arrayOf(from.toString(),wall.toString())).use { c ->
            if (c.count>4096) return@use null
            while (c.moveToNext()) hour.accept(Exchange.decode(c.getString(0)))
            hour
        }
    }

    fun scanTrend(series: Series, from: Long, until: Long, visit: (Sample) -> Unit) =
        observations().scanTrend(series,from,until,visit)

    /** Bounded indexed lookups only. No queue scan or hydration of recent history on the watch. */
    @Synchronized fun latestToday(from: Long, until: Long): Pair<Sample?,Sample?> {
        require(from < until)
        fun last(metric: Metric, quality: Quality) = query(
            "WHERE metric=? AND quality=? AND measured>=? AND measured<?",
            arrayOf(metric.name, quality.name, from.toString(), until.toString()), 1).firstOrNull()
        return last(Metric.HR, Quality.VALID) to last(Metric.STEPS_DAILY, Quality.UNKNOWN)
    }

    @Synchronized fun history(today: Long, tomorrow: Long): History {
        val (heart, steps) = latestToday(today, tomorrow)
        val total=db.rawQuery("SELECT COUNT(*) FROM observations",emptyArray<String>()).use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        return History(total, heart, steps)
    }

    val nightBook by lazy { NightBook(db,this,watch) }
    @Synchronized fun markNow(kind: QuickKind) = nightBook.markNow(kind)
    @Synchronized fun undoMark(id: String) = nightBook.undoMark(id)
    fun recentMarks() = nightBook.recentMarks()
    fun cutoffMinutes() = nightBook.cutoffMinutes()
    fun sleep(from: Long, until: Long, includeUndone: Boolean = false) =
        nightBook.sleep(from,until,includeUndone)
    fun marks(from: Long, until: Long) = nightBook.marks(from,until)

    fun exportEdits(out: Writer): Int = HistoryReports(db).exportEdits(out)

    fun exportCsv(out: Writer): Int = HistoryReports(db).exportCsv(out)

    companion object {
        private var instance: Vault? = null
        @Synchronized fun open(context: Context): Vault =
            instance ?: Vault(context.applicationContext).also { instance = it }
    }
}

private fun <T> SQLiteDatabase.writeTransaction(body: () -> T): T {
    beginTransaction()
    return try { body().also { setTransactionSuccessful() } }
    finally { endTransaction() }
}

/** All night edits share the vault's existing write lock and SQLCipher transaction. */
class NightBook internal constructor(private val db: SQLiteDatabase, private val gate: Any, private val watch: Boolean) {
    private fun <T> transaction(body: () -> T): T = synchronized(gate) { db.writeTransaction(body) }

    /** The right boundary can close a suggestion. Null means overflow, never an empty night.
     * Do not turn a partial result into suggestions or swallow read/decode errors. */
    fun activitySignals(from: Long, until: Long): List<ActivitySignal>? =
        db.rawQuery("""SELECT body FROM activity_signals WHERE changed>=? AND changed<=?
            ORDER BY changed LIMIT 4097""",arrayOf(from.toString(),until.toString())).use { c ->
            if (c.count>4096) return@use null
            buildList { while (c.moveToNext()) add((SyncItem.decode(c.getString(0)) as SyncItem.Activity).signal) }
        }

    // An intention or an event has no inferred end, duration or sleep state.
    fun markNow(kind: QuickKind): QuickMark = transaction {
        require(kind in QuickKind.editable)
        val mark = QuickMark(UUID.randomUUID().toString(),kind,System.currentTimeMillis(),
            java.time.ZoneId.systemDefault().id)
        db.execSQL("INSERT INTO quick_marks(id,kind,at_ms,zone) VALUES(?,?,?,?)",
            arrayOf<Any>(mark.id,mark.kind.name,mark.at,mark.zone))
        mark
    }.also { if (watch) SyncChanges.committed() }

    fun undoMark(id: String) = transaction {
        db.compileStatement("UPDATE quick_marks SET undone=? WHERE id=? AND undone IS NULL").use {
            it.bindLong(1,System.currentTimeMillis())
            it.bindString(2,id)
            it.executeUpdateDelete()
        }
    }.also { if (watch && it>0) SyncChanges.committed() }

    fun recentMarks(): List<QuickMark> = db.rawQuery(
        "SELECT id,kind,at_ms,zone FROM quick_marks WHERE undone IS NULL ORDER BY seq DESC LIMIT 20",
        emptyArray<String>()).use { c ->
        buildList {
            while (c.moveToNext()) add(QuickMark(c.getString(0),QuickKind.valueOf(c.getString(1)),
                c.getLong(2),c.getString(3)))
        }
    }

    fun cutoffMinutes(): Int = db.rawQuery("SELECT cutoff FROM meta",emptyArray<String>()).use {
        check(it.moveToFirst())
        it.getInt(0).also { m -> check(m in 0..1439) }
    }

    fun setCutoff(minutes: Int) = transaction {
        require(minutes in 0..1439)
        db.execSQL("UPDATE meta SET cutoff=?", arrayOf<Any>(minutes))
    }

    /** Compare against the displayed revision inside the write transaction. */
    fun applySleep(from: Long, until: Long, expected: List<String>,
                                 entries: List<ManualInterval>, cutoff: Int) = transaction {
        require(entries.isNotEmpty())
        check(cutoffMinutes()==cutoff && sleep(from,until).map { it.id } == expected)
        val batch = UUID.randomUUID().toString()
        for (edit in entries) {
            require(from <= edit.start && edit.start < edit.end && edit.end <= minOf(until,edit.created))
            require(edit.state in setOf("ASLEEP","AWAKE","READING","CARE","UNKNOWN"))
            require(edit.zone in java.time.ZoneId.getAvailableZoneIds() || edit.zone.matches(Regex("GMT[+-][0-9:]+")))
            require(UUID.fromString(edit.id).toString() == edit.id)
            db.execSQL("INSERT INTO manual_sleep(id,start,end,state,created,zone,batch) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(edit.id,edit.start,edit.end,edit.state,edit.created,edit.zone,batch))
        }
    }

    fun undoSleepGroup(from: Long, until: Long, expected: List<String>, batch: String, cutoff: Int) = transaction {
        check(cutoffMinutes()==cutoff)
        val active = sleep(from,until)
        check(active.map { it.id } == expected && active.lastOrNull()?.batch == batch)
        // A later timezone or boundary change must never undo data outside the visible window.
        db.rawQuery("SELECT MIN(start),MAX(end) FROM manual_sleep WHERE COALESCE(batch,id)=? AND undone IS NULL",
            arrayOf(batch)).use {
            check(it.moveToFirst() && !it.isNull(0) && it.getLong(0) >= from && it.getLong(1) <= until)
        }
        db.execSQL("UPDATE manual_sleep SET undone=? WHERE COALESCE(batch,id)=? AND undone IS NULL",
            arrayOf<Any>(System.currentTimeMillis(),batch))
    }

    fun sleep(from: Long, until: Long, includeUndone: Boolean = false): List<ManualInterval> {
        val filter = if (includeUndone) "" else "AND undone IS NULL"
        return db.rawQuery(
            "SELECT id,start,end,state,created,zone,COALESCE(batch,id),undone FROM manual_sleep WHERE start<? AND end>? $filter ORDER BY seq",
            arrayOf(until.toString(),from.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(ManualInterval(c.getString(0), c.getLong(1), c.getLong(2),
                    c.getString(3),c.getLong(4),c.getString(5),c.getString(6),if (c.isNull(7)) null else c.getLong(7)))
            }
        }
    }

    fun marks(from: Long, until: Long): List<QuickMark> = db.rawQuery(
        "SELECT id,kind,at_ms,zone FROM quick_marks WHERE at_ms>=? AND at_ms<? AND undone IS NULL ORDER BY at_ms DESC,seq DESC",
        arrayOf(from.toString(),until.toString())).use { c ->
        buildList { while (c.moveToNext()) add(QuickMark(c.getString(0),QuickKind.valueOf(c.getString(1)),
            c.getLong(2),c.getString(3))) }
    }
}

// Sample time and local queue time are independent, especially after an archive restore.
internal fun watchQueue(db: SQLiteDatabase): QueueInfo = db.rawQuery("""SELECT pending,confirmed,committed,flight,
    firstSeq,lastSeq,(SELECT seq FROM sqlite_sequence WHERE name='sync_pending'),oldest,known,
    (SELECT queued_ms FROM sync_pending ORDER BY seq LIMIT 1)
    FROM sync_state CROSS JOIN (SELECT COUNT(*) pending,MIN(seq) firstSeq,MAX(seq) lastSeq,
        MIN(measured) oldest,COUNT(measured) known FROM transfer_rows) WHERE slot=1""", emptyArray<String>()).use {
    check(it.moveToFirst())
    val state=it.queueStatus(true)
    check(it.getLong(8)==state.pending)
    val oldest=if (state.pending==0L) null else {
        check(it.getType(7)==android.database.Cursor.FIELD_TYPE_INTEGER)
        it.getLong(7)
    }
    val queued=if (it.getType(9)==android.database.Cursor.FIELD_TYPE_INTEGER) it.getLong(9) else null
    QueueInfo(state.pending,oldest,state.confirmed,state.committed,state.frozen,queued)
}

// Keep existing sequence numbers, frozen batches and wire bytes. Never backdate a legacy row.
private val queueTimeSchema = listOf(
    """ALTER TABLE sync_pending ADD COLUMN queued_ms INTEGER""",
    """DROP TRIGGER sync_enqueue""",
    """CREATE TRIGGER sync_enqueue AFTER INSERT ON observations WHEN NEW.origin='local'
       BEGIN INSERT INTO sync_pending(id,queued_ms) VALUES(NEW.id,
       strftime('%s','now')*1000 + substr(strftime('%f','now'),4,3)); END""",
    """DROP TRIGGER mark_enqueue""",
    """CREATE TRIGGER mark_enqueue AFTER INSERT ON sync_mark_out
       BEGIN INSERT INTO sync_pending(id,queued_ms) VALUES(NEW.id,
       strftime('%s','now')*1000 + substr(strftime('%f','now'),4,3)); END"""
)

/** Called within a transaction for both fresh stores and migrations. */
internal fun initializeSchema(db: SQLiteDatabase, watch: Boolean) {
    when (db.version) {
        0 -> {
            db.execSQL("CREATE TABLE meta (namespace TEXT NOT NULL)")
            db.execSQL("INSERT INTO meta VALUES (?)", arrayOf(UUID.randomUUID().toString()))
            db.execSQL("""CREATE TABLE observations (
                id TEXT PRIMARY KEY NOT NULL, metric TEXT NOT NULL, measured INTEGER NOT NULL,
                quality TEXT NOT NULL, row_data TEXT NOT NULL, origin TEXT NOT NULL,
                stored INTEGER NOT NULL)""")
            db.execSQL("CREATE INDEX metric_time ON observations(metric,measured)")
            db.execSQL("CREATE INDEX history_time ON observations(measured)")
            db.version = 1
        }
        1, 2, 3, 4, 5, 6, 7, 8, 9 -> Unit
        10 -> check(watch)
        else -> error("Unsupported schema")
    }
    if (db.version == 1) {
        db.execSQL("""CREATE TABLE manual_sleep (
            seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, start INTEGER NOT NULL,
            end INTEGER NOT NULL, state TEXT NOT NULL, created INTEGER NOT NULL,
            zone TEXT NOT NULL, undone INTEGER, CHECK(end > start))""")
        db.execSQL("CREATE INDEX edits_time ON manual_sleep(start,end)")
        db.version = 2
    }
    if (db.version == 2) {
        db.execSQL("""CREATE TABLE quick_marks (
            seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, kind TEXT NOT NULL,
            at_ms INTEGER NOT NULL, zone TEXT NOT NULL, undone INTEGER,
            CHECK(kind IN ('BEDTIME','READING','AWAKE','CARE','UP','NAP')))""")
        db.version = 3
    }
    if (db.version == 3) {
        db.execSQL("ALTER TABLE manual_sleep ADD COLUMN batch TEXT")
        db.execSQL("ALTER TABLE meta ADD COLUMN cutoff INTEGER NOT NULL DEFAULT 720")
        db.version = 4
    }
    if (db.version == 4) {
        db.execSQL("""CREATE TABLE notebook (
            seq INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, item TEXT NOT NULL,
            day TEXT NOT NULL, body TEXT NOT NULL, created INTEGER NOT NULL,
            CHECK(kind IN ('journal','event')), CHECK(kind!='journal' OR item=day))""")
        db.execSQL("CREATE INDEX notebook_item ON notebook(kind,item,seq)")
        db.version = 5
    }
    if (db.version == 5) {
        for (statement in syncSchema) db.execSQL(statement)
        db.version = 6
    }
    if (db.version == 6) {
        for (statement in markSchema) db.execSQL(statement)
        if (watch) for (statement in watchMarkSchema) db.execSQL(statement)
        db.version = 7
    }
    if (db.version == 7) {
        for (statement in activitySchema) db.execSQL(statement)
        db.version=8
    }
    if (db.version == 8) {
        if (watch) db.execSQL("CREATE TABLE passive_plan(slot INTEGER PRIMARY KEY CHECK(slot=1), plan TEXT NOT NULL)")
        db.version=9
    }
    if (watch && db.version == 9) {
        for (statement in queueTimeSchema) db.execSQL(statement)
        db.version=10
    }
    if (watch) db.execSQL(cutoffTable)
}
