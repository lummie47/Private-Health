package local.health.direct;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Diagnostic veto only. No ticket, peer, database contents or user identifier goes to Android. */
final class ProcessLoss {
    private ProcessLoss() {}

    // Same non-secret generation already given to JobScheduler. One marker per service, not per record.
    private static byte[] marker(long generation) {
        return ByteBuffer.allocate(12).putInt(0x50485201).putLong(generation).array();
    }

    static void mark(Context context,long generation) {
        try {
            if (generation>0 && ActivityManager.isLowMemoryKillReportSupported())
                context.getSystemService(ActivityManager.class).setProcessStateSummary(marker(generation));
        } catch (RuntimeException unavailable) {
            // Throttling or unavailable diagnostics must not stop a live foreground service.
        }
    }

    static boolean confirmed(Context context,long generation) {
        try {
            if (generation<=0 || !ActivityManager.isLowMemoryKillReportSupported()) return false;
            long marked=generation/1_000_000L;
            long born=Process.getStartElapsedRealtime();
            if (marked>=born) return false;
            // Never search past a more recent user stop, update or unclassified exit.
            var exits=context.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(context.getPackageName(),0,1);
            if (exits.size()!=1) return false;
            var exit=exits.get(0);
            long now=SystemClock.elapsedRealtime();
            long wall=System.currentTimeMillis();
            long ended=exit.getTimestamp();
            return now>=born && ended>0 && ended<=wall && wall-ended<=now-marked &&
                    exit.getReason()==ApplicationExitInfo.REASON_LOW_MEMORY &&
                    exit.getRealUid()==Process.myUid() && exit.getPackageUid()==Process.myUid() &&
                    Application.getProcessName().equals(exit.getProcessName()) &&
                    Arrays.equals(marker(generation),exit.getProcessStateSummary());
        } catch (RuntimeException unavailable) { return false; }
    }
}
