package local.health.protocol

import local.health.model.Sample
import local.health.model.ActivityKind
import local.health.model.ActivitySignal
import java.time.ZoneId
import java.util.UUID

enum class MarkKind {
    BEDTIME, READING, AWAKE, CARE, UP, NAP;

    companion object {
        val editable = listOf(BEDTIME, READING, AWAKE, UP, NAP)
    }
}

/** Closed wire format. Never accept arbitrary notes, titles or device-provided commands. */
sealed interface SyncItem {
    val key: String
    fun encode(): String

    data class Reading(val sample: Sample) : SyncItem {
        override fun toString() = "Reading(redacted)"
        override val key get() = sample.id
        override fun encode() = Exchange.encode(sample)
    }

    data class Activity(val signal: ActivitySignal) : SyncItem {
        override fun toString() = "Activity(redacted)"
        override val key get() = signal.key
        override fun encode() = with(signal) { "A1,$session,$boot,$changed,$received,$kind" }
    }

    /** A cancellation references the immutable original, even if both share a packet. */
    data class Mark(val id: String, val kind: MarkKind, val at: Long, val zone: String,
                    val cancelled: Long? = null) : SyncItem {
        override fun toString() = "Mark(redacted)"
        init {
            require(id.length == 36 && UUID.fromString(id).toString() == id)
            require(at > 0 && (cancelled == null || cancelled > 0))
            require(zone.length in 1..96 && runCatching { ZoneId.of(zone).id }.getOrNull() == zone)
        }
        override val key get() = (if (cancelled == null) "M:" else "U:") + id
        override fun encode() = "M1,$id,$kind,$at,$zone,${cancelled ?: ""}"
    }

    companion object {
        fun decode(line: String): SyncItem {
            require(line.length in 1..512)
            if (line.startsWith("A1,")) {
                val f=line.split(',')
                require(f.size==6)
                return Activity(ActivitySignal(f[1],f[2].toInt(),f[3].toLong(),f[4].toLong(),
                    ActivityKind.valueOf(f[5]))).also { require(it.encode()==line) }
            }
            if (!line.startsWith("M1,")) return Reading(Exchange.decode(line))
            val f = line.split(',')
            require(f.size == 6)
            return Mark(f[1], MarkKind.valueOf(f[2]), f[3].toLong(), f[4],
                f[5].takeIf(String::isNotEmpty)?.toLong()).also { require(it.encode() == line) }
        }
    }
}
