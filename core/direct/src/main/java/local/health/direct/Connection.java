package local.health.direct;

import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import local.health.link.PairKeys;
import local.health.link.QueueFlow;
import local.health.link.SecurePipe;
import local.health.storage.SyncSession;
import local.health.storage.Vault;
import java.util.UUID;

/** All stateful link work, including trust changes, runs on this single non-UI thread. */
final class Connection extends PairKeys {
    static final UUID ENROLL=UUID.fromString("65bad550-4d22-4617-9690-b8ac74184407");
    static final UUID SYNC=UUID.fromString("7e06a117-c2f9-4ad2-98d7-bb313a189f52");
    static final Handler MAIN=new Handler(Looper.getMainLooper());
    static final Handler IO;
    static {
        HandlerThread thread=new HandlerThread("local-link");
        thread.start();
        IO=new Handler(thread.getLooper());
    }

    static boolean isPhone(Context context) {
        boolean phone=!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH);
        String expected=context.getString(phone?R.string.direct_phone_host:R.string.direct_watch_host);
        if (!expected.equals(context.getPackageName())) throw new IllegalStateException();
        return phone;
    }

    static String[] permissions(boolean phone) {
        return new String[]{"android.permission.BLUETOOTH_CONNECT",
            phone?"android.permission.BLUETOOTH_ADVERTISE":"android.permission.BLUETOOTH_SCAN"};
    }

    static boolean allowed(Context context,boolean phone) {
        for (String p:permissions(phone)) {
            if (context.checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    @android.annotation.SuppressLint("MissingPermission")
    static boolean ready(Context ctx,boolean phone) {
        if (!allowed(ctx,phone) || !ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
            return false;
        var adapter=ctx.getSystemService(BluetoothManager.class).getAdapter();
        return adapter!=null && adapter.isEnabled() && (phone ? adapter.getBluetoothLeAdvertiser()!=null :
            adapter.getBluetoothLeScanner()!=null);
    }

    private final Context app;
    Connection(Context context) throws Exception {
        super(context.getNoBackupFilesDir(), isPhone(context));
        app=context.getApplicationContext();
    }

    private RunPlan.Window window;
    @Override public boolean receptionActive() { return transferAllowed(); }
    @Override protected boolean transferAllowed() { return window!=null && window.allowed(); }

    @Override protected void onBinding(byte[] pins, State prior) throws Exception {
        // Never reassign existing cursors to a new pair after local revocation.
        check(Vault.Companion.open(app).getSync().accepts(scopeFor(pins)));
    }

    SecurePipe stream(local.health.storage.SyncQueue queue,RunPlan.Window admission) throws Exception {
        check(window==null && admission.allowed());
        window=admission;
        String scope=scope();
        check(queue.accepts(scope));
        SyncSession session=SyncSession.direct(phone,queue.guarded(admission::allowed),scope,()->{
            if (!transferAllowed() || !current()) return null;
            String active=scope();
            return transferAllowed()?active:null;
        },admission::remainingMs);
        session.observeProgress(admission.mayContinue(),admission::confirmed);
        return exchange(new QueueFlow(session));
    }
}
