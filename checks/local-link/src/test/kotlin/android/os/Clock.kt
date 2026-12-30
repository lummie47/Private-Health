package android.os

object Build { object VERSION { const val SDK_INT=36 } }
object SystemClock {
    private val elapsed=ThreadLocal<Long>()
    fun elapsedRealtime()=elapsed.get() ?: 90_000L

    // Test only. The real listener reads elapsed time synchronously on the caller's thread.
    fun at(ms: Long, callback: () -> Unit) {
        require(ms>=0)
        val prior=elapsed.get()
        elapsed.set(ms)
        try { callback() } finally {
            if (prior==null) elapsed.remove() else elapsed.set(prior)
        }
    }
}
