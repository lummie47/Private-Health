package local.health.link;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.os.Handler;
import android.os.SystemClock;
import java.lang.reflect.Field;

/** Drive real GATT callbacks with synthetic devices and a stub frame source. No TLS or hardware. */
public final class RadioCheck implements Radio.Listener {
    private final BluetoothDevice device=new BluetoothDevice();
    private final BluetoothGatt first=new BluetoothGatt(device);
    private final PairKeys keys=new PairKeys();
    private final Radio radio=new Radio(null,null,keys,null,null,false,false,true,this);
    private final Object callback;
    private String phase,result;
    private final java.util.List<String> observations=new java.util.ArrayList<>();
    private boolean failObserver;
    public void discovery(String event) {
        observations.add(event);
        if (failObserver) throw new IllegalStateException();
    }

    public void stage(String next) {
        check(!next.equals(phase));
        phase=next;
        if ("TLS".equals(next)) radio.close(); // Stop before any synthetic stream would be needed.
    }
    public void finish(String outcome) { check(result==null); result=outcome; }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private static Field field(String name) throws Exception {
        var f=Radio.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private RadioCheck(boolean accepted) throws Exception { this(accepted,true); }

    private RadioCheck(long age) throws Exception {
        Handler.due.clear();
        SystemClock.now=age;
        SystemClock.suspended=0;
        callback=field("central").get(radio);
        var method=Radio.class.getDeclaredMethod("connect",BluetoothDevice.class);
        method.setAccessible(true);
        method.invoke(radio,device);
    }

    private static void connectDeadlines() throws Exception {
        check(LinkRetry.connectWait(0,-1)==0 && LinkRetry.connectWait(1,15000)==0);
        check(LinkRetry.connectWait(0,4000)==5000 && LinkRetry.connectWait(0,4001)==10999);
        var silent=new RadioCheck(100L);
        var old=silent.device.latest;
        Handler.next();
        check(SystemClock.now==5100 && old.disconnects==1 && "WAIT_CONNECT".equals(silent.phase));
        silent.event("onConnectionStateChange",old,0,2);
        Handler.next();
        var next=silent.device.latest;
        check(next!=old && old.closed && old.discoveries==0 && "CONNECT".equals(silent.phase));
        check("TIMEOUT_CONNECT".equals(silent.radio.attemptInfo()));
        Handler.next();
        check(SystemClock.now==15000 && next.closed && next.discoveries==0 &&
            "TIMEOUT_CONNECT".equals(silent.result) && Handler.due.isEmpty());
        var expired=new RadioCheck(200L);
        SystemClock.now+=5000;
        expired.event("onConnectionStateChange",expired.device.latest,0,2);
        check("WAIT_CONNECT".equals(expired.phase) && expired.device.latest.discoveries==0);
        expired.keys.trusted=false;
        Handler.next();
        check(expired.result!=null && expired.device.latest.closed && Handler.due.isEmpty());
        var cancelled=new RadioCheck(500L);
        cancelled.radio.close();
        check(cancelled.device.latest.closes==1 && Handler.due.isEmpty());
        var connected=new RadioCheck(1500L);
        connected.event("onConnectionStateChange",connected.device.latest,0,2);
        check(Handler.due.size()==1 && "DISCOVER".equals(connected.phase));
        connected.radio.close();
    }

    private static void startupCallbacks() throws Exception {
        var sender=new RadioCheck(100L);
        var scan=field("scan").get(sender.radio);
        var failed=scan.getClass().getDeclaredMethod("onScanFailed",int.class);
        failed.invoke(scan,5);
        check(sender.result==null && !sender.device.latest.closed && "CONNECT".equals(sender.phase));
        sender.radio.close();
        for (boolean phone:new boolean[]{false,true}) {
            var scenario=new RadioCheck(100L);
            scenario.radio.close();
            var radio=new Radio(null,null,scenario.keys,null,null,phone,false,true,scenario);
            var cb=field(phone?"ad":"scan").get(radio);
            field("phase").set(radio,phone?"ADVERTISE":"SCAN");
            cb.getClass().getDeclaredMethod(phone?"onStartFailure":"onScanFailed",int.class)
                .invoke(cb,phone?2:5);
            check((phone?"ADV_FAILED_2":"SCAN_ERROR_5").equals(scenario.result));
        }
        var scenario=new RadioCheck(100L);
        scenario.radio.close();
        var phone=new Radio(null,null,scenario.keys,null,null,true,false,true,scenario);
        var server=new BluetoothGattServer();
        field("server").set(phone,server);
        var peer=field("peripheral").get(phone);
        var channel=new BluetoothGattCharacteristic();
        channel.id=(java.util.UUID)field("FIELD").get(null);
        field("phase").set(phone,"REGISTER");
        peer.getClass().getDeclaredMethod("onCharacteristicWriteRequest",
            BluetoothDevice.class,int.class,BluetoothGattCharacteristic.class,boolean.class,
            boolean.class,int.class,byte[].class)
            .invoke(peer,scenario.device,2,channel,false,true,0,new byte[]{1,0});
        check(server.responses==1 && server.lastStatus==field("REJECT").getInt(null));
        check(field("writer").get(phone)==null && scenario.keys.calls==0 && scenario.result==null);
        var ad=field("ad").get(phone);
        var started=ad.getClass().getDeclaredMethod("onStartSuccess",android.bluetooth.le.AdvertiseSettings.class);
        field("phase").set(phone,"ADVERTISE");
        started.invoke(ad,(Object)null);
        check("READY".equals(scenario.phase));
        var read=peer.getClass().getDeclaredMethod("onCharacteristicReadRequest",
            BluetoothDevice.class,int.class,int.class,BluetoothGattCharacteristic.class);
        BluetoothDevice other=new BluetoothDevice();
        for (BluetoothDevice request:new BluetoothDevice[]{scenario.device,other}) {
            int before=server.responses;
            read.invoke(peer,request,3,0,channel);
            check(server.responses==before+1 && server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED);
            check(server.response==null && field("writer").get(phone)==null && scenario.keys.calls==0);
            check("NONE".equals(phone.routeInfo()));
            check("READY".equals(field("phase").get(phone)) && scenario.result==null && !server.closed);
        }
        field("writer").set(phone,scenario.device);
        read.invoke(peer,other,4,0,channel);
        check(server.responses==4 && server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED);
        check(server.response==null && field("writer").get(phone)==scenario.device && scenario.keys.calls==0);
        var route=new BluetoothGattCharacteristic();
        route.id=(java.util.UUID)field("ROUTE").get(null);
        read.invoke(peer,other,5,0,route);
        check(server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED && server.response==null);
        field("writer").set(phone,null);
        read.invoke(peer,other,6,1,route);
        check(server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED && server.response==null);
        read.invoke(peer,other,7,0,route);
        check(server.lastStatus==0 && server.response.length==0 && "EMPTY".equals(phone.routeInfo()));
        check(field("writer").get(phone)==null && scenario.keys.calls==0 && phone.operations()==0);
        read.invoke(peer,other,8,0,channel);
        check(server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED && server.response==null);
        check(field("writer").get(phone)==null && scenario.keys.calls==0);
        int before=server.responses;
        peer.getClass().getDeclaredMethod("onCharacteristicWriteRequest",
            BluetoothDevice.class,int.class,BluetoothGattCharacteristic.class,boolean.class,
            boolean.class,int.class,byte[].class)
            .invoke(peer,other,9,route,false,true,0,new byte[]{1,0});
        check(server.responses==before+1 && server.lastStatus==BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED);
        check(server.response==null && field("writer").get(phone)==null && scenario.keys.calls==0);
        check("READY".equals(field("phase").get(phone)) && scenario.result==null && !server.closed);
        for (String phase:new String[]{"READY","TLS","EVENT_RECEIVED"}) {
            field("phase").set(phone,phase);
            started.invoke(ad,(Object)null);
            ad.getClass().getDeclaredMethod("onStartFailure",int.class).invoke(ad,2);
            peer.getClass().getDeclaredMethod("onServiceAdded",int.class,android.bluetooth.BluetoothGattService.class)
                .invoke(peer,1,null);
            check(phase.equals(field("phase").get(phone)) && scenario.result==null && !server.closed);
        }
        phone.close();
    }

    private static void expiredResponse() throws Exception {
        for (boolean read:new boolean[]{true,false}) for (boolean early:new boolean[]{true,false}) {
            var scenario=new RadioCheck(100L);
            scenario.radio.close();
            var phone=new Radio(null,null,scenario.keys,null,null,true,false,true,scenario);
            var listener=field("peripheral").get(phone);
            var device=scenario.device;
            var server=new BluetoothGattServer();
            var c=new BluetoothGattCharacteristic();
            c.id=(java.util.UUID)field("FIELD").get(null);
            field("writer").set(phone,device);
            field("server").set(phone,server);
            scenario.keys.expireDuringFrame=true;
            scenario.keys.allowed=!early;
            if (read) listener.getClass().getDeclaredMethod("onCharacteristicReadRequest",
                BluetoothDevice.class,int.class,int.class,BluetoothGattCharacteristic.class)
                .invoke(listener,device,2,0,c);
            else listener.getClass().getDeclaredMethod("onCharacteristicWriteRequest",
                BluetoothDevice.class,int.class,BluetoothGattCharacteristic.class,boolean.class,
                boolean.class,int.class,byte[].class)
                .invoke(listener,device,2,c,false,true,0,new byte[]{1,0});
            check(scenario.keys.calls==(early?0:1) && server.responses==0);
            check(server.closed && "EXPIRED".equals(scenario.result) && Handler.due.isEmpty());
        }
    }

    private static void closedWindow() throws Exception {
        var queued=new RadioCheck(true);
        Handler.defer=true;
        try { queued.event("onMtuChanged",queued.first,247,0); }
        finally { Handler.defer=false; }
        queued.keys.allowed=false;
        Handler.next();
        check("EXPIRED".equals(queued.result) && queued.first.closed && Handler.due.isEmpty());
        check(queued.radio.operations()==0 && queued.radio.reconnects()==0);
        var wait=new RadioCheck(false);
        wait.keys.allowed=false;
        Handler.next();
        check("EXPIRED".equals(wait.result) && wait.device.latest==null && Handler.due.isEmpty());
        var connected=new RadioCheck(100L);
        var g=connected.device.latest;
        connected.event("onConnectionStateChange",g,0,2);
        connected.keys.allowed=false;
        Handler.next();
        check("EXPIRED".equals(connected.result) && g.closed && g.discoveries==0 && Handler.due.isEmpty());
        var data=new RadioCheck(true);
        data.keys.allowed=false;
        var advance=Radio.class.getDeclaredMethod("advance");
        advance.setAccessible(true);
        advance.invoke(data.radio);
        check("EXPIRED".equals(data.result) && data.radio.operations()==0 && data.first.closed);
    }

    private void readRoute(BluetoothGatt g,BluetoothGattCharacteristic c,int status,byte[] body) throws Exception {
        callback.getClass().getDeclaredMethod("onCharacteristicRead",BluetoothGatt.class,
            BluetoothGattCharacteristic.class,byte[].class,int.class).invoke(callback,g,c,body,status);
    }

    private static void afterJobStop() throws Exception {
        for (int scenario=0;scenario<11;scenario++) {
            var run=new RadioCheck(100L);
            field("verifyRoute").setBoolean(run.radio,true);
            var g=run.device.latest;
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            if (scenario==8) g.acceptRead=false;
            run.discovered(g,0);
            check(g.probes==1 && g.requests==0 && run.radio.operations()==0);
            if (scenario==8) {
                check("WAIT_CONNECT".equals(run.phase));
                run.radio.close();
                continue;
            }
            var c=(BluetoothGattCharacteristic)field("route").get(run.radio);
            check(c!=null && c!=field("channel").get(run.radio));
            run.discovered(g,0);
            check(g.probes==1 && Handler.due.size()==1);
            if (scenario==1) Handler.next();
            else {
                if (scenario==2) SystemClock.now+=2000;
                if (scenario==3) run.changed(g);
                if (scenario==4) run.keys.trusted=false;
                if (scenario==5) run.keys.allowed=false;
                run.readRoute(g,scenario==6?new BluetoothGattCharacteristic():c,
                    scenario==7?BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED:0,
                    scenario==9?new byte[]{1}:scenario==10?null:new byte[0]);
            }
            check(run.keys.calls==0 && run.radio.operations()==0);
            if (scenario==0) {
                check(g.requests==1 && "MTU".equals(run.phase));
                check("EMPTY_NONE".equals(run.radio.routeInfo()));
                run.readRoute(g,c,0,new byte[]{1});
                check(run.keys.calls==0 && g.requests==1 && run.result==null);
            } else if (scenario==4 || scenario==5) {
                check(g.closed && run.result!=null && Handler.due.isEmpty());
            } else {
                check("WAIT_CONNECT".equals(run.phase) && g.requests==0);
                run.readRoute(g,c,BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,null);
                Handler.next();
                var second=run.device.latest;
                check(second!=g && run.radio.reconnects()==1);
                run.event("onConnectionStateChange",second,0,2);
                Handler.next();
                run.discovered(second,0);
                check(second.probes==1 && second.requests==0);
                run.readRoute(g,c,BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,null);
                check(second.requests==0);
                if (scenario==1) {
                    Handler.next();
                    check(second.closed && "TIMEOUT_DISCOVER".equals(run.result));
                    check("SILENT_SILENT".equals(run.radio.routeInfo()));
                } else {
                    run.readRoute(second,(BluetoothGattCharacteristic)field("route").get(run.radio),0,new byte[0]);
                    check(second.requests==1 && "MTU".equals(run.phase));
                }
            }
            run.radio.close();
            check(Handler.due.isEmpty());
        }
    }

    private static void mtuDeadlines() throws Exception {
        var delayed=new RadioCheck(true,false);
        delayed.first.requestDelay=LinkRetry.MTU_WAIT_MS-1;
        delayed.discovered(delayed.first,0);
        check(Handler.due.firstKey()-SystemClock.now==1);
        delayed.radio.close();
        for (boolean accepted:new boolean[]{false,true}) {
            var slow=new RadioCheck(accepted,false);
            slow.first.requestDelay=LinkRetry.MTU_WAIT_MS;
            slow.discovered(slow.first,0);
            check("WAIT_CONNECT".equals(slow.phase) && "TIMEOUT_MTU".equals(slow.radio.attemptInfo()));
            slow.radio.close();
        }
        var timely=new RadioCheck(true);
        SystemClock.now+=LinkRetry.MTU_WAIT_MS-1;
        timely.event("onMtuChanged",timely.first,247,0);
        check("TLS".equals(timely.phase) && Handler.due.isEmpty());

        for (boolean queued:new boolean[]{false,true}) {
            var run=new RadioCheck(true);
            if (queued) {
                Handler.defer=true;
                try { run.event("onMtuChanged",run.first,247,0); }
                finally { Handler.defer=false; }
            }
            SystemClock.now+=LinkRetry.MTU_WAIT_MS;
            SystemClock.suspended+=LinkRetry.MTU_WAIT_MS;
            if (queued) Handler.next();
            else run.event("onMtuChanged",run.first,247,0);
            check("WAIT_CONNECT".equals(run.phase) && "TIMEOUT_MTU".equals(run.radio.attemptInfo()));
            check(run.radio.operations()==0 && run.first.requests==1 && run.first.closed);
            run.event("onMtuChanged",run.first,247,0);
            run.retry(true);
        }

        for (int status:new int[]{0,1}) {
            var run=new RadioCheck(true,false);
            Handler.next(); // first discovery timeout
            Handler.next(); // replacement
            var g=run.device.latest;
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            run.discovered(g,0);
            check("MTU".equals(run.phase) && g.requests==1 && run.first.requests==0);
            SystemClock.now+=LinkRetry.MTU_WAIT_MS+1;
            SystemClock.suspended+=LinkRetry.MTU_WAIT_MS+1;
            run.event("onMtuChanged",g,247,status);
            check("TIMEOUT_MTU".equals(run.result) && g.closed && Handler.due.isEmpty());
            check(run.radio.operations()==0 && run.radio.reconnects()==1);
        }
    }

    private static void retryMtu() throws Exception {
        for (int mode=0;mode<5;mode++) {
            boolean used=mode==0;
            var run=new RadioCheck(true,used);
            Handler.next(); // first discovery or MTU timeout
            Handler.next(); // delayed replacement
            var g=run.device.latest;
            check(g!=null && run.first.closed && run.first.requests==(used?1:0));
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            g.accepted=mode!=1;
            run.discovered(g,0);
            check(g.requests+run.first.requests==1);
            if (mode>=2) {
                check("MTU".equals(run.phase));
                run.event("onMtuChanged",run.first,247,0);
                check("MTU".equals(run.phase));
                if (mode==4) {
                    Handler.next();
                    check("TIMEOUT_MTU".equals(run.result) && g.closed && Handler.due.isEmpty());
                    continue;
                }
                run.event("onMtuChanged",g,mode==2?23:247,0);
            }
            // This harness stops at the TLS boundary. It has no stream or key material.
            check("TLS".equals(run.phase) && field("chunk").getInt(run.radio)==(mode==3?243:19));
            check(run.result==null && g.closed && Handler.due.isEmpty());
        }
    }

    private RadioCheck(boolean accepted,boolean respond) throws Exception {
        this(accepted,respond,false);
    }

    private RadioCheck(boolean accepted,boolean respond,boolean drop) throws Exception {
        Handler.due.clear();
        SystemClock.now=100;
        SystemClock.suspended=0;
        callback=field("central").get(radio);
        field("client").set(radio,first);
        field("phase").set(radio,"CONNECT");
        first.accepted=accepted;
        event("onConnectionStateChange",first,0,2);
        discovered(first,0);
        check(first.discoveries==0 && "DISCOVER".equals(phase));
        check(Handler.due.firstKey()-SystemClock.now==LinkRetry.FIRST_SETTLE_MS);
        if (drop) {
            event("onConnectionStateChange",first,0,0);
            return;
        }
        Handler.next();
        check(first.discoveries==1 && "DISCOVER".equals(phase));
        if (respond) discovered(first,0);
    }

    private void discovered(BluetoothGatt g,int status) throws Exception {
        callback.getClass().getDeclaredMethod("onServicesDiscovered",BluetoothGatt.class,int.class)
            .invoke(callback,g,status);
    }

    private void changed(BluetoothGatt g) throws Exception {
        callback.getClass().getDeclaredMethod("onServiceChanged",BluetoothGatt.class).invoke(callback,g);
    }

    private void event(String method,BluetoothGatt client,int a,int b) throws Exception {
        callback.getClass().getDeclaredMethod(method,BluetoothGatt.class,int.class,int.class)
            .invoke(callback,client,a,b);
    }

    private void retry(boolean dropAgain) throws Exception {
        check("WAIT_CONNECT".equals(phase));
        if (!first.closed) {
            check("TIMEOUT_DISCOVER".equals(radio.attemptInfo()) && first.disconnects==1);
            discovered(first,0);
            event("onMtuChanged",first,247,0);
            check(!first.closed && radio.operations()==0 && "WAIT_CONNECT".equals(phase));
        }
        check(field("channel").get(radio)==null);
        Handler.next();
        var second=device.latest;
        check(second!=null && radio.reconnects()==1 && first.closed && first.closes==1);
        event("onConnectionStateChange",second,0,2);
        changed(first);
        discovered(first,0);
        event("onMtuChanged",first,247,0);
        event("onConnectionStateChange",first,0,0);
        discovered(second,0);
        check(second.discoveries==0 && "DISCOVER".equals(phase) && radio.operations()==0);
        Handler.next();
        check("DISCOVER".equals(phase) && !second.closed && second.discoveries==1);
        long firstUsed=((long[])field("discoverMs").get(radio))[0];
        check(Handler.due.firstKey()-SystemClock.now==LinkRetry.repeatDiscovery(firstUsed));
        event("onMtuChanged",second,247,0);
        check(field("chunk").getInt(radio)==19);
        if (dropAgain) event("onConnectionStateChange",second,0,0);
        while (!Handler.due.isEmpty()) Handler.next();
        check(radio.reconnects()==1 && radio.operations()==0 && first.discoveries==1);
        if (dropAgain) check("LOST_DISCOVER".equals(result) && second.closed);
        else check("TIMEOUT_DISCOVER".equals(result) && second.closed && second.discoveries==1);
        radio.close();
    }

    private static void lateService() throws Exception {
        for (long start=0;start<=9000;start++) {
            long wait=LinkRetry.routeWait(0,start);
            check(wait>=1250 && wait<=2000 && LinkRetry.routeWait(1,start)==2000);
            long at=start+wait+250;
            int pause=LinkRetry.routeRetry(true,0,at,0,start);
            check(pause>=900 && pause<=2400 && at+pause<=11400);
            check(LinkRetry.routeRetry(true,0,at+1,0,start)<0);
            check(LinkRetry.routeRetry(true,0,at,1,start)<0);
            check(LinkRetry.routeRetry(true,1,at,0,start)<0);
            check(LinkRetry.routeRetry(false,0,at,0,start)<0);
            check(LinkRetry.routeRetry(true,0,start-1,0,start)<0);
        }
        check(LinkRetry.routeRetry(true,0,9800,0,9001)<0);
        for (long complete:new long[]{7351,8250,8251,8270,9000}) {
            var run=new RadioCheck(complete-6400);
            field("verifyRoute").setBoolean(run.radio,true);
            var g=run.device.latest;
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            SystemClock.now=complete;
            run.discovered(g,0);
            check(g.probes==1 && g.requests==0 && run.radio.operations()==0);
            Handler.next();
            check(SystemClock.now<=10250 && "WAIT_CONNECT".equals(run.phase));
            Handler.next();
            check(SystemClock.now==11400 && run.device.latest!=g && run.radio.reconnects()==1 && g.closed);
            run.radio.close();
        }
    }

    private static void batches() throws Exception {
        for (int mode=0;mode<4;mode++) {
            var scenario=new RadioCheck(250L);
            scenario.radio.close();
            scenario.phase=null;
            var service=java.util.UUID.randomUUID();
            var radio=new Radio(null,null,scenario.keys,null,service,false,false,true,scenario);
            var scanner=new android.bluetooth.le.BluetoothLeScanner();
            field("scanner").set(radio,scanner);
            field("verifyRoute").setBoolean(radio,mode!=3);
            field("phase").set(radio,"SCAN");
            field("searchStart").set(radio,100L);
            field("searchStartNs").set(radio,100_000_001L);
            var callback=field("scan").get(radio);
            var batch=callback.getClass().getDeclaredMethod("onBatchScanResults",java.util.List.class);
            var entries=new java.util.ArrayList<android.bluetooth.le.ScanResult>();
            for (int i=0;i<5;i++) {
                var result=new android.bluetooth.le.ScanResult();
                result.record.service=i==0?java.util.UUID.randomUUID():service;
                result.connectable=i!=1;
                result.observed=i==2?100_000_000L:150_000_000L;
                entries.add(result);
            }
            var copy=java.util.List.copyOf(entries);
            Handler.defer=true;
            try { batch.invoke(callback,entries); } finally { Handler.defer=false; }
            entries.clear();
            if (mode==1) SystemClock.now=15100;
            if (mode==2) scenario.keys.allowed=false;
            Handler.next();
            for (int i=0;i<copy.size();i++) check((copy.get(i).device.latest!=null)==(i==3 && mode==0));
            check(scanner.stops==(mode==3?0:1) && radio.operations()==0);
            if (mode==0) check("100_1_NA".equals(radio.receptionInfo()));
            if (mode==1) check("TIMEOUT_SCAN".equals(scenario.result));
            if (mode==2) check("EXPIRED".equals(scenario.result));
            radio.close();
        }
    }

    private static void registrationBudget() throws Exception {
        var arm=Radio.class.getDeclaredMethod("armScanDeadline");
        arm.setAccessible(true);
        for (long age:new long[]{-1,0,3200,14999,15000,21880}) {
            var scenario=new RadioCheck(100L);
            scenario.radio.close();
            var receiver=new Radio(null,null,scenario.keys,null,java.util.UUID.randomUUID(),false,false,true,scenario);
            var scanner=new android.bluetooth.le.BluetoothLeScanner();
            field("scanner").set(receiver,scanner);
            field("phase").set(receiver,"SCAN");
            field("searchStart").set(receiver,100L);
            SystemClock.now=100+age;
            arm.invoke(receiver);
            if (age>=0 && age<15000) {
                check(scanner.stops==0 && Handler.due.size()==1 && Handler.due.firstKey()==15100L);
                Handler.next();
            }
            check(Handler.due.isEmpty() && scanner.stops==1 && "TIMEOUT_SCAN".equals(scenario.result));
            receiver.close();
            check(scanner.stops==1);
        }
    }

    private static void suspendedSearch() throws Exception {
        var arm=Radio.class.getDeclaredMethod("armScanDeadline");
        arm.setAccessible(true);
        for (int mode=0;mode<6;mode++) {
            var scenario=new RadioCheck(100L);
            scenario.radio.close();
            scenario.phase=null;
            var app=new android.content.Context();
            app.alarm.refuse=mode==1;
            var service=java.util.UUID.randomUUID();
            var receiver=new Radio(app,null,scenario.keys,null,service,false,mode==4,mode!=5,scenario);
            var scanner=new android.bluetooth.le.BluetoothLeScanner();
            field("scanner").set(receiver,scanner);
            field("phase").set(receiver,"SCAN");
            field("searchStart").set(receiver,100L);
            SystemClock.now=300;
            arm.invoke(receiver);
            var alarm=app.alarm.pending;
            if (mode==1 || mode>=4) {
                check(alarm==null);
                Handler.next();
                check("TIMEOUT_SCAN".equals(scenario.result));
            } else {
                check(alarm!=null && app.alarm.deadline==15100);
                if (mode==0) {
                    // Elapsed deadline delivered while the uptime task is still pending.
                    SystemClock.now=15100;
                    alarm.onAlarm();
                    check("TIMEOUT_SCAN".equals(scenario.result) && Handler.due.isEmpty());
                } else if (mode==2) {
                    receiver.close();
                } else {
                    var result=new android.bluetooth.le.ScanResult();
                    result.observed=200_000_000L;
                    result.record.service=service;
                    var callback=field("scan").get(receiver);
                    callback.getClass().getDeclaredMethod("onScanResult",int.class,result.getClass())
                        .invoke(callback,1,result);
                    check(result.device.latest!=null && !Handler.due.containsKey(15100L));
                }
                check(app.alarm.pending==null);
                SystemClock.now=15101;
                alarm.onAlarm();
                if (mode!=0) check(scenario.result==null);
            }
            receiver.close();
            check(scanner.stops==1 && Handler.due.isEmpty());
        }
    }

    private static void observations() throws Exception {
        for (int mode=0;mode<7;mode++) {
            var scenario=new RadioCheck(100L);
            scenario.radio.close();
            scenario.phase=null;
            var service=java.util.UUID.randomUUID();
            var receiver=new Radio(null,null,scenario.keys,null,service,false,false,true,scenario);
            var scanner=new android.bluetooth.le.BluetoothLeScanner();
            field("scanner").set(receiver,scanner);
            field("phase").set(receiver,"SCAN");
            field("searchStart").set(receiver,100L);
            field("searchStartNs").set(receiver,100_000_001L);
            var callback=field("scan").get(receiver);
            var result=new android.bluetooth.le.ScanResult();
            var send=callback.getClass().getDeclaredMethod("onScanResult",int.class,result.getClass());
            scenario.observations.clear();
            scenario.failObserver=mode<=1;
            var batch=callback.getClass().getDeclaredMethod("onBatchScanResults",java.util.List.class);
            batch.invoke(callback,java.util.List.of(result));
            SystemClock.now=250;
            result.observed=150_000_000L;
            send.invoke(callback,1,result);
            result.record.service=service;
            result.connectable=false;
            send.invoke(callback,1,result);
            check(scanner.stops==0 && "NA_0_NA".equals(receiver.receptionInfo()));
            check(scenario.observations.equals(java.util.List.of("BATCH","FORMAT","UNAVAILABLE")));
            result.connectable=true;
            for (long seen:new long[]{Long.MIN_VALUE,0L,100_000_000L,250_000_001L,Long.MAX_VALUE}) {
                result.observed=seen;
                send.invoke(callback,1,result);
                check(result.device.latest==null && scanner.stops==0 && "NA_1_NA".equals(receiver.receptionInfo()));
            }
            result.observed=100_000_001L;
            check(scenario.observations.subList(3,8).equals(java.util.Collections.nCopies(5,"STALE")));
            if (mode==0) {
                Handler.defer=true;
                try { send.invoke(callback,1,result); } finally { Handler.defer=false; }
                SystemClock.now=15100;
                Handler.next();
                check(result.device.latest==null && scanner.stops==1 && "TIMEOUT_SCAN".equals(scenario.result));
                check(scenario.observations.subList(8,10).equals(java.util.List.of("LATE","STOP")));
                continue;
            }
            send.invoke(callback,1,result);
            var first=result.device.latest;
            check(first!=null && scanner.stops==1 && "149_1_NA".equals(receiver.receptionInfo()));
            send.invoke(callback,1,result);
            check(result.device.latest==first && scanner.stops==1);
            batch.invoke(callback,java.util.List.of(result));
            check(scenario.observations.size()==10 &&
                scenario.observations.subList(8,10).equals(java.util.List.of("MATCH","STOP")));
            var central=field("central").get(receiver);
            var changed=central.getClass().getDeclaredMethod("onConnectionStateChange",BluetoothGatt.class,
                int.class,int.class);
            if (mode==1) Handler.next();
            else changed.invoke(central,first,new int[]{0,0,0,147,257,8,0}[mode],mode==6?2:0);
            String category=new String[]{"","LIMIT","CLOSED","TIMEOUT","FAILED","OTHER","OK"}[mode];
            check(("149_1_"+category).equals(receiver.receptionInfo()));
            if (mode!=6) {
                Handler.next();
                var second=result.device.latest;
                check(second!=first && first.closed && scanner.stops==1);
                changed.invoke(central,first,257,0);
                changed.invoke(central,second,0,2);
                check(("149_1_"+category).equals(receiver.receptionInfo()));
            }
            receiver.close();
            check(scenario.result==null && Handler.due.isEmpty());
        }
    }

    private static void discoveryGrace() throws Exception {
        // A 7.4 s callback now fits even if discovery started 1.6 s after the scan.
        for (long start:new long[]{1600,2000,2250,2675,4000}) {
            long deadline=start+LinkRetry.firstDiscovery(start);
            var open=new RadioCheck(start-LinkRetry.FIRST_SETTLE_MS);
            var peer=open.device.latest;
            open.event("onConnectionStateChange",peer,0,2);
            Handler.next();
            check(open.radio.operations()==0 && SystemClock.now==start);
            SystemClock.now=deadline-1;
            open.discovered(peer,0);
            check("MTU".equals(open.phase) && peer.requests==1 && open.radio.reconnects()==0);
            open.radio.close();
            for (int late:new int[]{0,250,251}) {
                var test=new RadioCheck(start-LinkRetry.FIRST_SETTLE_MS);
                var old=test.device.latest;
                test.event("onConnectionStateChange",old,0,2);
                Handler.next();
                SystemClock.now=deadline+late;
                test.discovered(old,0);
                check(old.requests==0 && test.radio.operations()==0);
                if (late<=250) {
                    check("WAIT_CONNECT".equals(test.phase) && Handler.due.firstKey()==11400);
                    test.discovered(old,0);
                    test.event("onConnectionStateChange",old,0,0);
                    Handler.next();
                    check(test.radio.reconnects()==1 && old.closed && test.device.latest!=old);
                } else check("TIMEOUT_DISCOVER".equals(test.result) && test.radio.reconnects()==0);
                test.radio.close();
            }
        }
        for (long age=9001;age<=10001;age++) {
            int delay=LinkRetry.initialLink(true,"DISCOVER",0,age,0,2250);
            if (age<=10000) check(delay>=1400 && age+delay==11400);
            else check(delay<0);
            check(LinkRetry.initialLink(false,"DISCOVER",0,age,0,2250)<0);
            check(LinkRetry.initialLink(true,"DISCOVER",1,age,0,2250)<0);
            check(LinkRetry.initialLink(true,"DISCOVER",0,age,1,2250)<0);
            check(LinkRetry.initialLink(true,"DISCOVER",0,age,0,4001)<0);
            check(LinkRetry.initialLink(true,"DISCOVER",0,age,0,-1)<0);
            check(LinkRetry.initialLink(true,"CONNECT",0,age,0,2250)<0);
            check(LinkRetry.initialLink(true,"MTU",0,age,0,2250)<0);
        }
        for (boolean revoke:new boolean[]{false,true}) {
            var test=new RadioCheck(2000L);
            var g=test.device.latest;
            test.event("onConnectionStateChange",g,0,2);
            Handler.next();
            Handler.next();
            check("WAIT_CONNECT".equals(test.phase) && SystemClock.now==9750);
            if (revoke) test.keys.trusted=false;
            else test.radio.close();
            while (!Handler.due.isEmpty()) Handler.next();
            check(test.device.latest==g && g.closed && g.closes==1 && test.radio.operations()==0);
            test.radio.close();
        }
    }

    private static void firstDiscoveryDeadlines() throws Exception {
        // The observed 5.3–5.8 s response must still fit a late connection where
        // even a five-second timeout cannot lead to a replacement client.
        for (long age:new long[]{4001,5000,9000,14999}) {
            var run=new RadioCheck(age-LinkRetry.FIRST_SETTLE_MS);
            var g=run.device.latest;
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            check(g.discoveries==1);
            SystemClock.now+=5734;
            run.discovered(g,0);
            check("MTU".equals(run.phase) && run.radio.reconnects()==0 && g.requests==1);
            run.radio.close();
        }
        for (long cost:new long[]{0,7400,7500,7501}) {
            var run=new RadioCheck(100L);
            var g=run.device.latest;
            g.discoveryDelay=cost;
            run.event("onConnectionStateChange",g,0,2);
            check(Handler.due.firstKey()-SystemClock.now==400 && g.discoveries==0);
            Handler.next();
            check(g.discoveries==1);
            if (cost<7500) {
                check(Handler.due.firstKey()==8000);
                Handler.next();
            }
            check("WAIT_CONNECT".equals(run.phase) && g.disconnects==1 && g.requests==0);
            run.discovered(g,0);
            check(g.requests==0 && run.radio.operations()==0);
            run.radio.close();
        }
        for (long age:new long[]{4000,4001}) {
            var run=new RadioCheck(age-LinkRetry.FIRST_SETTLE_MS);
            var g=run.device.latest;
            run.event("onConnectionStateChange",g,0,2);
            Handler.next();
            Handler.next();
            if (age==4000) {
                check("WAIT_CONNECT".equals(run.phase) && SystemClock.now==9750);
                Handler.next();
                check(run.device.latest!=g && run.radio.reconnects()==1);
            } else check("TIMEOUT_DISCOVER".equals(run.result) && SystemClock.now==11501 &&
                         run.radio.reconnects()==0 && g.closed);
            run.radio.close();
        }
        for (long cost:new long[]{6499,6500,6501}) {
            var run=new RadioCheck(true,false);
            Handler.next(); // first 7500 ms used
            Handler.next(); // sole replacement
            var g=run.device.latest;
            g.discoveryDelay=cost;
            run.event("onConnectionStateChange",g,0,2);
            check(Handler.due.firstKey()-SystemClock.now==600);
            Handler.next();
            if (cost<6500) {
                check(Handler.due.firstKey()-SystemClock.now==1);
                Handler.next();
            }
            run.discovered(g,0);
            check("TIMEOUT_DISCOVER".equals(run.result) && run.radio.reconnects()==1 &&
                run.radio.operations()==0 && g.requests==0 && g.closed && Handler.due.isEmpty());
        }
    }

    public static void main(String[] args) throws Exception {
        discoveryGrace();
        firstDiscoveryDeadlines();
        registrationBudget();
        suspendedSearch();
        observations();
        batches();
        lateService();
        for (int age=0;age<15000;age++) {
            int budget=LinkRetry.firstDiscovery(age);
            check(budget>=5000 && budget<=7500);
            if (age<=4000) check(age+budget<=9750);
            else check(budget==7500);
            check(budget+LinkRetry.repeatDiscovery(budget)==14000);
        }
        check(LinkRetry.firstDiscovery(500)==7500 && LinkRetry.firstDiscovery(2000)==7500);
        check(LinkRetry.firstDiscovery(3750)==6000 && LinkRetry.repeatDiscovery(-1)==9000);
        var slow=new RadioCheck(true,false);
        SystemClock.now+=7300;
        slow.discovered(slow.first,0);
        check("MTU".equals(slow.phase) && slow.radio.intervals().equals("NA_100_7300_NA_NA_NA_NA"));
        slow.event("onMtuChanged",slow.first,247,0);
        check(slow.radio.intervals().equals("NA_100_7300_NA_NA_7800_243"));
        connectDeadlines();
        closedWindow();
        startupCallbacks();
        expiredResponse();
        mtuDeadlines();
        afterJobStop();
        retryMtu();
        var changed=new RadioCheck(true,false);
        changed.changed(changed.first);
        changed.discovered(changed.first,0);
        check("CHANGED_NONE".equals(changed.radio.discoveryInfo()));
        check("LOST_DISCOVER".equals(changed.radio.attemptInfo()));
        changed.retry(false);
        check("LOST_DISCOVER".equals(changed.radio.attemptInfo()));
        var mtu=new RadioCheck(true);
        mtu.changed(mtu.first);
        check("LOST_MTU".equals(mtu.radio.attemptInfo()));
        mtu.retry(true);
        var tls=new RadioCheck(true);
        field("phase").set(tls.radio,"TLS");
        tls.changed(tls.first);
        check("LOST_TLS".equals(tls.result) && tls.radio.reconnects()==0 && tls.first.closed);
        var early=new RadioCheck(true,false,true);
        check(early.first.closed && early.first.discoveries==0 && Handler.due.size()==1);
        Handler.next();
        check(early.device.latest!=null && early.radio.reconnects()==1);
        early.radio.close();
        for (boolean revoke:new boolean[]{false,true}) {
            var wait=new RadioCheck(false);
            Handler.next();
            var next=wait.device.latest;
            wait.event("onConnectionStateChange",next,0,2);
            if (revoke) wait.keys.trusted=false;
            else SystemClock.now=LinkRetry.SEARCH_MS;
            Handler.next();
            check(wait.result!=null && next.closed && next.discoveries==0 && wait.radio.operations()==0);
        }
        var silent=new RadioCheck(true,false);
        Handler.next();
        silent.retry(false);
        check("TIMEOUT_DISCOVER".equals(silent.radio.attemptInfo()));
        check("SILENT_SILENT".equals(silent.radio.discoveryInfo()));
        check("NA_100_7500_0_6500_NA_NA".equals(silent.radio.intervals()));
        var disconnected=new RadioCheck(true,false);
        Handler.next();
        check(!disconnected.first.closed && disconnected.first.disconnects==1);
        long due=Handler.due.firstKey();
        disconnected.event("onConnectionStateChange",disconnected.first,0,0);
        disconnected.event("onConnectionStateChange",disconnected.first,0,0);
        check(disconnected.first.closes==1 && disconnected.device.latest==null &&
            Handler.due.firstKey()==due && Handler.due.size()==1);
        disconnected.retry(false);
        var cancelled=new RadioCheck(true,false);
        Handler.next();
        cancelled.radio.close();
        check(cancelled.first.closes==1 && Handler.due.isEmpty() && cancelled.device.latest==null);
        var untrusted=new RadioCheck(true,false);
        Handler.next();
        untrusted.keys.trusted=false;
        Handler.next();
        check(untrusted.first.closes==1 && untrusted.device.latest==null && untrusted.result!=null);
        var suspended=new RadioCheck(true,false);
        SystemClock.suspended=600;
        Handler.next();
        check("SILENTSLEEP_NONE".equals(suspended.radio.discoveryInfo()));
        suspended.radio.close();
        var budget=new RadioCheck(false);
        Handler.next();
        budget.event("onConnectionStateChange",budget.device.latest,0,2);
        SystemClock.now=LinkRetry.SEARCH_MS;
        Handler.next();
        check("OK_BUDGET".equals(budget.radio.discoveryInfo()));
        var deferred=new RadioCheck(true,false);
        SystemClock.now+=LinkRetry.firstDiscovery(SystemClock.now);
        deferred.discovered(deferred.first,0);
        check("LATE_NONE".equals(deferred.radio.discoveryInfo()));
        deferred.retry(true);
        var queued=new RadioCheck(true,false);
        Handler.defer=true;
        try { queued.discovered(queued.first,0); }
        finally { Handler.defer=false; }
        SystemClock.now+=LinkRetry.firstDiscovery(SystemClock.now);
        Handler.next();
        check("QUEUED_NONE".equals(queued.radio.discoveryInfo()));
        queued.retry(true);
        var expired=new RadioCheck(true,false);
        SystemClock.now=12000;
        expired.discovered(expired.first,0);
        check("TIMEOUT_DISCOVER".equals(expired.result) && expired.device.latest==null);
        var failed=new RadioCheck(true,false);
        failed.discovered(failed.first,133);
        check("ERROR_NONE".equals(failed.radio.discoveryInfo()));
        failed.retry(false);
        var quiet=new RadioCheck(true);
        Handler.next();
        quiet.retry(false);
        new RadioCheck(false).retry(true);
        var dropped=new RadioCheck(true);
        dropped.event("onConnectionStateChange",dropped.first,0,0);
        dropped.retry(false);
        var blocked=new RadioCheck(false);
        blocked.keys.trusted=false;
        Handler.next();
        check(blocked.device.latest==null && blocked.result!=null);
        var late=new RadioCheck(true);
        SystemClock.now=10000;
        Handler.next();
        check(late.device.latest==null && "TIMEOUT_MTU".equals(late.result));
        var small=new RadioCheck(true);
        small.event("onMtuChanged",small.first,23,0);
        check("MTU_FAILED".equals(small.result) && Handler.due.isEmpty());
        System.out.println("GATT deadlines, stale callbacks and bounded retry checks passed");
    }
}
