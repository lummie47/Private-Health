package local.health.direct;

import android.content.Context;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import local.health.link.PairKeys;

/** Keep the watch-only restoration check on the same thread as pairing and radio operations. */
public final class WatchRestore {
    private WatchRestore() {}

    public static CompletableFuture<Integer> guarded(Context app, Callable<Integer> operation) {
        CompletableFuture<Integer> result=new CompletableFuture<>();
        if (!Connection.IO.post(()->{
            try {
                if (Connection.isPhone(app) || DirectService.active!=null ||
                        new Connection(app).state()!=PairKeys.State.EMPTY)
                    throw new IllegalStateException();
                result.complete(operation.call());
            } catch (Exception failed) { result.completeExceptionally(failed); }
        })) result.completeExceptionally(new IllegalStateException());
        return result;
    }
}
