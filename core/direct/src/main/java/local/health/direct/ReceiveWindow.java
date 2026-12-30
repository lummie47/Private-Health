package local.health.direct;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** A wake signal never opens the vault or the radio. */
public final class ReceiveWindow extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent intent) {
        if (!BuildConfig.DEBUG) return;
        var instance=DirectService.active;
        if (intent==null) return;
        Context app=context.getApplicationContext();
        var done=goAsync();
        if (!Connection.IO.post(()->{
            try {
                if (instance!=null) instance.signal(intent);
                else ColdReceive.wake(app,intent);
            } finally { done.finish(); }
        })) done.finish();
    }
}
