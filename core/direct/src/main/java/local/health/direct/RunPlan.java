package local.health.direct;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Serialized on the link thread. At most one scheduled or active window for each user start. */
final class RunPlan {
    final long generation;
    final boolean phone, automatic;
    private int round;
    private boolean scheduled, busy, ended;
    private boolean startupRetryUsed;
    private int offered;
    private boolean expedited;
    private String previous;
    private boolean repeatedSearch;
    private long lastNearby=-1;
    private int nearbyRound;
    private Window window;
    private long attemptedTail=-1;
    private int misses;
    private long failedAt=-1;
    private boolean triedReturn;

    // A routine wake may revisit an unchanged queue, but never bypass backoff.
    // Only restoration of service/radio/power or a durable ACK gets an unconditional recheck.
    enum Signal { INSERT, WAKE, RETURN, RESUME }

    boolean eligibleEvent(long now,Signal signal) {
        return signal==Signal.RESUME ? automatic && canSchedule() : eligibleEvent(now,signal==Signal.RETURN);
    }

    boolean demand(long committed,long pending,Signal signal) {
        if (!demand(committed,pending,signal!=Signal.INSERT)) return false;
        noteEventStart(signal==Signal.RETURN);
        return true;
    }

    // Admission on a real event only. Expiry never posts work. After a second
    // consecutive failed search, avoid back-to-back scanning on every sensor batch.
    // Bluetooth return, unlock, idle exit and external power share one early attempt.
    // Repeated screen wakes cannot override the quiet period.
    boolean eligibleEvent(long now,boolean earlyReturn) {
        if (!automatic || !canSchedule() || now<0) return false;
        if (phone || misses<2) return true;
        long quiet=Math.min(900000L,60000L << (misses-2));
        if (now<failedAt) return false;
        if (now-failedAt>=quiet) {
            triedReturn=false;
            return true;
        }
        return earlyReturn && !triedReturn;
    }

    void noteEventStart(boolean earlyReturn) {
        if (!phone && earlyReturn && misses>=2) triedReturn=true;
    }

    boolean finishEvent(String result,long now) {
        // The pipe and its admission are already closed. A remote rejection,
        // stale GATT service or scanner throttle cannot withdraw local consent.
        // No success, retry timer or new authority follows from this mapping.
        boolean failedAttempt=automatic && !phone && (senderStartup(result) || switch (result) {
            case "NO_SERVICE","NO_CLIENT","NO_SCANNER","WRITE_REJECTED","READ_REJECTED",
                 "TIMEOUT_WAIT_CONNECT","LOST_WAIT_CONNECT","ERROR_SCAN","ERROR_CONNECT",
                 "ERROR_DISCOVER","ERROR_MTU","ERROR_WAIT_CONNECT","ERROR_TLS",
                 "FAILED_SCAN","FAILED_CONNECT","FAILED_DISCOVER","FAILED_MTU","FAILED_TLS",
                 "NO_CERT","PIN_REJECTED","HANDSHAKE_FAILED","TLS_REJECTED" -> true;
            default -> false;
        });
        if (!finish(failedAttempt?"LOST":result)) return false;
        if (!phone) {
            if ("EVENT_ACK".equals(result)) {
                misses=0;
                failedAt=-1;
                triedReturn=false;
            } else if (!"BT_PAUSED".equals(result) && !"LOW_POWER".equals(result) &&
                       !"POWER_UNKNOWN".equals(result)) {
                misses=Math.min(6,misses+1);
                failedAt=now;
            }
        }
        return true;
    }

    // ACK moves the cursor but cannot change the high water mark. A link/power
    // return or a confirmed partial drain can retry an unchanged tail.
    boolean demand(long committed,long pending,boolean resume) {
        if (!automatic || !canSchedule() || committed<0 || pending<0) return false;
        long tail=Math.addExact(committed,pending);
        if (!phone && (pending==0 || (!resume && tail<=attemptedTail))) return false;
        int next=request(pending);
        if (next==0 || !begin(generation,next)) return false;
        attemptedTail=tail;
        return true;
    }

    // One authority for this exact round, from admission through the last receipt.
    // Handler delays use uptime, so check elapsed time again on each callback.
    final class Window {
        private final LongSupplier elapsed;
        private final BooleanSupplier ownerLive;
        private final long started;
        private final int attempt=round;
        private boolean closed;
        private boolean external;
        private long extendedUntil;

        void externalPower(boolean enabled) {
            if (external && !enabled) close();
            external=enabled;
        }

        boolean mayContinue() { return automatic && !phone && external && !closed; }

        // Never renew a closed/expired window. The receiver can start listening
        // earlier than the watch. Each extension is local, with no peer-supplied time.
        void confirmed(boolean tail) {
            if (!automatic || (!phone && !mayContinue()) || !allowed()) return;
            long age=elapsed.getAsLong()-started;
            if (age<0 || age>=limit()) { close(); return; }
            if (tail) extendedUntil=Math.min(phone?165000L:150000L,age+12000L);
            else if (extendedUntil>0)
                extendedUntil=Math.min(phone?165000L:150000L,age+3500L);
        }

        private long limit() { return Math.max(phone?44000L:35000L,extendedUntil); }

        private Window(LongSupplier elapsed,BooleanSupplier ownerLive) {
            this.elapsed=elapsed;
            this.ownerLive=ownerLive;
            started=elapsed.getAsLong();
            if (started<0) throw new IllegalStateException();
        }

        long remainingMs() {
            if (closed) return 0;
            long now=elapsed.getAsLong();
            long limit=limit();
            if (window!=this || !running(generation,attempt) || !ownerLive.getAsBoolean() ||
                    now<started || now-started>=limit) {
                closed=true;
                return 0;
            }
            return limit-(now-started);
        }

        boolean allowed() { return remainingMs()>0; }
        void close() { closed=true; }
    }

    Window open(LongSupplier elapsed,BooleanSupplier ownerLive) {
        if (!busy || ended || window!=null) throw new IllegalStateException();
        window=new Window(elapsed,ownerLive);
        return window;
    }

    /** Visible only in the local process. Never put outcomes or queue counts in system extras. */
    record Status(String state, long slot, String previous, boolean repeatedSearch) {
        Status(String state,long slot,String previous) { this(state,slot,previous,false); }
        String panelReason() { return repeatedSearch?"SEARCH_AGAIN":previous==null?"":previous; }
        @Override public String toString() { return "Status(redacted)"; }
        Status(String state) { this(state,0,null); }

        // Transport progress does not imply peer authentication or a durable receipt.
        static String progress(boolean phone,String phase) {
            return switch(phase) {
                case "SCAN" -> "Ищем телефон";
                case "READY" -> "Ждём часы";
                case "CONNECT","DISCOVER","MTU" -> "Подключаемся";
                case "WAIT_CONNECT" -> "Повторяем подключение";
                case "TLS" -> "Проверка и обмен…";
                case "EVENT_RECEIVED","EVENT_DUPLICATE" -> "Отправляем ответ";
                default -> phone?"Готовим приём":"Готовим отправку";
            };
        }

        boolean retryPlanned() {
            if (!"SCHEDULED".equals(state) || previous==null) return false;
            if (startupIssue(previous)) return true;
            if (!retryable(previous)) return false;
            return switch(previous) {
                // A quiet receive window says nothing about the remote queue.
                case "TIMEOUT_READY","EVENT_RECEIVED","EVENT_ACK","EVENT_DUPLICATE","EMPTY" -> false;
                default -> true;
            };
        }

        enum WindowKind { RECEIVE, RETRY, REGULAR }
        WindowKind windowKind() {
            if (!"SCHEDULED".equals(state) || slot<=0) throw new IllegalStateException();
            if ("TIMEOUT_READY".equals(previous)) return WindowKind.RECEIVE;
            return retryPlanned()?WindowKind.RETRY:WindowKind.REGULAR;
        }
    }

    Status scheduledStatus(long slot) {
        if (!automatic || ended || !scheduled || slot<=0) throw new IllegalStateException();
        return new Status("SCHEDULED",slot,previous,repeatedSearch);
    }

    RunPlan(long generation, boolean phone, boolean automatic) {
        if (generation <= 0) throw new IllegalArgumentException();
        this.generation=generation;
        this.phone=phone;
        this.automatic=automatic;
    }

    boolean canSchedule() {
        return !ended && !busy && !scheduled && (automatic || round==0) && round<Integer.MAX_VALUE;
    }

    int request(long pending) {
        if (!canSchedule() || (!phone && pending<=0)) return 0;
        scheduled=true;
        return ++round;
    }

    boolean waiting(long generation,int round) {
        return !ended && scheduled && generation==this.generation && round==this.round;
    }

    int waitingAutomatic() {
        return automatic && scheduled && !ended && !busy ? round : 0;
    }

    // Replace a future wait with one bounded attempt. Leave a close appointment untouched.
    int nearby(long now,long due) {
        int next=waitingAutomatic();
        if (next==0 || now<0 || due<=now || due-now<=95000L ||
                (lastNearby>=0 && (now<lastNearby || now-lastNearby<900000L)) ||
                !begin(generation,next)) return 0;
        lastNearby=now;
        nearbyRound=next;
        return next;
    }

    boolean isNearby() { return nearbyRound>0 && running(generation,nearbyRound); }

    // Either live service may claim an existing slot on natural wake. Never create a slot here.
    int opportunity(long now,long due) {
        return due>=0 && now>=due && now-due<=30000L ? waitingAutomatic() : 0;
    }

    // On API 37 a delivered alarm can use the live service directly, without waiting
    // for a second scheduler. A competing JobService still has to claim the same round.
    boolean directListener(int sdk) {
        return automatic && (phone || sdk>=37);
    }

    boolean begin(long generation,int round) {
        if (!waiting(generation,round)) return false;
        scheduled=false;
        busy=true;
        return true;
    }

    boolean running(long generation,int round) {
        return !ended && busy && generation==this.generation && round==this.round;
    }

    // Only the isolated instrumentation and bench applications implement FirstWindow.
    // Their synthetic, non-redeliverable runs may deliberately omit the start token.
    static boolean validAutoStart(long start,boolean redelivery,boolean remember,boolean reboot,
                                  boolean fixture,boolean supplied) {
        if (start<0 || (remember && reboot)) return false;
        if (start>0) return supplied;
        return fixture && !supplied && !redelivery && !remember && !reboot;
    }

    static boolean expedite(boolean interactive,boolean idle) { return !interactive || idle; }

    // Let Android support a claimed window. An interactive watch needs no extra work.
    boolean offerJob(boolean interactive) {
        if ((!phone && interactive) || !automatic || ended || !busy || offered!=0) return false;
        offered=round;
        expedited=false;
        return true;
    }

    void promoted(boolean accepted) { expedited=accepted; }

    boolean attachJob(long generation,int round,boolean signal) {
        if (offered!=round || signal!=expedited || !running(generation,round)) return false;
        offered=0;
        return true;
    }

    int takeOffer() {
        int pending=offered;
        offered=0;
        return pending;
    }

    boolean checkServiceRoute() {
        return automatic && !phone && busy && !ended;
    }

    static boolean retryable(String result) {
        return switch(result) {
            case "EVENT_RECEIVED","EVENT_ACK","EVENT_DUPLICATE","EMPTY","EXPIRED","LOW_POWER","COOLDOWN",
                 "JOB_DEFERRED","BT_PAUSED","POWER_UNKNOWN",
                 "TIMEOUT_READY","TIMEOUT_CONNECT","TIMEOUT_SCAN","TIMEOUT_MTU","TIMEOUT_DISCOVER",
                 "TIMEOUT_TLS","LOST_TLS","LOST","LOST_CONNECT","LOST_MTU","LOST_DISCOVER","WRITE_FAILED","READ_FAILED",
                 "WRITE_ERROR","READ_ERROR","MTU_FAILED","DISCOVERY_FAILED" -> true;
            default -> false;
        };
    }

    // Only local startup failures reported by Radio. Android AdvertiseCallback:
    // too many advertisers / internal error. ScanCallback: registration / internal
    // error / hardware resources / rate limit. Unknown and unsupported codes stop.
    private static boolean receiverStartup(String result) {
        return switch(result) {
            case "SERVER_FAILED","TIMEOUT_REGISTER","TIMEOUT_ADVERTISE","ADV_FAILED_2","ADV_FAILED_4" -> true;
            default -> false;
        };
    }

    private static boolean senderStartup(String result) {
        return switch(result) {
            case "SCAN_ERROR_2","SCAN_ERROR_3","SCAN_ERROR_5","SCAN_ERROR_6" -> true;
            default -> false;
        };
    }

    static boolean startupIssue(String result) {
        return receiverStartup(result) || senderStartup(result);
    }

    static String lag(long actual,long due) {
        if (actual<0 || due<0) return "NA";
        return Long.toString(Math.min(1800000L,Math.max(0L,actual-due)));
    }

    boolean finish(String result) {
        if (!busy || ended) return false;
        window=null;
        offered=0;
        busy=false;
        if (!automatic) close();
        else if (phone?receiverStartup(result):senderStartup(result)) {
            // Use one normal slot, never a new scan or advertisement in this window.
            if (startupRetryUsed) close();
            else startupRetryUsed=true;
        } else if (phone && ("TIMEOUT_EVENT_RECEIVED".equals(result) ||
                             "TIMEOUT_EVENT_DUPLICATE".equals(result))) {
            // Radio entered its final reply phase after committing and serving
            // the receipt. The service timer won the race with disconnect.
            // Retire this window normally. Never infer ACK consumption by the watch.
            startupRetryUsed=false;
        } else if (!retryable(result)) close();
        else if (phone ? ("TIMEOUT_READY".equals(result) || "EVENT_RECEIVED".equals(result) ||
                "EVENT_DUPLICATE".equals(result)) : ("TIMEOUT_SCAN".equals(result) || "EVENT_ACK".equals(result))) {
            // Power, quota, clock or cooldown deferrals are not evidence of radio startup.
            startupRetryUsed=false;
        }
        if (!ended) {
            // Only consecutive misses in this watch session affect the hint, never retry policy.
            repeatedSearch=!phone && "TIMEOUT_SCAN".equals(previous) && "TIMEOUT_SCAN".equals(result);
            previous=result;
        }
        return !ended;
    }

    void close() { window=null; scheduled=false; busy=false; ended=true; }
}
