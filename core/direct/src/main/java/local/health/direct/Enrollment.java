package local.health.direct;

import android.content.Context;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.Locale;
import javax.net.ssl.SSLEngine;
import local.health.link.Radio;
import local.health.link.SecurePipe;

/** A single visible enrollment attempt. Never persist or log the comparison string. */
final class Enrollment implements SecurePipe.Host, Radio.Listener {
    interface Screen {
        boolean show(Enrollment source,String comparison);
        void progress(Enrollment source,String stage);
        void ended(Enrollment source,String outcome);
    }
    private final Screen screen;
    private final Context app;
    private final long deadline=SystemClock.elapsedRealtime()+120000;
    private final Runnable timeout=()->finish("EXPIRED");
    private static volatile Enrollment owner;
    static boolean inProgress() { return owner!=null; }
    private volatile boolean cancelled,done;
    private boolean delivered; // UI thread only
    private boolean shown,confirmed,saved,activated; // link thread only
    private Connection identity;
    private Radio radio;
    private SecurePipe pipe;

    Enrollment(Context context, Screen screen) {
        this.app=context.getApplicationContext();
        this.screen=screen;
    }

    private boolean live() {
        return owner==this && !done && !cancelled && SystemClock.elapsedRealtime()<deadline && DirectService.active==null;
    }

    boolean begin() {
        if (cancelled || done || SystemClock.elapsedRealtime()>=deadline ||
            owner!=null || DirectService.active!=null) return false;
        owner=this;
        Connection.IO.post(()->{
            try {
                boolean phone=Connection.isPhone(app);
                if (!live() || !Connection.ready(app,phone)) { finish("NO_BT"); return; }
                identity=new Connection(app);
                pipe=identity.enroll(this);
                radio=new Radio(app,Connection.IO.getLooper(),identity,pipe,Connection.ENROLL,phone,true,false,this);
                Connection.IO.postDelayed(timeout,Math.max(1,deadline-SystemClock.elapsedRealtime()));
                radio.start();
            } catch (Exception failure) { finish("BLOCKED"); }
        });
        return true;
    }

    @Override public void compare(SSLEngine engine,byte[] context) throws Exception {
        if (!live() || shown || !android.net.ssl.SSLEngines.isSupportedEngine(engine)) throw new IllegalStateException();
        byte[] bytes=android.net.ssl.SSLEngines.exportKeyingMaterial(engine,"EXPORTER-Private-Health-v1",context,6);
        if (bytes==null || bytes.length!=6) throw new IllegalStateException();
        StringBuilder text=new StringBuilder();
        for (int i=0;i<bytes.length;i++) {
            if (i==2 || i==4) text.append(' ');
            text.append(String.format(Locale.ROOT,"%02X",bytes[i]&255));
        }
        Arrays.fill(bytes,(byte)0);
        shown=true;
        Connection.MAIN.post(()->{
            if (!live()) return;
            delivered=screen.show(this,text.toString());
            if (!delivered) cancel();
        });
    }

    void approve() {
        if (!delivered || !live()) return;
        Connection.IO.post(()->{
            if (!live() || !shown || confirmed) return;
            confirmed=true;
            try { pipe.confirm(); } catch (Exception failure) { finish("BLOCKED"); }
        });
    }

    @Override public void remember(byte[] pins) throws Exception {
        if (!live() || !confirmed || saved) throw new IllegalStateException();
        identity.save(pins);
        saved=true;
    }

    @Override public void activate() throws Exception {
        if (!live() || !confirmed || !saved || activated) throw new IllegalStateException();
        identity.activate();
        activated=true;
    }

    void cancel() {
        cancelled=true;
        Connection.IO.post(()->finish("OFF"));
    }

    @Override public void stage(String stage) {
        if (shown || !live()) return;
        Connection.MAIN.post(()->{
            if (live() && !delivered) screen.progress(this,stage);
        });
    }
    @Override public void finish(String result) {
        if (done) return;
        done=true;
        Connection.IO.removeCallbacks(timeout);
        if (radio!=null) radio.close();
        radio=null;
        pipe=null;
        if (owner==this) owner=null;
        Connection.MAIN.post(()->screen.ended(this,result));
    }
}
