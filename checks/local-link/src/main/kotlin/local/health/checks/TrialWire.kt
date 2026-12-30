package local.health.checks

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.Inflater

internal class Channel(val pair: UUID, val session: UUID, val mtu: Int, val compress: Boolean) {
    init { require(mtu in 23..517) }
}

internal class Batch(val sequence: Long, val id: UUID, val created: Long, val body: ByteArray) {
    init { require(sequence > 0 && created > 0 && body.size in 1..TrialWire.MAX_BODY) }
}

/** Synthetic protocol v1. All frames including negotiation travel inside mutually authenticated TLS.
 * SHA-256 binds the receipt to the exact request. It is not a substitute for TLS authentication. */
internal object TrialWire {
    const val MAX_BODY = 10_400
    private const val VERSION = 1
    private const val HELLO = 1
    private const val DATA = 2
    private const val ACK = 3
    private const val PREFIX = 2 + 16 + 16
    private const val METADATA = 8 + 16 + 8 + 1 + 4 + 4 + 32
    private fun ByteBuffer.uuid(v: UUID) = putLong(v.mostSignificantBits).putLong(v.leastSignificantBits)
    private fun ByteBuffer.uuid() = UUID(long,long)
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun frame(channel: Channel, type: Int, size: Int) =
        ByteBuffer.allocate(PREFIX+size).put(VERSION.toByte()).put(type.toByte())
            .uuid(channel.pair).uuid(channel.session)

    private fun read(bytes: ByteArray, type: Int, pair: UUID): ByteBuffer {
        require(bytes.size in PREFIX..(PREFIX+METADATA+MAX_BODY))
        val buffer = ByteBuffer.wrap(bytes)
        require(buffer.get().toInt()==VERSION && buffer.get().toInt()==type && buffer.uuid()==pair)
        return buffer
    }

    fun hello(offer: Channel): ByteArray = frame(offer,HELLO,3)
        .putShort(offer.mtu.toShort()).put(if (offer.compress) 1 else 0).array()

    fun agree(bytes: ByteArray, pair: UUID, localMtu: Int, compression: Boolean): Channel {
        require(bytes.size == PREFIX+3 && localMtu in 23..517)
        val buffer = read(bytes,HELLO,pair)
        val session = buffer.uuid()
        val remote = buffer.short.toInt()
        val flag = buffer.get().toInt()
        require(remote in 23..517 && flag in 0..1)
        return Channel(pair,session,minOf(remote,localMtu),compression && flag==1)
    }

    private fun deflate(body: ByteArray): ByteArray {
        val codec = Deflater(Deflater.BEST_SPEED)
        try {
            codec.setInput(body)
            codec.finish()
            val out = ByteArray(body.size)
            val count = codec.deflate(out)
            return if (codec.finished() && count<body.size) out.copyOf(count) else body
        } finally { codec.end() }
    }

    private fun inflate(data: ByteArray, expected: Int): ByteArray {
        val codec = Inflater()
        try {
            codec.setInput(data)
            val out = ByteArray(expected+1)
            val n = codec.inflate(out)
            require(n == expected && codec.finished() && codec.remaining==0)
            return out.copyOf(n)
        } finally { codec.end() }
    }

    fun data(channel: Channel, batch: Batch): ByteArray {
        val body = batch.body
        val wire = if (channel.compress && body.size>=512) deflate(body) else body
        return frame(channel, DATA, METADATA+wire.size)
            .putLong(batch.sequence).uuid(batch.id).putLong(batch.created)
            .put(if (wire.size < body.size) 1 else 0).putInt(body.size).putInt(wire.size)
            .put(hash(body)).put(wire).array()
    }

    fun decode(channel: Channel, bytes: ByteArray): Batch {
        require(bytes.size > PREFIX+METADATA)
        val buffer = read(bytes,DATA,channel.pair)
        require(buffer.uuid() == channel.session)
        val seq = buffer.long
        val id = buffer.uuid()
        val created = buffer.long
        val flag = buffer.get().toInt()
        val expected = buffer.int
        val length = buffer.int
        require(expected in 1..MAX_BODY && length in 1..expected && buffer.remaining()==length+32)
        require((flag==0 && length==expected) || (flag==1 && channel.compress && length<expected))
        val checksum = ByteArray(32).also { buffer.get(it) }
        val payload = ByteArray(length).also { buffer.get(it) }
        val body = if (flag==1) inflate(payload,expected) else payload
        require(hash(body).contentEquals(checksum))
        return Batch(seq,id,created,body)
    }

    fun receipt(channel: Channel, request: ByteArray): ByteArray =
        frame(channel,ACK,32).put(hash(request)).array()

    fun verifyReceipt(channel: Channel, request: ByteArray, response: ByteArray) {
        require(response.contentEquals(receipt(channel,request)))
    }
}
