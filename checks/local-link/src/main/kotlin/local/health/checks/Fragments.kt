package local.health.checks

import java.nio.ByteBuffer

/** Fixture: one TLS record in flight. Length + index + count cost six bytes per fragment. */
private const val HEADER = 6
private const val RECORD_LIMIT = 16_384

internal fun splitRecord(record: ByteArray, mtu: Int): List<ByteArray> {
    require(mtu in 23..517 && record.size in 1..RECORD_LIMIT)
    val part = mtu - HEADER
    val count = (record.size + part - 1) / part
    return List(count) { index ->
        val from = index * part
        val length = minOf(part,record.size-from)
        ByteBuffer.allocate(HEADER+length).putShort(record.size.toShort())
            .putShort(index.toShort()).putShort(count.toShort()).put(record,from,length).array()
    }
}

internal fun reassemble(parts: List<ByteArray>, mtu: Int): ByteBuffer {
    require(mtu in 23..517 && parts.size in 1..1024)
    val size = mtu - HEADER
    var buffer: ByteBuffer? = null
    for ((index,part) in parts.withIndex()) {
        require(part.size in HEADER+1..mtu)
        val input = ByteBuffer.wrap(part)
        val total = input.short.toInt()
        require(total in 1..RECORD_LIMIT && input.short.toInt() == index)
        require(input.short.toInt() == parts.size && parts.size == (total+size-1)/size)
        val out = buffer ?: ByteBuffer.allocate(total).also { buffer=it }
        require(total == out.capacity() && input.remaining() == minOf(out.remaining(),size))
        out.put(input)
    }
    return checkNotNull(buffer).also { require(!it.hasRemaining()) }.flip()
}
