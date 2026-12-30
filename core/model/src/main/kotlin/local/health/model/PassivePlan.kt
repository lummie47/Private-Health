package local.health.model

/** Exact allow-list from the last successful manual registration. */
data class PassivePlan(val types: Set<Metric>, val sleep: Boolean, val afterBoot: Boolean, val boot: Int) {
    override fun toString() = "PassivePlan(redacted)"
    init {
        require(boot >= 0 && types.isNotEmpty())
        require(Metric.STEPS !in types || Metric.STEPS_DAILY !in types)
    }

    fun canResume(currentBoot: Int, available: Set<Metric>, sleepSupported: Boolean): Boolean =
        afterBoot && currentBoot > boot && available.containsAll(types) && (!sleep || sleepSupported)

    fun encode(): String = listOf(boot, if (afterBoot) 1 else 0, if (sleep) 1 else 0,
        types.map { it.name }.sorted().joinToString(",")).joinToString("|")

    companion object {
        fun decode(text: String): PassivePlan {
            val p = text.split('|')
            require(p.size == 4)
            val plan = PassivePlan(p[3].split(',').map(Metric::valueOf).toSet(),
                p[2] == "1", p[1] == "1", p[0].toInt())
            require(plan.encode() == text)
            return plan
        }
    }
}
