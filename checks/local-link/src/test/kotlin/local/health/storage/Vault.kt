package local.health.storage

import local.health.model.*

/** Volatile sink for asserting what crosses the real listener's storage boundary. */
class Vault {
    companion object { fun open(context:android.content.Context)=context.vault }
    val namespace="synthetic-wrist"
    val rows=mutableMapOf<String,Sample>()
    private var plan:PassivePlan?=null
    fun passivePlan()=plan
    fun setPassivePlan(value:PassivePlan?) { plan=value }
    fun activitySession(boot:Int?=null) {}
    fun saveActivity(boot:Int,time:Long,kind:ActivityKind) {}
    fun enqueue(input:List<Sample>,changed:Runnable):Int {
        val added=input.count { rows.putIfAbsent(it.id,it)==null }
        if (added>0) changed.run()
        return added
    }
}
