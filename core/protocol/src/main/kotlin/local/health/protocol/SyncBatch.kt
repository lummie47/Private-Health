package local.health.protocol

import local.health.model.Sample
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Only for an authenticated, pinned channel. The digest is a receipt, never authentication. */
class SyncBatch private constructor(val first: Long, val rows: List<SyncItem>) {
    val last: Long = Math.addExact(first, rows.size.toLong()-1)

    fun bytes(): ByteArray {
        val out = ByteBuffer.allocate(13 + rows.size * 514)
        val version = when {
            rows.size > LIMIT -> DIRECT
            rows.any { it is SyncItem.Activity } -> WITH_ACTIVITY
            rows.any { it is SyncItem.Mark } -> WITH_MARKS
            else -> MAGIC
        }
        try {
            out.putInt(version).putLong(first).put(rows.size.toByte())
            for (row in rows) {
                val line = row.encode().encodeToByteArray()
                try {
                    require(line.size in 1..512 && SyncItem.decode(line.decodeToString()) == row)
                    out.putShort(line.size.toShort()).put(line)
                } finally { line.fill(0) }
            }
            return out.array().copyOf(out.position())
        } finally { out.array().fill(0) }
    }

    private inline fun <T> withBytes(use: (ByteArray) -> T): T {
        val raw = bytes()
        try { return use(raw) } finally { raw.fill(0) }
    }

    fun receipt(challenge: ByteArray): ByteArray {
        require(challenge.size == NONCE)
        return withBytes { MessageDigest.getInstance("SHA-256").apply { update(challenge) }.digest(it) }
    }

    fun fingerprint(): String = withBytes { MessageDigest.getInstance("SHA-256").digest(it).toHexString() }

    fun isNew(committed: Long, previous: String?): Boolean {
        require(committed >= 0)
        if (last == committed) {
            require(previous == fingerprint())
            return false
        }
        require(first > committed && first-1 == committed)
        return true
    }

    companion object {
        const val NONCE = 16
        const val LIMIT = 8
        const val DIRECT_LIMIT = 32
        const val MAX_BYTES = 13 + LIMIT * 514
        const val DIRECT_BYTES = 13 + DIRECT_LIMIT * 514
        private const val MAGIC = 0x50485301
        private const val WITH_MARKS = 0x50485302
        private const val WITH_ACTIVITY = 0x50485303
        private const val DIRECT = 0x50485304

        fun of(first: Long, rows: List<Sample>) = fromItems(first, rows.map { SyncItem.Reading(it) })

        fun fromItems(first: Long, rows: List<SyncItem>): SyncBatch {
            require(rows.size<=LIMIT)
            return direct(first,rows)
        }

        /** A previously frozen prefix retains its original encoding, including short batches. */
        fun direct(first: Long, rows: List<SyncItem>): SyncBatch {
            require(first > 0 && rows.size in 1..DIRECT_LIMIT && rows.distinctBy { it.key }.size == rows.size)
            for ((i, mark) in rows.withIndex()) if (mark is SyncItem.Mark && mark.cancelled != null) {
                val original = rows.indexOfFirst { it.key == "M:" + mark.id }
                require(original == -1 || (original < i && rows[original] == mark.copy(cancelled = null)))
            }
            return SyncBatch(first, rows.toList())
        }

        fun read(raw: ByteArray): SyncBatch = decode(raw,false)
        fun readDirect(raw: ByteArray): SyncBatch = decode(raw,true)

        private fun decode(raw: ByteArray, wide: Boolean): SyncBatch {
            require(raw.size in 13..(if (wide) DIRECT_BYTES else MAX_BYTES))
            val input = ByteBuffer.wrap(raw)
            val version = input.int
            require(version in MAGIC..WITH_ACTIVITY || wide && version==DIRECT)
            val first = input.long
            val n = input.get().toInt()
            require(if (version==DIRECT) n in (LIMIT+1)..DIRECT_LIMIT else n in 1..LIMIT)
            val rows = List(n) {
                require(input.remaining() >= 2)
                val size = input.short.toInt()
                require(size in 1..512 && input.remaining() >= size)
                val bytes = ByteArray(size).also { input.get(it) }
                try { SyncItem.decode(bytes.decodeToString(throwOnInvalidSequence = true)) }
                finally { bytes.fill(0) }
            }
            require(!input.hasRemaining())
            return direct(first, rows).also { batch -> batch.withBytes { require(it.contentEquals(raw)) } }
        }
    }
}

enum class Opportunity { INSERT, POWER, READY }
enum class Decision { EMPTY, NO_TRUST, LOW_POWER, COOLDOWN, BATCHING, SEND, POWER_UNKNOWN }

/** No timers. Waiting for more data never registers a wake-up. */
object EventPolicy {
    const val MIN_ROWS = 3
    const val QUIET_MS = 15 * 60_000L
    const val POWER_QUIET_MS = 60_000L

    /** A missing reading is not a flat battery. Neither permits starting a radio. */
    fun powerIssue(battery: Int): Decision? = when (battery) {
        in 21..100 -> null
        in 0..20 -> Decision.LOW_POWER
        else -> Decision.POWER_UNKNOWN
    }

    fun decide(pending: Long, ageMs: Long, event: Opportunity, trusted: Boolean,
               battery: Int, charging: Boolean, sinceAttempt: Long?): Decision = when {
        pending <= 0 -> Decision.EMPTY
        !trusted -> Decision.NO_TRUST
        else -> powerIssue(battery) ?: when {
            sinceAttempt != null && sinceAttempt < (if (charging) POWER_QUIET_MS else QUIET_MS) -> Decision.COOLDOWN
            pending < MIN_ROWS && !charging && event != Opportunity.READY && ageMs < QUIET_MS -> Decision.BATCHING
            else -> Decision.SEND
        }
    }
}
