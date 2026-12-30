package local.health.storage

/** In-process status only. A radio transition must not trigger another history query. */
object SyncIndicator {
    const val PAUSED="Автообмен приостановлен"
    const val CLEANUP="Завершите отмену автозапуска"
    const val CHECK_STOP="Проверьте отмену автозапуска"
    const val CHECK_PAIR="Обмен остановлен · проверьте пару"
    const val CHECK_BT="Обмен остановлен · проверьте Bluetooth"
    const val CHECK_LINK="Обмен остановлен · проверьте связь"
    const val RESTART="Не удалось возобновить автообмен"

    // Terminal failures only. Scheduled retries must not ask the owner to intervene.
    fun stopped(reason: String) = when (reason) {
        "RESUME_DENIED" -> RESTART
        "NO_BT" -> CHECK_BT
        "PIN_REJECTED", "NO_TRUST", "KEY_ERROR" -> CHECK_PAIR
        "STOP_UNCONFIRMED" -> CHECK_STOP
        else -> CHECK_LINK
    }

    /** Presentation hint only. The link screen rechecks the stored grant on entry. */
    fun reminder(status: String?) = when (status) {
        PAUSED -> "Обмен на паузе"
        CLEANUP, CHECK_STOP -> "Проверьте отмену"
        CHECK_PAIR -> "Проверьте пару"
        CHECK_BT -> "Проверьте Bluetooth"
        CHECK_LINK -> "Проверьте связь"
        RESTART -> "Обмен прерван"
        else -> null
    }

    fun needsAttention(status: String?) = reminder(status)!=null

    private val callbacks = java.util.concurrent.CopyOnWriteArraySet<Runnable>()
    // Null means the service has never reported in this process, not that it was stopped.
    @Volatile var label: String? = null
        private set

    /** Read on the existing background refresh only. No ticket, time or key reaches Compose. */
    fun idleLabel(queue: SyncQueue): String {
        val saved=queue.savedAuto() ?: return "Обмен выключен"
        return if (saved.cleanupRequired) CLEANUP else PAUSED
    }

    fun display(live: String?, idle: String?, failed: Boolean): String =
        live ?: if (failed) "Статус обмена недоступен" else idle ?: "Проверяем обмен…"

    fun observe(callback: Runnable): AutoCloseable {
        callbacks.add(callback)
        callback.run()
        return AutoCloseable { callbacks.remove(callback) }
    }

    fun publish(value: String) {
        if (value == label) return
        label = value
        for (callback in callbacks) runCatching { callback.run() }
    }
}
