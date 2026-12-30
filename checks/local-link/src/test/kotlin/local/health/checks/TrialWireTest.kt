package local.health.checks

import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.DataFormatException
import org.junit.Assert.*
import org.junit.Test

class TrialWireTest {
    private val channel=Channel(UUID.randomUUID(),UUID.randomUUID(),64,true)
    private val body=payload((0 until ROW_LIMIT).map { syntheticRow(it) })
    private val batch=Batch(1,UUID.randomUUID(),1000,body)

    @Test fun negotiationUsesLowerLimitAndIntersectionOfCapabilities() {
        val hello=TrialWire.hello(channel)
        val chosen=TrialWire.agree(hello,channel.pair,23,false)
        assertEquals(23,chosen.mtu)
        assertEquals(channel.session,chosen.session)
        assertFalse(chosen.compress)
        assertThrows(IllegalArgumentException::class.java) { TrialWire.agree(hello,UUID.randomUUID(),100,true) }
        assertThrows(IllegalArgumentException::class.java) { TrialWire.agree(hello,channel.pair,518,true) }
        assertThrows(IllegalArgumentException::class.java) { TrialWire.agree(hello+0,channel.pair,100,true) }
    }

    @Test fun changedVersionKindPairSessionSizesChecksumOrBodyRejected() {
        val plain=Channel(channel.pair,channel.session,64,false)
        val packet=TrialWire.data(plain,batch)
        assertArrayEquals(body,TrialWire.decode(plain,packet).body)
        for (index in listOf(0,1,2,18,66,67,71,75,packet.lastIndex)) {
            val changed=packet.copyOf()
            changed[index]=(changed[index].toInt() xor 1).toByte()
            assertThrows(IllegalArgumentException::class.java) { TrialWire.decode(plain,changed) }
        }
        for (bytes in listOf(packet+0,packet.copyOf(106),ByteArray(20_000))) {
            assertThrows(IllegalArgumentException::class.java) { TrialWire.decode(plain,bytes) }
        }
        val ack=TrialWire.receipt(plain,packet)
        val other=TrialWire.data(plain,Batch(2,UUID.randomUUID(),1000,body))
        assertThrows(IllegalArgumentException::class.java) { TrialWire.verifyReceipt(plain,other,ack) }
    }

    @Test fun compressedDataCannotExceedDeclaredSizeOrCarryTrailingBytes() {
        val compressed=TrialWire.data(channel,batch)
        assertTrue(compressed.size<body.size)
        assertArrayEquals(body,TrialWire.decode(channel,compressed).body)
        val shorter=compressed.copyOf()
        ByteBuffer.wrap(shorter).putInt(67,body.size-1)
        assertThrows(IllegalArgumentException::class.java) { TrialWire.decode(channel,shorter) }
        val longer=compressed+1.toByte()
        ByteBuffer.wrap(longer).putInt(71,ByteBuffer.wrap(compressed).getInt(71)+1)
        assertThrows(IllegalArgumentException::class.java) { TrialWire.decode(channel,longer) }
        val corrupt=compressed.copyOf()
        corrupt[107]=0
        assertThrows(DataFormatException::class.java) { TrialWire.decode(channel,corrupt) }
        assertThrows(IllegalArgumentException::class.java) {
            TrialWire.decode(Channel(channel.pair,channel.session,64,false),compressed)
        }
    }

    @Test fun incompleteDuplicateAndReorderedFragmentsFailBeforeDelivery() {
        val packet=ByteArray(16_384) { it.toByte() }
        for (mtu in listOf(23,128,517)) {
            val pieces=splitRecord(packet,mtu)
            assertTrue(pieces.all { it.size<=mtu })
            assertEquals(ByteBuffer.wrap(packet),reassemble(pieces,mtu))
            for (bad in listOf(pieces.dropLast(1),pieces.reversed(),pieces+pieces.first(),
                listOf(pieces.first())+pieces.drop(2),pieces.dropLast(1)+pieces.last().copyOf(3))) {
                assertThrows(IllegalArgumentException::class.java) { reassemble(bad,mtu) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { splitRecord(packet,22) }
        assertThrows(IllegalArgumentException::class.java) { splitRecord(packet+0,128) }
    }

    @Test fun retryIntervalsCapAtAnHourAndUseElapsedTime() {
        val policy=DeliveryPolicy()
        var t=0L
        fun event(elapsed: Long,wall: Long=1L)=Signal(elapsed,wall,battery=50)
        for (minutes in listOf(1,2,4,8,16,32,60,60)) {
            policy.interrupted(event(t))
            t+=minutes*60_000L
            assertEquals(Status.BACKOFF,policy.defer(event(t-1,999_999_999L)))
            assertNull(policy.defer(event(t)))
        }
        policy.success(event(t))
        assertEquals(Status.DEFERRED,policy.defer(Signal(t+44*60_000L,1,battery=85,profile=Profile.ECO)))
        assertNull(policy.defer(Signal(t+45*60_000L,1,battery=85,profile=Profile.ECO)))
        assertNull(policy.defer(event(0)))
    }
}
