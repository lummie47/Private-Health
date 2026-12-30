package local.health.link;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import local.health.checks.DirectStreamTest.Memory;
import local.health.direct.VirtualWatch;
import local.health.link.RadioStreamCheck.Identity;
import local.health.protocol.MarkKind;
import local.health.protocol.SyncItem;
import local.health.storage.SyncSession;

/** One local scenario from queue admission through encrypted frames and receipts.
 * The clock drives policy only. The ATT callbacks are simulated, not energy measurements. */
public final class EventDayCheck {
    private static final String SCOPE="a".repeat(64);
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private static QueueFlow flow(boolean phone,Memory db,VirtualWatch watch) {
        return new QueueFlow(SyncSession.direct(phone,db,SCOPE,()->SCOPE,()->phone ? 44000L : watch.remaining()));
    }

    private static void append(List<SyncItem> rows) {
        int i=rows.size()+1;
        rows.add(new SyncItem.Mark(new UUID(3,i).toString(),MarkKind.AWAKE,300000L*i,"UTC",null));
    }

    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        var sender=Identity.read(root.resolve("watch"));
        var receiver=Identity.read(root.resolve("phone"));
        var stranger=Identity.read(root.resolve("other"));
        var watch=new VirtualWatch();
        var rows=new ArrayList<SyncItem>();
        var tx=new Memory(rows);
        tx.setWide(true);
        var rx=new Memory(List.of());
        for (long t=0;t<86400000L;t+=300000L) {
            append(rows);
            if (watch.event(t,0,tx.pendingCount(),false)) watch.finish("TIMEOUT_SCAN",15000);
        }
        check(watch.starts()==76 && tx.pendingCount()==288 && tx.getPrepared()==0);
        long now=86400000L;
        check(watch.event(now,0,tx.pendingCount(),true));
        var first=flow(false,tx,watch);
        var sink=flow(true,rx,watch);
        RadioStreamCheck.exercise(sender,receiver,stranger,0,false,first,sink,()->sink.packets()==4);
        watch.finish("LOST_TLS",2000);
        check(first.packets()==3 && tx.pendingCount()==192 && rx.getReceived().size()==128);
        check(!watch.event(now+2100,96,tx.pendingCount(),false));
        append(rows);
        check(!watch.event(now+3000,96,tx.pendingCount(),false));
        append(rows);
        check(watch.event(now+902000,96,tx.pendingCount(),false) && watch.starts()==78);
        int prepared=tx.getPrepared();
        RadioStreamCheck.exercise(sender,receiver,stranger,1,false,flow(false,tx,watch),flow(true,rx,watch),()->false);
        watch.finish("PIN_REJECTED",1000);
        check(tx.getPrepared()==prepared && tx.pendingCount()==194 && rx.getReceived().size()==128);
        check(watch.event(now+904000,96,tx.pendingCount(),true));
        var retry=flow(false,tx,watch);
        var target=flow(true,rx,watch);
        RadioStreamCheck.exercise(sender,receiver,stranger,0,true,retry,target,()->false);
        check("EVENT_ACK".equals(retry.result()) && target.duplicates()==1);
        watch.finish(retry.result(),5000);
        check(tx.pendingCount()==0 && rx.getReceived().equals(rows));
        for (int i=0;i<1000;i++) check(!watch.event(now+910000+i,rows.size(),0,true));
        check(watch.starts()==79);
        System.out.println("Virtual day: 288 arrivals, 76 failed searches, lost receipt, refused peer, 290/290 unique changes, empty queue, 0 idle starts");

        // No new observation or Bluetooth reconnection after the last failed night transfer.
        var night=new VirtualWatch();
        var batch=new ArrayList<SyncItem>();
        for (int i=0;i<64;i++) append(batch);
        var source=new Memory(batch);
        source.setWide(true);
        var destination=new Memory(List.of());
        check(night.event(0,0,source.pendingCount(),false));
        night.finish("TIMEOUT_SCAN",15000);
        append(batch);
        check(night.event(20000,0,source.pendingCount(),false));
        night.finish("TIMEOUT_DISCOVER",10000);
        check(!night.wake(31000,0,65,false));
        check(night.wake(32000,0,65,true));
        night.finish("TIMEOUT_SCAN",15000);
        for (int i=0;i<1000;i++) {
            long at=48000L+i;
            check(!night.wake(at,0,65,true) && !night.wake(at,0,65,false) && !night.event(at,0,65,true));
        }
        long morning=8*3600000L;
        check(!night.event(morning,0,65,false)); // The original unchanged-tail guard still applies.
        check(night.wake(morning,0,source.pendingCount(),false));
        var send=flow(false,source,night);
        RadioStreamCheck.exercise(sender,receiver,stranger,0,true,send,flow(true,destination,night),()->false);
        check("EVENT_ACK".equals(send.result()));
        night.finish(send.result(),3000);
        check(destination.getReceived().equals(batch) && source.pendingCount()==0);
        for(int i=0;i<1000;i++) check(!night.wake(morning+4000+i,65,0,i%2==0));
        check(night.starts()==4);
        System.out.println("Virtual night: unchanged queue after 8 h, 65/65 delivered on screen wake, ACK, empty queue, no idle scans");
    }
}
