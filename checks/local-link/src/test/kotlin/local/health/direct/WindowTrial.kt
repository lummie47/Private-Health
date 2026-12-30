package local.health.direct

/** Drive the real planner from the in-memory TLS fixture, without an Android service. */
internal class WindowTrial(private val phone: Boolean) {
    private val plan = RunPlan(701, phone, true)
    private var elapsed = 1200L
    private lateinit var active: RunPlan.Window

    fun external(enabled: Boolean) { active.externalPower(enabled) }
    fun advance(ms: Long) { elapsed+=ms }
    fun remaining()=active.remainingMs()
    fun confirmed(tail: Boolean) { active.confirmed(tail) }

    fun open(scope: String): () -> String? {
        val round = plan.request(11)
        check(round > 0 && plan.begin(701, round))
        val captured = plan.open({ elapsed }, { true })
        active=captured
        return { if (captured.allowed()) scope else null }
    }

    fun sleepToDeadline() { elapsed += if (phone) 44000L else 35000L }

    fun replace(scope: String): () -> String? {
        check(plan.finish("EXPIRED"))
        return open(scope)
    }
}
