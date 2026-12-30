package local.health.checks

import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.*
import javax.net.ssl.SSLEngineResult.HandshakeStatus.*

/** JVM experiment only. No Android app, storage adapter, sockets or Bluetooth dependencies. */
internal class Identity(val certificate: X509Certificate, val managers: Array<KeyManager>)

/** One local authorization. The peer certificate must come from an independent confirmation. */
internal class Binding(private val local: Identity) {
    private var approved: X509Certificate? = null
    private var generation = 0L

    fun confirm(peer: X509Certificate) {
        check(approved == null)
        require(peer != local.certificate && peer.basicConstraints < 0)
        peer.checkValidity()
        approved = peer
        generation++
    }

    fun revoke() {
        generation++
        approved = null
    }

    fun fingerprint(): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(local.certificate.encoded)

    // Only the isolated fixture can inspect both endpoint identities before creating a pipe.
    fun approvalFor(other: Binding): () -> Boolean {
        val epoch = generation
        val expected = other.local.certificate
        check(approved == expected)
        return { generation == epoch && approved == expected }
    }

    fun endpoint(client: Boolean): Endpoint {
        val peer = checkNotNull(approved)
        val current = generation
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("paired", peer)
        }
        val factory = TrustManagerFactory.getInstance("PKIX").apply { init(trust) }
        // Fresh context for each trial, no shared session cache or default trust store.
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(local.managers, factory.trustManagers, null)
        val engine = context.createSSLEngine().apply {
            useClientMode = client
            enabledProtocols = arrayOf("TLSv1.3")
            if (!client) needClientAuth = true
        }
        return Endpoint(engine, peer) { generation == current && approved == peer }
    }
}

internal class Endpoint(
    val engine: SSLEngine,
    private val expected: X509Certificate,
    private val active: () -> Boolean
) {
    fun requirePeer() {
        check(active())
        check(engine.handshakeStatus == NOT_HANDSHAKING && !engine.isInboundDone && !engine.isOutboundDone)
        check(engine.session.protocol == "TLSv1.3")
        expected.checkValidity()
        if (engine.session.peerCertificates.firstOrNull() != expected)
            throw SSLPeerUnverifiedException("Unexpected certificate")
    }
}

/** Two bounded in-memory pipes. No OS connection exists at either end. */
internal class PairTrial(watch: Binding, phone: Binding) {
    private val sender = watch.endpoint(client = true)
    private val receiver = phone.endpoint(client = false)
    private val up = ByteBuffer.allocate(65536)
    private val down = ByteBuffer.allocate(65536)
    private val clear = ByteBuffer.allocate(32768)
    private val empty = ByteBuffer.allocate(0)
    private var ready = false

    private fun advance(engine: SSLEngine, input: ByteBuffer, output: ByteBuffer): Boolean {
        val result = when (engine.handshakeStatus) {
            NEED_TASK -> {
                checkNotNull(engine.delegatedTask).run()
                return true
            }
            NEED_WRAP -> engine.wrap(empty, output)
            NEED_UNWRAP, NEED_UNWRAP_AGAIN, NOT_HANDSHAKING -> {
                if (input.position() == 0 && engine.handshakeStatus != NEED_UNWRAP_AGAIN) return false
                input.flip()
                try {
                    engine.unwrap(input, clear.clear()).also { check(it.bytesProduced() == 0) }
                } finally {
                    input.compact()
                }
            }
            else -> return false
        }
        if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) return false
        if (result.status != SSLEngineResult.Status.OK) throw SSLException("Handshake stopped")
        return true
    }

    fun authenticate() {
        check(!ready)
        sender.engine.beginHandshake()
        receiver.engine.beginHandshake()
        repeat(128) {
            val sent = advance(sender.engine, down, up)
            val received = advance(receiver.engine, up, down)
            if (!sent && !received) {
                check(up.position() == 0 && down.position() == 0)
                sender.requirePeer()
                receiver.requirePeer()
                ready = true
                return
            }
        }
        throw SSLException("Handshake exceeded trial budget")
    }

    fun toPhone(data: ByteArray, mtu: Int) = deliver(sender, receiver, up, data, mtu)
    fun toWatch(data: ByteArray, mtu: Int) = deliver(receiver, sender, down, data, mtu)

    private fun deliver(from: Endpoint, to: Endpoint, wire: ByteBuffer, bytes: ByteArray, mtu: Int): ByteArray {
        check(ready)
        require(bytes.size in 1..12_288)
        from.requirePeer()
        to.requirePeer()
        val data = ByteBuffer.wrap(bytes)
        val sent = from.engine.wrap(data, wire.clear())
        check(sent.status == SSLEngineResult.Status.OK && !data.hasRemaining())
        val record = ByteArray(sent.bytesProduced())
        wire.flip().get(record)
        val input = reassemble(splitRecord(record, mtu), mtu)
        from.requirePeer()
        to.requirePeer()
        val received = to.engine.unwrap(input, clear.clear())
        check(received.status == SSLEngineResult.Status.OK && !input.hasRemaining())
        to.requirePeer()
        return ByteArray(received.bytesProduced()).also { clear.flip().get(it) }
    }

    fun ping() {
        val request = "synthetic-ping".encodeToByteArray()
        val reply = "synthetic-pong".encodeToByteArray()
        check(toPhone(request, 128).contentEquals(request))
        check(toWatch(reply, 128).contentEquals(reply))
    }
}
