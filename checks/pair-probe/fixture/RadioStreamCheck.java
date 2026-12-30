package local.health.link;

import android.bluetooth.*;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.os.Handler;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.UUID;

/** Drive the real Radio and SecurePipe together, with Android callbacks relayed only in RAM. */
public final class RadioStreamCheck {
    record Identity(PrivateKey key,X509Certificate cert) {
        static Identity read(Path path) throws Exception {
            KeyStore store=KeyStore.getInstance("PKCS12");
            char[] password="temporary".toCharArray();
            try (var in=Files.newInputStream(path)) { store.load(in,password); }
            return new Identity((PrivateKey)store.getKey("test",password),
                    (X509Certificate)store.getCertificate("test"));
        }
        byte[] pin() throws Exception {
            return MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
        }
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private static final class Endpoint implements SecurePipe.Flow,Radio.Listener {
        final PairKeys keys=new PairKeys();
        final boolean phone;
        final Radio radio;
        String outcome;
        int starts,received;
        Endpoint(boolean phone,Identity own,Identity peer,SecurePipe.Flow transfer) throws Exception {
            this.phone=phone;
            keys.delivery.exchange=transfer==null?this:transfer;
            Radio.Incoming factory=()->new SecurePipe(!phone,own.key,own.cert,peer.pin(),null,keys.delivery.exchange,false);
            radio=phone ? Radio.listen(null,null,keys,null,this,factory)
                : new Radio(null,null,keys,factory.open(),null,false,false,true,this);
        }
        public void stage(String next) {}
        public void finish(String value) { check(outcome==null); outcome=value; }
        public boolean wide() { return true; }
        public byte[] start() {
            check(++starts==1);
            return phone ? null : new byte[]{12};
        }
        public byte[] receive(byte b) {
            check(starts==1 && ++received==1 && b==(phone?12:34));
            return phone ? new byte[]{34} : null;
        }
        public boolean finished() { return received==1; }
        public String result() { check(finished()); return phone?"EVENT_RECEIVED":"EVENT_ACK"; }
    }

    private static Field field(String name) throws Exception {
        Field f=Radio.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void event(Object callback,String name,Object... args) throws Exception {
        for (var method:callback.getClass().getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getParameterCount()==args.length) {
                method.invoke(callback,args);
                return;
            }
        }
        throw new AssertionError(name);
    }

    static void exercise(Identity watch,Identity phone,Identity other,int wrong,boolean silent,
                         SecurePipe.Flow outgoing,SecurePipe.Flow incoming,
                         java.util.function.BooleanSupplier cut) throws Exception {
        check((outgoing==null)==(incoming==null));
        Handler.due.clear();
        SystemClock.now=100;
        Endpoint tx=new Endpoint(false,watch,wrong==1?other:phone,outgoing);
        Endpoint rx=new Endpoint(true,phone,wrong==2?other:watch,incoming);
        Object central=field("central").get(tx.radio),peripheral=field("peripheral").get(rx.radio);
        var ad=new BluetoothLeAdvertiser();
        var server=new BluetoothGattServer();
        var device=new BluetoothDevice();
        field("phase").set(rx.radio,"READY");
        field("server").set(rx.radio,server);
        field("advertiser").set(rx.radio,ad);
        check(field("pipe").get(rx.radio)==null && rx.starts==0);
        SystemClock.now+=7200000;
        check(field("pipe").get(rx.radio)==null && rx.outcome==null);
        field("searchStart").setLong(tx.radio,SystemClock.now);
        field("verifyRoute").setBoolean(tx.radio,true);
        var connect=Radio.class.getDeclaredMethod("connect",BluetoothDevice.class);
        connect.setAccessible(true);
        connect.invoke(tx.radio,device);
        BluetoothGatt client=null;
        BluetoothGattCharacteristic c=null;
        int id=0;
        for (int attempt=0;attempt<=(silent?1:0);attempt++) {
            client=device.latest;
            event(central,"onConnectionStateChange",client,0,2);
            Handler.next();
            event(central,"onServicesDiscovered",client,0);
            c=(BluetoothGattCharacteristic)field("channel").get(tx.radio);
            c.id=(UUID)field("FIELD").get(null);
            check(client.probes==1 && client.requests==0 && tx.radio.operations()==0);
            if (silent && attempt==0) {
                Handler.next();
                Handler.next();
                check(client.closed && device.latest!=client);
            }
        }
        var route=(BluetoothGattCharacteristic)field("route").get(tx.radio);
        check(route!=null && route!=c && !route.getUuid().equals(c.getUuid()));
        event(peripheral,"onCharacteristicReadRequest",device,++id,0,route);
        check(server.lastStatus==0 && server.response.length==0);
        check(field("pipe").get(rx.radio)==null);
        event(peripheral,"onCharacteristicWriteRequest",device,++id,c,false,true,0,new byte[]{1});
        check(server.lastStatus!=0 && field("pipe").get(rx.radio)==null);
        event(peripheral,"onCharacteristicReadRequest",device,++id,0,route);
        check(server.lastStatus==0 && server.response.length==0);
        check(tx.starts==0 && rx.starts==0 && field("writer").get(rx.radio)==null && ad.stops==0);
        event(central,"onCharacteristicRead",client,route,server.response,server.lastStatus);
        check(client.requests==1);
        event(peripheral,"onMtuChanged",device,247);
        event(central,"onMtuChanged",client,247,0);
        int consumed=1;
        var second=new BluetoothDevice();
        boolean rejectedSecond=false;
        for (int turn=0;turn<240 && tx.outcome==null && rx.outcome==null;turn++) {
            if (client.sent!=null) {
                byte[] frame=client.sent;
                client.sent=null;
                event(peripheral,"onCharacteristicWriteRequest",device,++id,c,false,true,0,frame);
                check(server.responses==id);
                if (cut.getAsBoolean()) {
                    check(server.lastStatus==0 && tx.outcome==null && rx.outcome==null);
                    tx.radio.close();
                    rx.radio.close();
                    check(server.closed && client.closed && Handler.due.isEmpty());
                    return;
                }
                int status=server.lastStatus;
                if (!rejectedSecond && status==0 && rx.outcome==null) {
                    // A second OS connection cannot consume a pending reply or take
                    // the writer slot, even if it supplies the same bytes.
                    event(peripheral,"onConnectionStateChange",second,0,2);
                    event(peripheral,"onCharacteristicReadRequest",second,++id,0,c);
                    check(server.responses==id && server.lastStatus!=0 && server.response==null);
                    event(peripheral,"onCharacteristicWriteRequest",second,++id,c,false,true,0,frame.clone());
                    check(server.responses==id && server.lastStatus!=0 && server.response==null);
                    event(peripheral,"onConnectionStateChange",second,0,0);
                    check(rx.outcome==null && field("writer").get(rx.radio)==device);
                    rejectedSecond=true;
                }
                event(central,"onCharacteristicWrite",client,c,status);
            } else if (consumed<client.probes) {
                consumed++;
                event(peripheral,"onCharacteristicReadRequest",device,++id,0,c);
                check(server.responses==id);
                event(central,"onCharacteristicRead",client,c,server.response,server.lastStatus);
            } else {
                check(!Handler.due.isEmpty());
                Handler.next();
            }
        }
        check(rejectedSecond && ad.stops==1 && tx.radio.reconnects()==(silent?1:0));
        if (wrong==0) {
            check("EVENT_ACK".equals(tx.outcome));
            event(peripheral,"onConnectionStateChange",device,0,0);
            if (outgoing==null) {
                check("EVENT_RECEIVED".equals(rx.outcome));
                check(tx.received==1 && rx.received==1);
            } else {
                check(outgoing.finished() && incoming.finished());
                check(rx.outcome.equals(incoming.result()));
            }
        } else {
            check("PIN_REJECTED".equals(wrong==1?tx.outcome:rx.outcome));
            check(tx.starts==0 && rx.starts==0 && tx.received==0 && rx.received==0);
            check(second.latest==null && device.latest==client);
        }
        tx.radio.close();
        rx.radio.close();
        check(server.closed && client.closed && Handler.due.isEmpty());
    }

    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        var watch=Identity.read(root.resolve("watch"));
        var phone=Identity.read(root.resolve("phone"));
        var other=Identity.read(root.resolve("other"));
        for (boolean silent:new boolean[]{false,true})
            for (int wrong=0;wrong<=2;wrong++) exercise(watch,phone,other,wrong,silent,null,null,()->false);
        System.out.println("GATT to TLS: delivery and rejection on both sides, before and after replacement, 6 cases");
    }
}
