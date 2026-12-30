package local.health.direct;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** Recheck an existing authorization when the owner opens either personal app. */
public final class PersonalApp extends Application implements Application.ActivityLifecycleCallbacks {
    @Override public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(this);
    }

    @Override public void onActivityResumed(Activity activity) {
        if (DirectService.active==null && !ColdReceive.busy() &&
                (activity instanceof LinkActivity || activity.getClass().getSimpleName().equals("MainActivity")))
            BootResume.foreground(this);
    }

    @Override public void onActivityCreated(Activity a,Bundle state) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a,Bundle state) {}
    @Override public void onActivityDestroyed(Activity a) {}
}
