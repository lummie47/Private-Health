package local.health.direct;

import android.content.Context;
import android.os.Looper;
import local.health.link.PairKeys;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Serialize the entire import with trust changes, before even opening a document. */
public final class PhoneRestore {
    private PhoneRestore() {}

    public static Integer beforePairing(Context context,Callable<Integer> operation) throws Exception {
        Context app=context.getApplicationContext();
        if (Looper.myLooper()==Connection.IO.getLooper() || Looper.myLooper()==Looper.getMainLooper())
            throw new IllegalStateException();
        FutureTask<Integer> task=new FutureTask<>(()->{
            if (!Connection.isPhone(app) || DirectService.active!=null || ColdReceive.busy() || Enrollment.inProgress() ||
                    new Connection(app).state()!=PairKeys.State.EMPTY) return null;
            return operation.call();
        });
        if (!Connection.IO.post(task)) throw new IllegalStateException();
        return task.get();
    }
}
