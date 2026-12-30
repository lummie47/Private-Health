package local.health.checks

import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import kotlin.io.path.createTempDirectory
import local.health.direct.WindowTrial
import local.health.link.QueueFlow
import local.health.link.SecurePipe
import local.health.model.*
import local.health.protocol.*
import local.health.storage.SyncSession
import local.health.watch.PassiveBoot
import local.health.watch.PassiveCollector
import local.health.watch.passiveAccess
import local.health.watch.heartPermission
import local.health.watch.backgroundPermission
import local.health.watch.configure
import local.health.watch.restorePassive
import local.health.watch.reviewPassiveAccess
import androidx.health.services.client.data.*
import android.Manifest.permission.ACTIVITY_RECOGNITION
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Two independent TLS engines, no sockets. Only the durable storage port is in memory. */
class DirectStreamTest {
    private class Endpoint {
        val key: PrivateKey
        val certificate: X509Certificate
        val pin: ByteArray

        init {
            val dir = createTempDirectory().toFile()
            val file = File(dir, "identity.p12")
            try {
                val process = ProcessBuilder(File(System.getProperty("java.home"),"bin/keytool").path,
                    "-genkeypair","-storetype","PKCS12","-keyalg","EC","-groupname","secp256r1",
                    "-sigalg","SHA256withECDSA","-alias","probe","-keystore",file.path,
                    "-storepass","temporary","-dname","CN=Probe","-validity","1")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                check(process.waitFor() == 0)
                val store = KeyStore.getInstance("PKCS12")
                val password = "temporary".toCharArray()
                file.inputStream().use { store.load(it,password) }
                key = store.getKey("probe",password) as PrivateKey
                certificate = store.getCertificate("probe") as X509Certificate
                pin = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
            } finally {
                file.delete()
                check(dir.delete())
            }
        }
    }

    private companion object {
        val watch by lazy { Endpoint() }
        val phone by lazy { Endpoint() }
        val scope = "a".repeat(64)
    }

    internal class Memory(val input: List<SyncItem> = emptyList()) : SyncSession.Storage {
        var wide=false
        val received = mutableListOf<SyncItem>()
        var prepared = 0
        private var confirmed = 0
        private var fingerprint: String? = null
        private var flight: SyncBatch? = null
        var afterCount: (Long) -> Unit = {}
        // Model reopening only the durable fields. Do not retain session state or callbacks.
        fun reopened(arrivals: List<SyncItem> = emptyList()): Memory {
            val next=Memory((input+arrivals).map { SyncItem.decode(it.encode()) })
            next.wide=wide
            next.received.addAll(received.map { SyncItem.decode(it.encode()) })
            next.confirmed=confirmed
            next.fingerprint=fingerprint
            next.flight=flight?.let {
                val encoded=it.bytes()
                try { SyncBatch.readDirect(encoded) } finally { encoded.fill(0) }
            }
            return next
        }
        override fun pendingCount() = (input.size - confirmed).toLong().also(afterCount)
        override fun committedCount() = received.size.toLong().also(afterCount)
        override fun prepare(scope: String): ByteArray = freeze(SyncBatch.LIMIT)
        override fun prepareDirect(scope: String): ByteArray =
            freeze(if (wide) SyncBatch.DIRECT_LIMIT else SyncBatch.LIMIT)
        private fun freeze(limit: Int): ByteArray {
            prepared++
            val batch = flight ?: SyncBatch.direct(confirmed+1L,input.subList(confirmed,minOf(input.size,confirmed+limit)))
            flight = batch
            return batch.bytes()
        }
        override fun receive(scope: String, challenge: ByteArray, payload: ByteArray): ByteArray {
            val batch = SyncBatch.readDirect(payload)
            if (batch.isNew(committedCount(),fingerprint)) {
                received.addAll(batch.rows)
                fingerprint = batch.fingerprint()
            }
            return batch.receipt(challenge)
        }
        override fun acknowledge(scope: String, challenge: ByteArray, receipt: ByteArray) {
            val batch = checkNotNull(flight)
            check(MessageDigest.isEqual(batch.receipt(challenge),receipt))
            confirmed = batch.last.toInt()
            flight = null
        }
    }

    private val mark = SyncItem.Mark("11111111-2222-4333-8444-555555555555",MarkKind.AWAKE,1000,"UTC")
    private val rows = listOf(mark,mark.copy(cancelled=1100),
        SyncItem.Activity(ActivitySignal("11111111-2222-4333-8444-555555555556",1,1000,1200,ActivityKind.ASLEEP))) +
        (1L..22L).map { n ->
            SyncItem.Reading(Sample(observationId("fixture",1,Metric.HR,n,n),Metric.HR,72.0,
                Quality.VALID,1000+n,1000+n,2000,1,n,n,"ACCURACY_HIGH"))
        }
    private val sink = Memory()
    private var trusted = true
    private var senderTrust: () -> String? = { if (trusted) scope else null }
    private var receiverTrust: () -> String? = { scope }

    private fun exchange(source: Memory, receiver: Memory = sink, frame: Int = 128,
                         budget: java.util.function.LongSupplier? = null,
                         modernPhone: Boolean = budget!=null, sent: (Int) -> Unit = {},
                         report: ((Boolean,Boolean)->Unit)? = null, powered: Boolean = false,
                         cut: () -> Boolean = { false }): QueueFlow {
        val tx = if (budget!=null) SyncSession.direct(false,source,scope,{ senderTrust() },budget)
            else SyncSession(false,source,scope,{ senderTrust() },true)
        val rx = if (modernPhone) SyncSession.direct(true,receiver,scope,{ receiverTrust() },{44000L})
            else SyncSession(true,receiver,scope,{ receiverTrust() },true)
        if (report!=null) {
            tx.observeProgress(powered) { report(false,it) }
            rx.observeProgress(false) { report(true,it) }
        }
        val out = QueueFlow(tx)
        val incoming = QueueFlow(rx)
        val client = SecurePipe(true,watch.key,watch.certificate,phone.pin,null,out)
        val server = SecurePipe(false,phone.key,phone.certificate,watch.pin,null,incoming)
        repeat(2000) {
            server.accept(client.next(frame).also { sent(it.size) })
            if (cut()) return incoming
            client.accept(server.next(if (frame==SecurePipe.COMPACT) frame else 243))
            if (server.success() && client.success()) {
                assertEquals(out.packets(),incoming.packets())
                return incoming
            }
        }
        error("Exchange did not finish")
    }

    private fun series(size: Int) = (1L..size.toLong()).map { n ->
        SyncItem.Reading(Sample(observationId("synthetic",1,Metric.HR,n,n),Metric.HR,60.0+n%45,
            Quality.VALID,1700000000000L+n,1700000000000L+n,1700001000000L,1,n,n,"ACCURACY_HIGH"))
    }

    @Test fun restoredListenerDeliversOnlyCommittedObservationsAcrossLostReceipt() = runBlocking {
        val collector=PassiveCollector()
        val startup=PassiveBoot(collector.prefs,passiveAccess)
        collector.permissions+=setOf(heartPermission,backgroundPermission,ACTIVITY_RECOGNITION)
        collector.configure(true,resume=true)
        fun batch(second:Int,status:SensorStatus=SensorStatus.ACCURACY_HIGH) {
            val t=Duration.ofSeconds(second.toLong())
            collector.onNewDataPointsReceived(DataPointContainer().apply {
                put(DataType.HEART_RATE_BPM,listOf(Pulse(t,73.0,HeartRateAccuracy(status))))
                put(DataType.STEPS_DAILY,listOf(IntervalDataPoint(Duration.ZERO,t,second.toLong())))
            })
        }
        fun saved()=collector.vault.rows.values.map { SyncItem.Reading(it) }
        batch(1)
        val original=saved()
        assertEquals(2,original.size)
        val sender=Memory(original).apply { wide=true }
        val recipient=Memory()
        // Phone committed just before losing contact. The watch has no receipt yet.
        exchange(sender,recipient,243,{35000L}) { recipient.received.size==original.size }
        assertEquals(2L,sender.pendingCount())
        collector.boot=2
        collector.monitor.installed=null
        startup.prepare(2) { true }
        batch(60)
        assertEquals(original,saved())
        collector.restorePassive(checkNotNull(startup.claim(2,2)))
        // Identical elapsed times from different boots must not collide.
        repeat(2) {
            batch(1)
            batch(2,SensorStatus.NO_CONTACT)
            for (second in 20 downTo 3) batch(second)
        }
        assertEquals(42,saved().size)
        val current=PassiveHour(2,90000L)
        collector.vault.rows.values.forEach(current::accept)
        assertTrue(current.steps && current.contactLost)
        assertEquals(19,current.count)
        collector.permissions-=backgroundPermission
        collector.reviewPassiveAccess()
        batch(21)
        collector.permissions+=backgroundPermission
        batch(22)
        assertEquals(42,saved().size)
        // Restore the subscription explicitly. Existing observations must survive.
        collector.configure(true,resume=true)
        batch(23)
        val expected=saved()
        assertEquals(44,expected.size)
        val next=sender.reopened(expected.drop(original.size))
        val phoneStore=recipient.reopened()
        val receipt=exchange(next,phoneStore,243,{35000L})
        assertEquals(1,receipt.duplicates())
        assertEquals(0L,next.pendingCount())
        assertEquals(expected,phoneStore.received)
        assertEquals(expected,saved())
    }

    @Test fun directUpgradeResendsShortFrozenHeadThenDrainsLargeBatches() {
        val input=series(964)
        for (frame in listOf(128,243,480)) {
            val source=Memory(input.take(8))
            val phone=Memory()
            exchange(source,phone,frame,{35000L}) { phone.received.size==8 }
            val upgraded=source.reopened(input.drop(8)).apply { wide=true }
            val result=exchange(upgraded,phone,frame,{35000L},powered=true,report={_,_->})
            assertEquals(1,result.duplicates())
            assertEquals(31,result.packets())
            assertEquals(input,phone.received)
            assertEquals(0L,upgraded.pendingCount())
        }
    }

    @Test fun lostWideReceiptAfterReopenDoesNotAbsorbArrivalsOrChangeData() {
        for (cut in listOf(9,31,32,33,64,96,129)) {
            val input=series(cut+17)
            val tx=Memory(input.take(cut)).apply { wide=true }
            val rx=Memory()
            exchange(tx,rx,243,{35000L}) { rx.received.size==cut }
            val retry=tx.reopened(input.drop(cut))
            val restored=rx.reopened()
            assertEquals(cut-((cut-1)/32)*32L,retry.pendingCount()-17)
            assertEquals(1,exchange(retry,restored,243,{35000L}).duplicates())
            assertEquals(0L,retry.pendingCount())
            assertEquals(input,restored.received)
        }
    }

    @Test fun directDayOnBatteryWithBurstsMissedWindowsAndReceiptLoss() {
        // Deterministic stress profile, not a sensor frequency or a physical energy measurement.
        val all=series(48*240+2*320)
        val input=mutableListOf<SyncItem>()
        val source=Memory(input).apply { wide=true }
        val target=Memory()
        var duplicated=0
        var high=0L
        var drains=0
        repeat(48) { slot ->
            val count=if (slot==7 || slot==29) 560 else 240
            input.addAll(all.subList(input.size,input.size+count))
            high=maxOf(high,source.pendingCount())
            if (slot==8 || slot==9 || slot==30) return@repeat
            val tx=WindowTrial(false)
            val rx=WindowTrial(true)
            senderTrust=tx.open(scope)
            receiverTrust=rx.open(scope)
            tx.advance(6000)
            rx.advance(8500)
            val before=target.received.size
            val result=exchange(source,target,243,{tx.remaining()},report={ phone,tail ->
                assertFalse(tail)
                if (phone) { tx.advance(1750); rx.advance(1750) }
            }) { slot==16 && target.received.size>=before+64 }
            duplicated+=result.duplicates()
            if (source.pendingCount()==0L) drains++
            assertTrue(tx.remaining()>0)
        }
        assertEquals(1,duplicated)
        assertEquals(0L,source.pendingCount())
        assertEquals(all,target.received)
        println("Synthetic day: ${all.size} ordered rows, 48 slots, 3 misses, 1 lost ACK, peak=$high, drained=$drains")
    }

    @Test fun compareFramingForEqualBacklogs() {
        val input=series(256)
        val results=listOf(false,true).map { wide ->
            val source=Memory(input).apply { this.wide=wide }
            val target=Memory()
            var bytes=0
            val session=exchange(source,target,243,{35000L},sent={bytes+=it})
            assertEquals(input,target.received)
            assertEquals(0L,source.pendingCount())
            session.packets() to bytes
        }
        assertEquals(listOf(32,8),results.map { it.first })
        assertTrue(results[1].second < results[0].second)
        println("Synthetic 256 rows at 243: packets and outgoing bytes $results")
    }

    @Test fun authenticatedProgressDrainsBacklogInTheSameStreamOnlyOnPower() {
        val input=series(97)
        for (powered in listOf(false,true)) {
            val source=Memory(input)
            val target=Memory()
            val progress=mutableMapOf<Boolean,Boolean>()
            val tx=WindowTrial(false)
            val rx=WindowTrial(true)
            senderTrust=tx.open(scope)
            receiverTrust=rx.open(scope)
            tx.external(powered)
            tx.advance(25500)
            rx.advance(28500)
            val result=exchange(source,target,243,{tx.remaining()},powered=powered,report={ phone,follow ->
                if (phone) { tx.advance(2500); rx.advance(2500) }
                (if (phone) rx else tx).confirmed(follow)
                progress[phone]=follow
            })
            assertEquals(mapOf(true to false,false to false),progress)
            assertEquals(if (powered) 13 else 3,result.packets())
            assertEquals(if (powered) 0L else 73L,source.pendingCount())
            assertEquals(if (powered) input else input.take(24),target.received)
        }
    }

    @Test fun powerRemovalDuringExtendedTransferKeepsTheUnacknowledgedBatch() {
        val input=series(155)
        val source=Memory(input)
        val tx=WindowTrial(false)
        senderTrust=tx.open(scope)
        tx.external(true)
        tx.advance(25500)
        assertThrows(SSLException::class.java) {
            exchange(source,sink,243,{tx.remaining()},powered=true,report={phone,tail ->
                if (phone) {
                    tx.advance(2500)
                    if (sink.received.size>=64) tx.external(false)
                } else tx.confirmed(tail)
            })
        }
        assertEquals(0L,tx.remaining())
        assertEquals(99L,source.pendingCount())
        senderTrust=tx.replace(scope)
        val retry=exchange(source,sink,243,{tx.remaining()})
        assertEquals(1,retry.duplicates())
        assertEquals(input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun chargingUsesTheOriginalByteLimitAcrossLargeOutboxes() {
        val input=series(1601)
        val source=Memory(input)
        val first=exchange(source,sink,243,{35000L},powered=true,report={_,_->})
        assertTrue(first.packets() in 65..192)
        assertEquals(1601L-8L*first.packets(),source.pendingCount())
        var rounds=1
        while (source.pendingCount()>0L) {
            assertTrue(++rounds<=4)
            exchange(source,sink,243,{35000L},powered=true,report={_,_->})
        }
        assertEquals(input,sink.received)
    }

    @Test fun threeChargingSlotsRecoverALateReceiptLossWithArrivals() {
        val input=series(2305)
        var source=Memory(input.take(2235))
        var target=Memory()
        var duplicates=0
        repeat(3) { slot ->
            val tx=WindowTrial(false)
            val rx=WindowTrial(true)
            senderTrust=tx.open(scope)
            receiverTrust=rx.open(scope)
            tx.external(true)
            tx.advance(6000)
            rx.advance(9000)
            val exchange=exchange(source,target,243,{tx.remaining()},powered=true,report={ phone,tail ->
                if (phone) { tx.advance(1100); rx.advance(1100) }
                (if (phone) rx else tx).confirmed(tail)
            }) { slot==0 && target.received.size==1024 }
            duplicates+=exchange.duplicates()
            if (slot==0) {
                assertEquals(1024,target.received.size)
                assertEquals(1219L,source.pendingCount())
            }
            assertEquals(input.take(target.received.size),target.received)
            if (slot<2) {
                assertTrue(source.pendingCount()>0)
                val next=2235+35*slot
                source=source.reopened(input.subList(next,next+35))
                target=target.reopened()
            }
        }
        assertEquals(1,duplicates)
        assertEquals(input,target.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun aLostFirstAckCannotAuthorizeAWatchContinuation() {
        val source=Memory(series(25))
        var senderHints=0
        exchange(source,sink,243,{35000L},powered=true,report={phone,_ -> if (!phone) senderHints++ }) {
            sink.received.size==8
        }
        assertEquals(0,senderHints)
        assertEquals(25L,source.pendingCount())
        val hints=mutableMapOf<Boolean,Boolean>()
        val result=exchange(source,sink,243,{35000L},powered=true,report={phone,follow->hints[phone]=follow})
        assertEquals(1,result.duplicates())
        assertEquals(mapOf(true to false,false to false),hints)
        assertEquals(0L,source.pendingCount())
        assertEquals(series(25),sink.received)
    }

    @Test fun directDrainsBacklogWithFewerTlsBytesAndAcceptsOldWatches() {
        val input=series(193)
        val old=Memory(input)
        val oldPhone=Memory()
        var oldBytes=0
        var sessions=0
        while (old.pendingCount()>0) {
            assertTrue(++sessions<=9)
            exchange(old,oldPhone,243,modernPhone=true,sent={oldBytes+=it})
        }
        assertEquals(9,sessions)
        assertEquals(input,oldPhone.received)
        for (frame in listOf(128,243,480)) {
            val source=Memory(input)
            val target=Memory()
            var bytes=0
            val result=exchange(source,target,frame,{35000L},sent={bytes+=it})
            assertEquals(25,result.packets())
            assertEquals(input,target.received)
            assertEquals(0L,source.pendingCount())
            assertTrue(bytes<oldBytes)
            if (frame==243) println("Synthetic 193 rows / frame 243 / outgoing TLS frames incl. headers, bytes: legacy=$oldBytes direct=$bytes")
        }
    }

    @Test fun directKeepsFrozenPacketAfterLostReceiptAcrossReopenAndRevocation() {
        val input=series(97)
        for (cutAt in listOf(8,24,32,64,96,97)) {
            val source=Memory(input)
            val target=Memory()
            exchange(source,target,243,{35000L}) { target.received.size==cutAt }
            assertEquals(97L-(cutAt-1)/8*8,source.pendingCount())
            val later=listOf(mark)
            val reopened=source.reopened(later)
            val recovered=target.reopened()
            trusted=false
            assertThrows(SSLException::class.java) { exchange(reopened,recovered,128,{35000L}) }
            trusted=true
            val result=exchange(reopened,recovered,128,{35000L})
            assertEquals(1,result.duplicates())
            assertEquals(input+later,recovered.received)
            assertEquals(0L,reopened.pendingCount())
        }
    }

    @Test fun directStopsBeforeDeadlineAndPacketLimitWithoutDiscardingTheTail() {
        val input=series(545)
        val source=Memory(input)
        var left=9500L
        var replies=0
        val slow=exchange(source,sink,243,{left}) {
            if (sink.received.size>replies) { replies=sink.received.size; left-=2500L }
            false
        }
        assertEquals(3,slow.packets())
        assertEquals(521L,source.pendingCount())
        assertEquals(64,exchange(source,sink,243,{35000L}).packets())
        assertEquals(9L,source.pendingCount())
        assertEquals(2,exchange(source,sink,243,{35000L}).packets())
        assertEquals(0L,source.pendingCount())
        assertEquals(input,sink.received)
    }

    @Test fun directRejectsTruncatedOversizedOrTrailingPackedDataBeforeStorage() {
        val raw=SyncBatch.fromItems(1,series(8)).bytes()
        fun packed(input: ByteArray) = java.io.ByteArrayOutputStream().also {
            java.util.zip.DeflaterOutputStream(it).use { stream -> stream.write(input) }
        }.toByteArray()
        val good=packed(raw)
        for (invalid in listOf(good.copyOf(good.size-1),good+0.toByte(),packed(ByteArray(SyncBatch.DIRECT_BYTES+1)))) {
            val session=SyncSession.direct(true,sink,scope,{scope},{44000L})
            val nonce=session.start()
            val message=java.nio.ByteBuffer.allocate(4+nonce.size+invalid.size)
                .putInt(invalid.size or (1 shl 30)).put(nonce).put(invalid).array()
            assertThrows(SSLException::class.java) { message.forEach { session.receive(it) } }
            assertTrue(sink.received.isEmpty())
            assertTrue(bytes(session,"buffer").all { it==0.toByte() })
        }
    }

    // Read only the JVM fixture's own byte arrays, never a TLS provider or Android internals.
    private fun bytes(owner: Any, name: String): ByteArray {
        val value = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        return if (value is java.nio.ByteBuffer) value.array() else value as ByteArray
    }

    @Test fun closingAnIncompleteBatchClearsPlaintextAndDoesNotAdvanceTheQueue() {
        val session = SyncSession(true,sink,scope,{ scope },true)
        val nonce = session.start()
        val raw = SyncBatch.fromItems(1,rows.take(2)).bytes()
        val chunk = java.nio.ByteBuffer.allocate(4+nonce.size+raw.size).putInt(raw.size).put(nonce).put(raw)
        for (byte in chunk.array().dropLast(1)) assertNull(session.receive(byte))
        val input = bytes(session,"buffer")
        val challenge = bytes(session,"nonce")
        assertTrue(input.any { it!=0.toByte() })
        session.close()
        session.close()
        assertTrue(input.all { it==0.toByte() } && challenge.all { it==0.toByte() })
        assertThrows(SSLException::class.java) { session.receive(raw.last()) }
        assertThrows(SSLException::class.java) { session.start() }
        assertFalse(session.finished())
        assertTrue(sink.received.isEmpty())
    }

    @Test fun preparedBytesAreClearedEvenWhenTheGrantEndsBeforeSend() {
        val source = Memory(rows.take(2))
        val raw = source.prepare(scope)
        val storage = object : SyncSession.Storage by source {
            override fun prepare(scope: String) = raw.also { trusted=false }
        }
        val session = SyncSession(false,storage,scope,{ senderTrust() },true)
        session.start()
        assertThrows(SSLException::class.java) {
            repeat(SyncBatch.NONCE) { session.receive(7) }
        }
        assertTrue(raw.all { it==0.toByte() })
        assertTrue(bytes(session,"nonce").all { it==0.toByte() })
        assertTrue(bytes(session,"buffer").all { it==0.toByte() })
        assertEquals(2L,source.pendingCount())
        trusted=true
        exchange(source)
        assertEquals(source.input,sink.received)
    }

    @Test fun clearBuffersAreEmptyAfterEveryTlsFragmentAndCloseRejectsFurtherFrames() {
        val source = Memory(rows.take(11))
        val outbound = SyncSession(false,source,scope,{ scope },true)
        val inbound = SyncSession(true,sink,scope,{ scope },true)
        val client = SecurePipe(true,watch.key,watch.certificate,phone.pin,null,QueueFlow(outbound))
        val server = SecurePipe(false,phone.key,phone.certificate,watch.pin,null,QueueFlow(inbound))
        var frames=0
        while (sink.received.isEmpty()) {
            check(++frames<500)
            server.accept(client.next(128))
            if (sink.received.isEmpty()) client.accept(server.next(128))
            for (endpoint in listOf(client,server))
                assertTrue(bytes(endpoint,"clear").all { it==0.toByte() })
        }
        assertEquals(8,sink.received.size)
        server.close()
        server.close()
        assertFalse(server.success())
        assertThrows(SSLException::class.java) { server.next() }
        assertThrows(SSLException::class.java) { client.accept(byteArrayOf(2)) }
        for (session in listOf(outbound,inbound)) {
            assertTrue(bytes(session,"nonce").all { it==0.toByte() })
            assertTrue(bytes(session,"buffer").all { it==0.toByte() })
            assertThrows(SSLException::class.java) { session.receive(0) }
        }
        assertEquals(11L,source.pendingCount())
        assertEquals(1,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
    }

    @Test fun expiredPhoneWindowKeepsReceiptPrivateUntilFreshSession() {
        val phoneWindow = WindowTrial(true)
        receiverTrust = phoneWindow.open(scope)
        val source = Memory(rows.take(11))
        sink.afterCount = { if (it == 8L) phoneWindow.sleepToDeadline() }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(rows.take(8),sink.received)
        assertEquals(11L,source.pendingCount())
        sink.afterCount = {}
        val previous = receiverTrust
        receiverTrust = phoneWindow.replace(scope)
        assertNull(previous())
        assertEquals(1,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun delayedReceiptCannotUseReplacementWatchWindow() {
        val watchWindow = WindowTrial(false)
        senderTrust = watchWindow.open(scope)
        val source = Memory(rows.take(11))
        var replacement: (() -> String?)? = null
        assertThrows(SSLException::class.java) {
            exchange(source) {
                if (sink.received.size==8 && replacement==null)
                    replacement = watchWindow.replace(scope)
                false
            }
        }
        assertNull(senderTrust())
        assertEquals(scope,checkNotNull(replacement).invoke())
        assertEquals(rows.take(8),sink.received)
        assertEquals(11L,source.pendingCount())
        senderTrust = checkNotNull(replacement)
        assertEquals(1,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun oldReceiptAfterTwoReplacementsCannotTouchTheNextBatch() {
        val source = Memory(rows)
        val sending = WindowTrial(false)
        val receiving = WindowTrial(true)
        val oldSender = sending.open(scope)
        val oldReceiver = receiving.open(scope)
        val outgoing = QueueFlow(SyncSession(false,source,scope,{ oldSender() },true))
        val incoming = QueueFlow(SyncSession(true,sink,scope,{ oldReceiver() },true))
        val client = SecurePipe(true,watch.key,watch.certificate,phone.pin,null,outgoing)
        val server = SecurePipe(false,phone.key,phone.certificate,watch.pin,null,incoming)
        var frames = 0
        while (sink.received.isEmpty()) {
            check(++frames<=500)
            server.accept(client.next(128))
            if (sink.received.isEmpty()) client.accept(server.next(128))
        }
        assertEquals(rows.take(8),sink.received)
        assertEquals(25L,source.pendingCount())
        val missedSender = sending.replace(scope)
        val missedReceiver = receiving.replace(scope)
        sending.sleepToDeadline()
        receiving.sleepToDeadline()
        senderTrust = sending.replace(scope)
        receiverTrust = receiving.replace(scope)
        for (old in listOf(oldSender,oldReceiver,missedSender,missedReceiver)) assertNull(old())
        assertEquals(1,exchange(source).duplicates())
        assertEquals(rows.take(24),sink.received)
        assertEquals(1L,source.pendingCount())
        // Keep the new last packet in flight while the old connection delivers its delayed reply.
        val last = source.prepare(scope)
        assertThrows(SSLException::class.java) {
            repeat(32) { client.accept(server.next(128)) }
        }
        assertArrayEquals(last,source.prepare(scope))
        assertEquals(1L,source.pendingCount())
        assertEquals(0,exchange(source).duplicates())
        assertEquals(rows,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun expiredWatchWindowDoesNotReleasePreparedBatch() {
        val watchWindow = WindowTrial(false)
        senderTrust = watchWindow.open(scope)
        val source = Memory(rows.take(11))
        source.afterCount = { watchWindow.sleepToDeadline() }
        assertThrows(SSLException::class.java) { exchange(source) }
        source.afterCount = {}
        assertEquals(1,source.prepared)
        assertTrue(sink.received.isEmpty())
        assertEquals(11L,source.pendingCount())
        senderTrust = watchWindow.replace(scope)
        assertEquals(0,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun unexpectedKeyOnEitherSideCannotAccessStorage() {
        val other = Endpoint()
        for (wrongPhone in listOf(true,false)) {
            val source = Memory(rows.take(8))
            val out = QueueFlow(SyncSession(false,source,scope,{ scope },true))
            val incoming = QueueFlow(SyncSession(true,sink,scope,{ scope },true))
            val client = SecurePipe(true,watch.key,watch.certificate,if (wrongPhone) other.pin else phone.pin,null,out)
            val server = SecurePipe(false,phone.key,phone.certificate,if (wrongPhone) watch.pin else other.pin,null,incoming)
            assertThrows(SSLException::class.java) {
                repeat(100) {
                    server.accept(client.next(128))
                    client.accept(server.next(243))
                }
            }
            assertTrue(if (wrongPhone) client.wrongKey() else server.wrongKey())
            assertFalse(server.success() || client.success())
            assertEquals(0,source.prepared)
            assertEquals(8L,source.pendingCount())
            assertEquals(0L,sink.committedCount())
        }
    }

    @Test fun lostReceiptAndFreshSession() {
        val source = Memory(rows.take(19))
        exchange(source) { sink.committedCount() == 8L }
        assertEquals(19L,source.pendingCount())
        val result = exchange(source)
        assertEquals(3,result.packets())
        assertEquals(1,result.duplicates())
        assertEquals(0L,source.pendingCount())
        assertEquals(source.input,sink.received)
    }

    @Test fun twoColdStartsPreserveShortUnconfirmedPacketAndLaterArrivals() {
        for (frame in listOf(SecurePipe.COMPACT,243)) {
            val source=Memory(rows.take(17))
            val destination=Memory()
            exchange(source,destination,frame) { destination.committedCount()==17L }
            assertEquals(1L,source.pendingCount())
            assertEquals(rows.take(17),destination.received)
            // Neither the old TLS session nor a dead process can acknowledge that last row.
            val waiting=source.reopened(rows.drop(17))
            val offline=destination.reopened()
            receiverTrust={ null }
            try {
                assertThrows(SSLException::class.java) { exchange(waiting,offline,frame) }
            } finally { receiverTrust={ scope } }
            assertEquals(9L,waiting.pendingCount())
            assertEquals(17L,offline.committedCount())
            val resumed=waiting.reopened()
            val restored=offline.reopened()
            val result=exchange(resumed,restored,frame)
            assertEquals(2,result.packets())
            assertEquals(1,result.duplicates())
            assertEquals(rows,restored.received)
            assertEquals(0L,resumed.pendingCount())
        }
    }

    @Test fun oneLostReceiptAtEveryBoundaryOfChargingSeries() {
        val records=(1L..59L).map { n ->
            mark.copy(id=java.util.UUID(0x1234567812344567L,Long.MIN_VALUE+n).toString(),at=1000+n)
        }
        for (frame in listOf(SecurePipe.COMPACT,243)) for (lostAt in listOf(8,16,24,32,40,48,56,59)) {
            val source=Memory(records)
            val destination=Memory()
            var lost=false
            var duplicates=0
            var rounds=0
            while (source.pendingCount()>0) {
                assertTrue(++rounds<=4)
                val before=59-source.pendingCount().toInt()
                var interrupted=false
                val flow=exchange(source,destination,frame) {
                    if (!lost && destination.received.size==lostAt) {
                        interrupted=true
                        lost=true
                    }
                    interrupted
                }
                duplicates+=flow.duplicates()
                val accepted=if (interrupted) lostAt else minOf(59,before+24)
                val confirmed=if (interrupted) (lostAt-1)/8*8 else accepted
                assertEquals(records.take(accepted),destination.received)
                assertEquals(59L-confirmed,source.pendingCount())
            }
            assertTrue(lost)
            assertEquals(1,duplicates)
            assertEquals(records,destination.received)
        }
    }

    @Test fun repeatedDropsAtEachPacketBoundary() {
        val records = (1L..720L).map { n ->
            SyncItem.Reading(Sample(observationId("synthetic",1,Metric.HR,n,n),Metric.HR,72.0,
                Quality.VALID,1000+n,1000+n,2000,1,n,n,"ACCURACY_HIGH"))
        }
        val source = Memory(records)
        var drops = 0
        while (source.pendingCount() >= 40) {
            val stop = sink.committedCount() + 8*(1+drops%3)
            exchange(source) { sink.committedCount() == stop }
            assertEquals(stop,sink.committedCount())
            assertEquals(records.size-stop+8,source.pendingCount())
            // One frozen duplicate followed by two fresh packets.
            val result = exchange(source)
            assertEquals(1,result.duplicates())
            assertEquals(stop+16,sink.committedCount())
            assertEquals(records.size-stop-16,source.pendingCount())
            drops++
        }
        assertTrue(drops >= 21)
        repeat(2) { if (source.pendingCount() > 0) exchange(source) }
        assertEquals(0L,source.pendingCount())
        assertEquals(records,sink.received)
    }

    @Test fun revokeWhileReceiptIsInFlight() {
        val source = Memory(rows.take(8))
        assertThrows(SSLException::class.java) {
            exchange(source) {
                if (sink.committedCount() > 0) trusted = false
                false
            }
        }
        assertEquals(source.input,sink.received)
        assertEquals(8L,source.pendingCount())
    }

    @Test fun stopDuringBacklogReadWithholdsPreparedPayload() {
        val source = Memory(rows.take(9))
        source.afterCount = { trusted = false }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(1,source.prepared)
        assertTrue(sink.received.isEmpty())
        assertEquals(9L,source.pendingCount())
    }

    @Test fun stopDuringInitialCountPreventsCommit() {
        val source = Memory(rows.take(9))
        sink.afterCount = { receiverTrust = { null } }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertTrue(sink.received.isEmpty())
        assertEquals(9L,source.pendingCount())
    }

    @Test fun stopDuringFinalCountWithholdsReceiptAndNextChallenge() {
        val source = Memory(rows.take(9))
        sink.afterCount = { if (it>0) receiverTrust = { null } }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(rows.take(8),sink.received)
        assertEquals(9L,source.pendingCount())
        sink.afterCount = {}
        receiverTrust = { scope }
        assertEquals(1,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun lostPartialBatchThenRevokedBeforeNextReceipt() {
        val records = rows.take(5).toMutableList()
        val source = Memory(records)
        exchange(source) { sink.committedCount()==5L }
        assertEquals(5L,source.pendingCount())
        records.addAll(rows.subList(5,17))
        receiverTrust = { if (sink.committedCount()==13L) null else scope }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(rows.take(13),sink.received)
        assertEquals(12L,source.pendingCount())
        receiverTrust = { scope }
        val finished = exchange(source)
        assertEquals(2,finished.packets())
        assertEquals(1,finished.duplicates())
        assertEquals(0L,source.pendingCount())
        assertEquals(rows.take(17),sink.received)
    }

    @Test fun receiverLosesTrustBeforeCommit() {
        val source = Memory(rows.take(10))
        receiverTrust = { if (source.prepared==0) scope else null }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(10L,source.pendingCount())
        assertEquals(0L,sink.committedCount())
        receiverTrust = { scope }
        assertEquals(0,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun changedScopeAfterCommitCannotReleaseReceipt() {
        val source = Memory(rows.take(5))
        receiverTrust = { if (sink.committedCount()>0) "b".repeat(64) else scope }
        assertThrows(SSLException::class.java) { exchange(source) }
        assertEquals(5L,source.pendingCount())
        receiverTrust = { scope }
        assertEquals(1,exchange(source).duplicates())
        assertEquals(source.input,sink.received)
        assertEquals(0L,source.pendingCount())
    }

    @Test fun threePacketsThenReleaseAndResume() {
        val source = Memory(rows)
        assertEquals(3,exchange(source).packets())
        assertEquals(1L,source.pendingCount())
        assertEquals(rows.take(24),sink.received)
        assertEquals(1,exchange(source).packets())
        assertEquals(rows,sink.received)
        assertEquals(0L,source.pendingCount())
    }
}
