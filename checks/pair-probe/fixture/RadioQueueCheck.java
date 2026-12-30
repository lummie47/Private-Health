package local.health.link;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import local.health.checks.DirectStreamTest.Memory;
import local.health.link.RadioStreamCheck.Identity;
import local.health.protocol.MarkKind;
import local.health.protocol.SyncItem;
import local.health.storage.SyncSession;

/** Real framing and receipt protocol over two in-memory TLS engines and simulated ATT callbacks. */
public final class RadioQueueCheck {
    private static final String SCOPE="b".repeat(64);

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static QueueFlow flow(boolean phone,Memory db) {
        return new QueueFlow(new SyncSession(phone,db,SCOPE,()->SCOPE,true));
    }

    private static QueueFlow direct(boolean phone,Memory db) {
        return new QueueFlow(SyncSession.direct(phone,db,SCOPE,()->SCOPE,()->phone?44000L:35000L));
    }

    private static void backlog(Identity watch,Identity phone,Identity other) throws Exception {
        List<SyncItem> input=new ArrayList<>();
        for (int i=1;i<=193;i++)
            input.add(new SyncItem.Mark(new UUID(2,i).toString(),MarkKind.AWAKE,1000L+i,"UTC",null));
        Memory tx=new Memory(input),rx=new Memory(List.of());
        var sender=direct(false,tx);
        var receiver=direct(true,rx);
        RadioStreamCheck.exercise(watch,phone,other,0,false,sender,receiver,()->receiver.packets()==12);
        check(sender.packets()==11 && tx.pendingCount()==105 && rx.getReceived().size()==96);
        var retry=direct(false,tx);
        var sink=direct(true,rx);
        RadioStreamCheck.exercise(watch,phone,other,0,true,retry,sink,()->false);
        check(sink.duplicates()==1 && retry.packets()==14 && sink.packets()==14);
        check(tx.pendingCount()==0 && rx.getReceived().equals(input));

        Memory upgraded=new Memory(input),destination=new Memory(List.of());
        upgraded.setWide(true);
        var first=direct(false,upgraded);
        var ingest=direct(true,destination);
        RadioStreamCheck.exercise(watch,phone,other,0,false,first,ingest,()->ingest.packets()==4);
        check(first.packets()==3 && upgraded.pendingCount()==97 && destination.getReceived().size()==128);
        var replay=direct(false,upgraded);
        var target=direct(true,destination);
        RadioStreamCheck.exercise(watch,phone,other,0,true,replay,target,()->false);
        check(replay.packets()==4 && target.duplicates()==1 && upgraded.pendingCount()==0);
        check(destination.getReceived().equals(input));
        System.out.println("Direct GATT: 32-row batches, lost fourth receipt, recovery without duplicates");
    }

    private static void exercise(Identity watch,Identity phone,Identity other,int at,boolean append) throws Exception {
        List<SyncItem> rows=new ArrayList<>();
        for (int i=1;i<=17;i++)
            rows.add(new SyncItem.Mark(new UUID(1,i).toString(),MarkKind.AWAKE,1000L+i,"UTC",null));
        Memory tx=new Memory(rows),rx=new Memory(List.of());
        int committed=Math.min(8*at,rows.size()),confirmed=(at-1)*8;
        var sender=flow(false,tx);
        var receiver=flow(true,rx);
        RadioStreamCheck.exercise(watch,phone,other,0,false,sender,receiver,()->receiver.packets()==at);
        check(receiver.packets()==at && sender.packets()==at-1);
        check(tx.pendingCount()==17-confirmed && rx.getReceived().equals(rows.subList(0,committed)));
        int prepared=tx.getPrepared();

        // Grow the outbox while the last receipt has not reached the watch.
        // A cancellation remains a separate event, even if its mark is already on the phone.
        if (append) for (int i=1;i<=6;i++)
            rows.add(new SyncItem.Mark(new UUID(1,i).toString(),MarkKind.AWAKE,1000L+i,"UTC",2000L+i));
        for (int wrong=1;wrong<=2;wrong++) {
            RadioStreamCheck.exercise(watch,phone,other,wrong,true,flow(false,tx),flow(true,rx),()->false);
            check(tx.getPrepared()==prepared && tx.pendingCount()==rows.size()-confirmed);
            check(rx.getReceived().equals(rows.subList(0,committed)));
        }

        var retry=flow(false,tx);
        var sink=flow(true,rx);
        RadioStreamCheck.exercise(watch,phone,other,0,true,retry,sink,()->false);
        check(retry.packets()==sink.packets() && sink.duplicates()==1);
        check(sink.packets()==1+(rows.size()-committed+7)/8);
        check((committed==rows.size()?"EVENT_DUPLICATE":"EVENT_RECEIVED").equals(sink.result()));
        check(tx.pendingCount()==0 && rx.getReceived().equals(rows));
    }

    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        var watch=Identity.read(root.resolve("watch"));
        var phone=Identity.read(root.resolve("phone"));
        var other=Identity.read(root.resolve("other"));
        for (int at=1;at<=3;at++) for (boolean append:new boolean[]{false,true})
            exercise(watch,phone,other,at,append);
        backlog(watch,phone,other);
        System.out.println("Direct GATT: 193 changes, interruption after packet 12, duplicate ACK, outbox empty");
        System.out.println("GATT queue: 6 receipt interruptions, 12 refused peers, 6 verified recoveries");
    }
}
