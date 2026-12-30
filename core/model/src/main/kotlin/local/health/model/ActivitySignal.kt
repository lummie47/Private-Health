package local.health.model

import java.util.UUID

/** Health Services supplies an absolute state change time. No elapsed time is fabricated. */
enum class ActivityKind { ASLEEP, PASSIVE, EXERCISE, UNKNOWN }

data class ActivitySignal(val session: String, val boot: Int, val changed: Long,
                          val received: Long, val kind: ActivityKind) {
    init {
        require(session.length==36 && UUID.fromString(session).toString()==session)
        require(boot>=0 && changed in 1..received)
    }
    val key get() = "A:$session:$boot:$changed:$kind"
    override fun toString() = "ActivitySignal(redacted)"
}
