package local.health.checks

import java.nio.file.Path
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.UUID
import local.health.model.*
import local.health.protocol.*

internal const val ROW_LIMIT = 20

/** Only test-generated rows, no reader for device files. */
internal fun syntheticRow(index: Int): Sample {
    require(index>=0)
    val tick = 1_000L+((index.toLong()+1)/2)*300_000L
    val time = 1_700_000_000_000L+tick
    val kind = if (index%2==0) Metric.HR else Metric.STEPS_DAILY
    val heart = kind==Metric.HR
    return Sample(observationId("fixture",1,kind,tick,tick),kind,
        if (heart) 72.0 else (index%576).toDouble(), if (heart) Quality.VALID else Quality.UNKNOWN,
        time,time,time+2,1,tick,tick, if (heart) "ACCURACY_HIGH" else "UNSPECIFIED")
}

internal fun payload(rows: List<Sample>): ByteArray {
    require(rows.size in 1..ROW_LIMIT && rows.distinctBy { it.id }.size==rows.size)
    return rows.joinToString("\n") { Exchange.encode(it) }.encodeToByteArray()
}

/** Test-only disposable databases. One independent file per role, retained across simulated restarts. */
internal class TrialStore(file: Path, val pair: UUID, val watch: Boolean, credentials: ByteArray) : AutoCloseable {
    private val db = DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath())
    init {
        try {
            db.createStatement().use {
                it.execute("PRAGMA synchronous=FULL")
                it.execute("PRAGMA foreign_keys=ON")
            }
            atomic {
                sql("CREATE TABLE IF NOT EXISTS pairing(singleton INTEGER PRIMARY KEY CHECK(singleton=1), pair TEXT, watch INTEGER, credentials BLOB)")
                sql("INSERT OR IGNORE INTO pairing VALUES(1,?,?,?)",pair.toString(),if (watch) 1 else 0,credentials)
                check(number("SELECT count(*) FROM pairing WHERE pair=? AND watch=? AND credentials=?",
                    pair.toString(),if (watch) 1 else 0,credentials)==1L)
                sql("""CREATE TABLE IF NOT EXISTS batches(
                    seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, created INTEGER NOT NULL,
                    body BLOB NOT NULL, acknowledged INTEGER NOT NULL CHECK(acknowledged IN (0,1)))""")
                sql("""CREATE TABLE IF NOT EXISTS records(
                    ordinal INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, line TEXT NOT NULL,
                    batch INTEGER, queued INTEGER NOT NULL)""")
                sql("CREATE INDEX IF NOT EXISTS pending ON records(batch,ordinal)")
            }
        } catch (e: Exception) { db.close(); throw e }
    }

    private fun statement(sql: String, args: Array<out Any>) = db.prepareStatement(sql).apply {
        args.forEachIndexed { index,arg ->
            if (arg is ByteArray) setBytes(index+1,arg) else setObject(index+1,arg)
        }
    }
    private fun sql(query: String,vararg args: Any) = statement(query,args).use { it.executeUpdate() }
    private fun number(query: String,vararg args: Any): Long = statement(query,args).use { q ->
        q.executeQuery().use { c -> check(c.next()); c.getLong(1) }
    }
    private fun <T> atomic(block: ()->T): T {
        check(db.autoCommit)
        db.autoCommit=false
        try {
            val result = block()
            db.commit()
            return result
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally { db.autoCommit=true }
    }

    val count get() = number("SELECT COUNT(*) FROM records")
    val confirmed get() = number("SELECT COUNT(*) FROM batches WHERE acknowledged=1")
    private val pendingFilter = "batch IS NULL OR batch IN (SELECT seq FROM batches WHERE acknowledged=0)"
    val pending get() = number("SELECT COUNT(*) FROM records WHERE $pendingFilter")
    fun oldestAge(now: Long): Long? {
        if (pending==0L) return null
        return (now-number("SELECT MIN(queued) FROM records WHERE $pendingFilter")).takeIf { it>=0 }
    }

    fun enqueue(range: IntRange, now: Long) = atomic {
        check(watch)
        for (i in range) {
            val row=syntheticRow(i)
            val line=Exchange.encode(row)
            sql("INSERT OR IGNORE INTO records(id,line,queued) VALUES(?,?,?)",row.id,line,now)
            check(number("SELECT count(*) FROM records WHERE id=? AND line=?",row.id,line)==1L)
        }
    }

    private fun load(q: PreparedStatement): Batch? = q.use {
        it.executeQuery().use { c ->
            if (!c.next()) null else Batch(c.getLong(1),UUID.fromString(c.getString(2)),c.getLong(3),c.getBytes(4))
        }
    }
    private fun remember(batch: Batch, delivered: Boolean) {
        sql("INSERT INTO batches VALUES(?,?,?,?,?)",batch.sequence,batch.id.toString(),
            batch.created,batch.body,if (delivered) 1 else 0)
    }
    private fun next() = number("SELECT COALESCE(MAX(seq),0)+1 FROM batches")
    private fun same(batch: Batch, delivered: Boolean) = number(
        "SELECT count(*) FROM batches WHERE seq=? AND id=? AND created=? AND body=? AND acknowledged=?",
        batch.sequence,batch.id.toString(),batch.created,batch.body,if (delivered) 1 else 0)==1L

    fun reserve(now: Long): Batch? = atomic {
        check(watch)
        load(db.prepareStatement("SELECT seq,id,created,body FROM batches WHERE acknowledged=0 ORDER BY seq LIMIT 1"))
            ?.let { return@atomic it }
        val rows=db.createStatement().use { s ->
            s.executeQuery("SELECT line FROM records WHERE batch IS NULL ORDER BY ordinal LIMIT $ROW_LIMIT").use { c ->
                buildList { while (c.next()) add(Exchange.decode(c.getString(1))) }
            }
        }
        if (rows.isEmpty()) return@atomic null
        val batch=Batch(next(),UUID.randomUUID(),now,payload(rows))
        remember(batch,false)
        rows.forEach { check(sql("UPDATE records SET batch=? WHERE id=? AND batch IS NULL",batch.sequence,it.id)==1) }
        batch
    }

    fun receive(channel: Channel, request: ByteArray, beforeCommit: ()->Unit = {}): ByteArray {
        check(!watch && channel.pair==pair)
        val batch=TrialWire.decode(channel,request)
        atomic {
            // Exact redelivery is idempotent. Sequence reuse with different content fails closed.
            if (same(batch,true)) return@atomic
            require(batch.sequence==next())
            val lines=batch.body.decodeToString(throwOnInvalidSequence=true).split('\n',limit=ROW_LIMIT+1)
            require(lines.size in 1..ROW_LIMIT)
            val seen=mutableSetOf<String>()
            for (line in lines) {
                val row=Exchange.decode(line)
                require(seen.add(row.id))
                sql("INSERT OR IGNORE INTO records(id,line,batch,queued) VALUES(?,?,?,?)",
                    row.id,line,batch.sequence,batch.created)
                require(number("SELECT COUNT(*) FROM records WHERE id=? AND line=?",row.id,line)==1L)
            }
            remember(batch,true)
            beforeCommit()
        }
        // The only successful path to an ACK is after db.commit() returns.
        return TrialWire.receipt(channel,request)
    }

    fun accept(channel: Channel, request: ByteArray, receipt: ByteArray) {
        check(watch && channel.pair==pair)
        TrialWire.verifyReceipt(channel,request,receipt)
        val batch=TrialWire.decode(channel,request)
        atomic {
            require(same(batch,false))
            check(sql("UPDATE batches SET acknowledged=1 WHERE seq=? AND acknowledged=0",batch.sequence)==1)
        }
    }

    override fun close() = db.close()
}
