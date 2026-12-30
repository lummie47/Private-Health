package local.health.direct;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;
import android.provider.Settings;
import java.io.File;
import java.util.Arrays;

/** Registered in the integrated release and the opt-in isolated reboot trial. */
public final class BootResume extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent event) {
        boolean upgrade=Intent.ACTION_MY_PACKAGE_REPLACED.equals(event.getAction());
        if ((!upgrade && !Intent.ACTION_BOOT_COMPLETED.equals(event.getAction())) || !eligible(context)) return;
        var app=context.getApplicationContext();
        var result=goAsync();
        if (!Connection.IO.post(()->resume(app,upgrade,false,result))) result.finish();
    }

    private static boolean eligible(Context context) {
        return context.getSystemService(UserManager.class).isUserUnlocked() &&
            (context.getApplicationContext() instanceof DirectService.QueueOwner ||
                new File(context.getNoBackupFilesDir(),"health.db").isFile());
    }

    static void foreground(Context app) {
        Connection.IO.post(()->{
            if (eligible(app)) resume(app,true,true,null);
        });
    }

    private static void resume(Context app,boolean sameBoot,boolean fallback,PendingResult result) {
            byte[] ticket=null;
            try {
                if (DirectService.active!=null || Enrollment.inProgress() ||
                    !Connection.allowed(app,Connection.isPhone(app))) return;
                var identity=new Connection(app);
                ticket=identity.ticket();
                int boot=Settings.Global.getInt(app.getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                var queue=DirectService.queueFor(app);
                long start=sameBoot?queue.sameBootSession(boot,android.os.SystemClock.elapsedRealtime(),ticket):0;
                if (!sameBoot || (fallback && start<=0)) {
                    sameBoot=false;
                    start=queue.bootSession(boot,ticket);
                }
                if (start<=0 || !identity.matches(ticket) || !queue.accepts(identity.scope())) return;
                app.startForegroundService(new Intent(app,DirectService.class).setAction(DirectService.AUTO)
                    .putExtra(DirectService.STARTED,start)
                    .putExtra(sameBoot?DirectService.RESTORE:DirectService.FROM_BOOT,true));
            } catch (Exception unavailable) {
                // Denied service start or unavailable credential storage: leave the queue untouched.
            } finally {
                if (ticket!=null) Arrays.fill(ticket,(byte)0);
                if (result!=null) result.finish();
            }
    }
}
