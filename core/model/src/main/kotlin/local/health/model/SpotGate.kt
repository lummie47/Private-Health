package local.health.model

/** Foreground measurement. All times are elapsed milliseconds since boot. */
class SpotGate(private val started: Long) {
    companion object {
        const val TIMEOUT_MS = 30_000L
        const val REQUIRED = 3
        private const val FRESH_MS = 4_000L
    }

    private var last = started
    private var closed = false
    var consecutive = 0
        private set

    fun lostSignal() { consecutive = 0 }
    fun close() { closed = true }

    /** Accept exactly the last actual reading in a short run of reliable points. */
    fun accept(measured: Long, now: Long, bpm: Double, status: String): Boolean {
        if (closed) return false
        if (now < started || now - started >= TIMEOUT_MS) {
            close()
            return false
        }
        if (measured <= last || measured > now) return false
        if (measured - last > FRESH_MS) lostSignal()
        last = measured
        if (now - measured > FRESH_MS || hrQuality(bpm, status) != Quality.VALID) {
            lostSignal()
            return false
        }
        consecutive++
        if (consecutive < REQUIRED) return false
        close()
        return true
    }
}
