package local.health.direct;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.HashMap;
import local.health.storage.SyncJobs;

/** Stop callbacks arrive on the main thread while delivery runs on the link thread. */
public final class DirectJob extends JobService {
    private final HashMap<Integer,Task> tasks=new HashMap<>();

    final class Task {
        final DirectService owner;
        final JobParameters params;
        private volatile JobParameters stop;

        Task(DirectService service,JobParameters args) { owner=service; params=args; }

        boolean live() { return stop==null; }

        // Android may parcel a fresh object. A late stop for a recycled ID
        // must never close a newer round or its expedited replacement.
        boolean matches(JobParameters other) {
            var a=params.getExtras();
            var b=other.getExtras();
            return params.getJobId()==other.getJobId() && b.getInt("part")==SyncJobs.PART &&
                a.getLong("base",-1)==b.getLong("base",-1) && a.getInt("round",0)==b.getInt("round",0) &&
                a.getBoolean("signal",false)==b.getBoolean("signal",false);
        }

        JobParameters finish() {
            boolean notify;
            synchronized (tasks) {
                notify=tasks.remove(params.getJobId(),this);
            }
            if (notify) jobFinished(params,false);
            return stop;
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        if (!BuildConfig.DEBUG) return false;
        var instance=DirectService.active;
        var args=params.getExtras();
        if (args.getInt("part")!=SyncJobs.PART ||
                args.getLong("base",-1)<=0 || args.getInt("round",0)<=0) return false;
        if (instance!=null && params.getJobId()==SyncJobs.RECOVERY) return false;
        if (instance==null && !ColdReceive.candidate(this,params)) return false;
        var task=new Task(instance,params);
        synchronized (tasks) {
            if (tasks.putIfAbsent(params.getJobId(),task)!=null) return false;
            if (Connection.IO.post(()->{
                if (instance==null) ColdReceive.begin(this,task);
                else instance.begin(task);
            })) return true;
            tasks.remove(params.getJobId(),task);
            return false;
        }
    }

    @Override public boolean onStopJob(JobParameters params) {
        Task task;
        synchronized (tasks) {
            task=tasks.get(params.getJobId());
            if (task==null || !task.matches(params)) return false;
            task.stop=params;
            tasks.remove(params.getJobId());
        }
        Connection.IO.post(()->{
            if (task.owner==null) ColdReceive.interrupted(task);
            else task.owner.interrupted(task);
        });
        return false;
    }
}
