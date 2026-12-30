package local.health.checks

import java.io.IOException
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import javax.net.ssl.SSLException

internal enum class Phase { RESERVED, BEFORE_COMMIT, AFTER_COMMIT, BEFORE_MARK }

/** Fixture-only capability. Both identities must already be mutually approved. */
internal class TrialPair(val watch: Binding, val phone: Binding, val id: UUID = UUID.randomUUID()) {
    private val watchApproval = watch.approvalFor(phone)
    private val phoneApproval = phone.approvalFor(watch)
    fun valid() = watchApproval() && phoneApproval()
    fun store(dir: Path, wrist: Boolean): TrialStore {
        check(valid())
        return TrialStore(dir.resolve(if (wrist) "synthetic-watch.db" else "synthetic-phone.db"),
            id,wrist,watch.fingerprint()+phone.fingerprint())
    }
}

/** User approvals, devices, interruptions and delivery opportunities are all synthetic. */
internal class DeliveryTrial(
    private val pair: TrialPair,
    dir: Path,
    private val watchMtu: Int = 128,
    private val phoneMtu: Int = 96
) : AutoCloseable {
    val watch=pair.store(dir,true)
    val phone=try { pair.store(dir,false) } catch (e: Exception) { watch.close(); throw e }
    private val policy=DeliveryPolicy()
    private var blocked=false
    var sessions=0
        private set

    @Synchronized fun event(signal: Signal, hook: (Phase)->Unit = {}): Status {
        if (blocked || !pair.valid()) return Status.BLOCKED
        policy.defer(signal)?.let { return it }
        return try {
            if (watch.pending==0L) return Status.EMPTY
            val link=PairTrial(pair.watch,pair.phone)
            link.authenticate()
            sessions++
            // The phone chooses a fresh challenge. Negotiation uses the minimum supported fragment size.
            val offer=Channel(phone.pair,UUID.randomUUID(),phoneMtu,true)
            val client=TrialWire.agree(link.toWatch(TrialWire.hello(offer),23),watch.pair,watchMtu,true)
            val server=TrialWire.agree(link.toPhone(TrialWire.hello(client),23),phone.pair,phoneMtu,offer.compress)
            require(server.session==offer.session && server.mtu==client.mtu && server.compress==client.compress)

            val budget=if (signal.charging) 32 else 2
            for (i in 0 until budget) {
                check(pair.valid())
                val batch=watch.reserve(signal.wallMs) ?: break
                hook(Phase.RESERVED)
                val request=TrialWire.data(client,batch)
                val message=link.toPhone(request,client.mtu)
                val ack=phone.receive(server,message) {
                    hook(Phase.BEFORE_COMMIT)
                    check(pair.valid())
                }
                hook(Phase.AFTER_COMMIT)
                val received=link.toWatch(ack,server.mtu)
                hook(Phase.BEFORE_MARK)
                check(pair.valid())
                watch.accept(client,request,received)
            }
            policy.success(signal)
            if (watch.pending==0L) Status.CAUGHT_UP else Status.MORE
        } catch (_: SSLException) {
            block()
        } catch (_: IOException) {
            policy.interrupted(signal)
            Status.INTERRUPTED
        } catch (_: java.util.zip.DataFormatException) {
            block()
        } catch (_: java.time.DateTimeException) {
            block()
        } catch (_: SQLException) {
            // A storage fault is not an invitation to erase either side or retry in a loop.
            block()
        } catch (_: IllegalStateException) {
            block()
        } catch (_: IllegalArgumentException) {
            block()
        }
    }

    private fun block(): Status {
        blocked=true
        return Status.BLOCKED
    }

    override fun close() { try { phone.close() } finally { watch.close() } }
}
