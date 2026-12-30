package local.health.direct;

import android.app.job.JobParameters;
import android.content.Context;
import android.content.Intent;
import android.os.BatteryManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import java.io.File;
import java.util.Arrays;
import local.health.link.Radio;
import local.health.protocol.EventPolicy;
import local.health.protocol.SyncSchedule;
import local.health.storage.SyncJobs;
import local.health.storage.Vault;

/** At most one existing phone appointment. Does not start a service or create another job. */
final class ColdReceive implements Radio.Listener {
    private static volatile ColdReceive current;
    private final Context app;
    private final DirectJob.Task task;
    private final long start,target,due;
    private volatile boolean cancelled;
    private boolean done,announced;
    private Radio radio;
    private RunPlan.Window window;
    private final Runnable timeout=()->finish("EXPIRED");

    private ColdReceive(Context app,DirectJob.Task task,long start,long target,long due) {
        this.app=app;
        this.task=task;
        this.start=start;
        this.target=target;
        this.due=due;
    }

    static boolean busy() { return current!=null; }

    private static boolean idlePhone(Context app) {
        return !busy() && DirectService.active==null && !Enrollment.inProgress() &&
            !(app instanceof SyncJobs.FirstWindow) && !(app instanceof DirectService.QueueOwner) &&
            Connection.isPhone(app);
    }

    // The alarm is useful even if the foreground service has not returned yet. Do not cancel
    // a nominal job that may be starting concurrently or infer a new appointment from the signal.
    static void wake(Context app,Intent intent) {
        try {
            long generation=intent.getLongExtra("base",-1);
            int round=intent.getIntExtra("round",0);
            if (generation<=0 || round<=0 || !idlePhone(app) ||
                    !app.getSystemService(UserManager.class).isUserUnlocked() ||
                    !Connection.allowed(app,true) || !ProcessLoss.confirmed(app,generation) ||
                    !idlePhone(app)) return;
            DirectService.scheduler(app,true).offerRecovery(intent);
        } catch (RuntimeException unavailable) {
            // The original job remains independent of this optional signal.
        }
    }

    // Called on the main thread. A job that lost its owner cannot become a watch sender.
    static boolean candidate(Context context,JobParameters params) {
        try {
            var args=params.getExtras();
            var app=context.getApplicationContext();
            boolean extra=args.getBoolean("recoveryOffer",false);
            return idlePhone(app) &&
                args.getBoolean("regularDirect",false) && !args.getBoolean("longWatch",true) &&
                args.getLong("due",-1)>0 && args.getLong("target",-1)>0 &&
                (extra ? params.getJobId()==SyncJobs.RECOVERY &&
                    !args.getBoolean("signal",false) && !args.getBoolean("listener",false) :
                    SyncJobs.Companion.ownsRound(params.getJobId(),args.getInt("round",0)));
        } catch (RuntimeException unavailable) { return false; }
    }

    // All acquisition, storage and radio work is serialized with the service and enrollment.
    static void begin(DirectJob job,DirectJob.Task task) {
        ColdReceive receiver=null;
        try {
            Context app=job.getApplicationContext();
            var args=task.params.getExtras();
            long target=args.getLong("target",-1),due=args.getLong("due",-1);
            if (!task.live() || DirectService.active!=null || !candidate(job,task.params) ||
                    !SyncSchedule.eligible(System.currentTimeMillis(),SystemClock.elapsedRealtime(),target,due,false) ||
                    !app.getSystemService(UserManager.class).isUserUnlocked() ||
                    !ProcessLoss.confirmed(app,args.getLong("base",-1)) ||
                    !new File(app.getNoBackupFilesDir(),"health.db").isFile() ||
                    !Connection.allowed(app,true)) return;
            var queue=Vault.Companion.open(app).getSync();
            var saved=queue.savedAuto();
            if (saved==null || saved.getCleanupRequired() || saved.getStart()<=0) return;
            receiver=new ColdReceive(app,task,saved.getStart(),target,due);
            current=receiver;
            receiver.open(queue);
        } catch (Exception unavailable) {
            if (receiver!=null) receiver.finish("BLOCKED");
        } finally {
            if (receiver==null) task.finish();
        }
    }

    private boolean live() {
        long now=SystemClock.elapsedRealtime();
        return current==this && !cancelled && task.live() && DirectService.active==null &&
            !Enrollment.inProgress() && now>=due && now-due<44000L;
    }

    private void check(boolean ok) {
        if (!ok || !live()) throw new IllegalStateException();
    }

    private void open(local.health.storage.SyncQueue queue) throws Exception {
        check(true);
        var identity=new Connection(app);
        byte[] ticket=identity.ticket();
        try {
            int boot=Settings.Global.getInt(app.getContentResolver(),Settings.Global.BOOT_COUNT,-1);
            int power=app.getSystemService(BatteryManager.class).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            check(boot>=0 && EventPolicy.INSTANCE.powerIssue(power)==null && Connection.ready(app,true));
            check(queue.accepts(identity.scope()));
            var timing=queue.savedWindow(start,boot,System.currentTimeMillis(),SystemClock.elapsedRealtime(),ticket);
            check(timing!=null && timing.getDue()==due && timing.getTarget()==target);
            check(queue.claimRecoveredReceive(start,boot,System.currentTimeMillis(),SystemClock.elapsedRealtime(),ticket,timing));
            var plan=new RunPlan(SystemClock.elapsedRealtimeNanos(),true,true);
            check(plan.begin(plan.generation,plan.request(0)));
            window=plan.open(SystemClock::elapsedRealtime,this::live);
            var pipe=identity.stream(queue,window);
            check(identity.matches(ticket) && Connection.ready(app,true) &&
                queue.permitsAuto(start,boot,SystemClock.elapsedRealtime(),ticket));
            radio=new Radio(app,Connection.IO.getLooper(),identity,pipe,Connection.SYNC,true,false,true,this);
            long now=SystemClock.elapsedRealtime();
            check(SyncSchedule.eligible(System.currentTimeMillis(),now,target,due,false));
            check(Connection.IO.postDelayed(timeout,44000L-(now-due)));
            announced=true;
            DirectService.recoveryStatus(true);
            check(window.allowed());
            radio.start();
        } finally { Arrays.fill(ticket,(byte)0); }
    }

    static void interrupted(DirectJob.Task task) {
        var receiver=current;
        if (receiver!=null && receiver.task==task) receiver.finish("INTERRUPTED");
    }

    // Invalidate admission synchronously, even while the IO looper is handling the last frame.
    static void cancel(long expected,boolean withdraw) {
        var receiver=current;
        if (receiver==null || (expected>0 && receiver.start!=expected)) return;
        receiver.cancelled=true;
        Connection.IO.post(()->{
            receiver.finish("INTERRUPTED");
            if (withdraw) DirectService.withdrawIdle(receiver.app,receiver.start);
        });
    }

    @Override public void stage(String next) { }
    @Override public void finish(String outcome) {
        if (done) return;
        done=true;
        cancelled=true;
        Connection.IO.removeCallbacks(timeout);
        if (window!=null) window.close();
        try {
            if (radio!=null) radio.close();
        } finally {
            if (current==this) current=null;
            if (announced) DirectService.recoveryStatus(false);
            task.finish();
        }
    }
}
