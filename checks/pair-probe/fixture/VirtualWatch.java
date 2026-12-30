package local.health.direct;

/** Drive the production event policy with explicit monotonic event times. */
public final class VirtualWatch {
    private final RunPlan plan=new RunPlan(1,false,true);
    private RunPlan.Window current;
    private long clock;
    private int starts;

    public boolean event(long now,long committed,long pending,boolean connected) {
        return attempt(now,committed,pending,connected?RunPlan.Signal.RETURN:RunPlan.Signal.INSERT);
    }

    public boolean wake(long now,long committed,long pending,boolean early) {
        return attempt(now,committed,pending,early?RunPlan.Signal.RETURN:RunPlan.Signal.WAKE);
    }

    private boolean attempt(long now,long committed,long pending,RunPlan.Signal signal) {
        if (now<clock || plan.waitingAutomatic()!=0) throw new AssertionError();
        clock=now;
        if (!plan.eligibleEvent(clock,signal) || !plan.demand(committed,pending,signal)) return false;
        current=plan.open(()->clock,()->true);
        starts++;
        return true;
    }

    public long remaining() { return current.remainingMs(); }
    public int starts() { return starts; }

    public void finish(String outcome,long duration) {
        if (!current.allowed() || duration<0 || duration>remaining()) throw new AssertionError();
        clock+=duration;
        current.close();
        if (!plan.finishEvent(outcome,clock) || current.allowed() || plan.waitingAutomatic()!=0)
            throw new AssertionError(outcome);
    }
}
