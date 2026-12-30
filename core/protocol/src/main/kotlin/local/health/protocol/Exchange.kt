package local.health.protocol

import local.health.model.*
import java.io.Reader
import java.time.Instant
import java.security.MessageDigest

/** Stable across deliveries of one observation. The random namespace never leaves the watch. */
fun observationId(namespace: String, boot: Int, metric: Metric, start: Long, end: Long,
                  mode: Acquisition = Acquisition.PASSIVE): String {
    val prefix = if (mode == Acquisition.PASSIVE) namespace else "$namespace/${mode.code}"
    val input = "$prefix/$boot/$metric/$start/$end".toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(input).toHexString()
}

/** Closed schema with no user text. Reject unknown versions and partial records. */
object Exchange {
    const val header = "schema,record_id,timestamp_utc,start_utc,received_utc,metric,value,unit,quality,accuracy,source,mode,sdk,boot,elapsed_start_ms,elapsed_end_ms"
    const val maxRows = 50_000

    fun encode(s: Sample): String = with(s) {
        listOf("1", id, Instant.ofEpochMilli(endMs), Instant.ofEpochMilli(startMs),
            Instant.ofEpochMilli(receivedMs), metric, value ?: "", metric.unit, quality,
            accuracy, "WearHealthServices", acquisition.code, "1.1.0", boot, elapsedStart, elapsedEnd)
            .joinToString(",")
    }

    fun decode(line: String): Sample {
        require(line.length <= 512)
        val f = line.split(',')
        require(f.size == 16)
        fun instant(index: Int) = Instant.parse(f[index]).toEpochMilli()
        val sample = Sample(f[1], Metric.valueOf(f[5]), f[6].takeIf(String::isNotEmpty)?.toDouble(),
            Quality.valueOf(f[8]), instant(3), instant(2), instant(4), f[13].toInt(),
            f[14].toLong(), f[15].toLong(), f[9], requireNotNull(Acquisition.entries.find { it.code == f[11] }))
        require(encode(sample) == line)
        with(sample) {
            require(endMs - startMs == elapsedEnd - elapsedStart)
            if (metric == Metric.HR) {
                require(startMs == endMs && quality == hrQuality(value ?: Double.NaN, accuracy))
            } else {
                require(accuracy == "UNSPECIFIED" && quality == Quality.UNKNOWN)
                val count = requireNotNull(value)
                require(count in 0.0..9007199254740991.0 && (metric.activityTotal || count % 1.0 == 0.0))
            }
        }
        return sample
    }

    fun read(reader: Reader, accept: (Sample) -> Unit): Int {
        val input = reader.buffered()
        val line = StringBuilder()
        var lines = 0
        while (true) {
            val ch = input.read()
            if (ch < 0) break
            if (ch == 13) {
                require(input.read() == 10)
                if (lines == 0) require(line.toString() == header)
                else {
                    require(lines <= maxRows)
                    accept(decode(line.toString()))
                }
                line.setLength(0)
                lines++
            } else {
                require(ch in 32..126 && line.length < 512)
                line.append(ch.toChar())
            }
        }
        require(line.isEmpty() && lines > 1)
        return lines - 1
    }
}
