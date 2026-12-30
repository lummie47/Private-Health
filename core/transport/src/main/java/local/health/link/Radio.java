package local.health.link;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.os.*;
import java.util.List;
import java.util.UUID;

/** One BLE session. All state changes, including close(), run on the supplied looper. */
@SuppressLint("MissingPermission")
public final class Radio {
    public interface Listener {
        void stage(String name);
        void finish(String result);
        /** Optional test observation on the radio looper. No device or payload metadata. */
        default void discovery(String event) {}
    }
    private final Context context;
    private final Handler loop;
    private final PairKeys identity;
    private SecurePipe pipe;
    @FunctionalInterface public interface Incoming { SecurePipe open() throws Exception; }
    private Incoming incoming;
    private final boolean phone, pairing, background;
    private final Listener listener;
    private static final UUID FIELD = UUID.fromString("68d5ac21-2cef-499c-b65f-b87086494f80");
    // Read-only, empty and unconditionally separate from the TLS characteristic.
    private static final UUID ROUTE = UUID.fromString("ecb57141-8488-4538-858d-917fa1af68b2");
    private static final int OK = BluetoothGatt.GATT_SUCCESS;
    private static final int REJECT = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED;
    private UUID service;
    private BluetoothDevice writer, negotiatedDevice;
    private int chunk=SecurePipe.CHUNK, negotiated=SecurePipe.CHUNK;
    private int writes, reads;

    public int operations() { return writes+reads; }
    private long searchStart,searchStartNs;
    private long observationAge=-1;
    private boolean skippedObservation;
    private String firstConnect="NA";
    private long discoveryStart;
    private long discoveryUptime;
    private long connectionStart,scanMs=-1,toStreamMs=-1;
    private final long[] connectMs={-1,-1},discoverMs={-1,-1};
    private int discoveryBudget=LinkRetry.DISCOVERY_MS;
    private static String elapsed(long ms) {
        return ms<0 || ms>99999 ? "NA" : Long.toString(ms);
    }
    // No addresses, timestamps, identities or application record counts.
    public String intervals() {
        return elapsed(scanMs)+"_"+elapsed(connectMs[0])+"_"+elapsed(discoverMs[0])+"_"+
            elapsed(connectMs[1])+"_"+elapsed(discoverMs[1])+"_"+elapsed(toStreamMs)+"_"+
            (toStreamMs<0?"NA":Integer.toString(chunk));
    }
    /** Relative age and fixed categories for the isolated timing fixture only. */
    public String receptionInfo() {
        return elapsed(observationAge)+"_"+(skippedObservation?"1":"0")+"_"+firstConnect;
    }
    private final String[] discoveryEvents={"NONE","NONE"};
    public String discoveryInfo() { return discoveryEvents[0]+"_"+discoveryEvents[1]; }
    private void discoveryEvent(String event) {
        discoverMs[reconnects]=SystemClock.elapsedRealtime()-discoveryStart;
        long slept=discoverMs[reconnects]-
            (SystemClock.uptimeMillis()-discoveryUptime);
        discoveryEvents[reconnects]=event+(slept>=500?"SLEEP":"");
    }
    private Runnable connecting,settling,discoveryTimeout,mtuTimeout;
    private boolean verifyRoute;
    // Test receipts carry categories only. An ATT read does not identify a peer.
    private String serverRead="NONE";
    private final String[] routeReads={"NONE","NONE"};
    public String routeInfo() {
        return phone?serverRead:routeReads[0]+"_"+routeReads[1];
    }
    private Runnable routeTimeout;
    private long routeStart,routeDeadline;
    private long connectDeadline,mtuDeadline;
    private int reconnects;
    public int reconnects() { return reconnects; }
    private String firstFailure="NONE";
    private boolean connectedNotice,invalidated,mtuRequested;
    // Nothing identifying the peer. A server callback is not evidence of authentication.
    public String attemptInfo() {
        return phone ? (connectedNotice?"LINK":"NO_NOTICE") : firstFailure;
    }
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private final Runnable scanTimeout = () -> {
        if (scanner != null) end("TIMEOUT_SCAN");
    };
    private AlarmManager scanAlarm;
    private final AlarmManager.OnAlarmListener stopSearch = () -> {
        if (scanAlarm != null && !LinkRetry.withinScan(SystemClock.elapsedRealtime() - searchStart))
            scanTimeout.run();
    };
    private BluetoothGatt client,retiring;
    private boolean done, served;
    private String phase = "START";


    public Radio(Context context, Looper looper, PairKeys identity, SecurePipe pipe, UUID service,
          boolean phone, boolean pairing, boolean background, Listener listener) {
        this.context=context;
        this.loop=new Handler(looper);
        this.identity=identity;
        this.pipe=pipe;
        this.service=service;
        this.phone=phone;
        this.pairing=pairing;
        this.background=background;
        this.listener=listener;
    }

    /** A passive GATT endpoint. No stream or transfer authority until the first write. */
    public static Radio listen(Context context,Looper looper,PairKeys identity,UUID service,
                               Listener listener,Incoming incoming) {
        var radio=new Radio(context,looper,identity,null,service,true,false,true,listener);
        radio.incoming=java.util.Objects.requireNonNull(incoming);
        return radio;
    }

    private boolean wide() {
        return incoming!=null || (identity.delivery!=null && identity.delivery.wide());
    }

    private void stage(String value) {
        phase=value;
        listener.stage(value);
    }

    private void observe(String event) {
        // Test diagnostics must never prevent stopping an advertisement or a scan.
        try { listener.discovery(event); } catch (RuntimeException ignored) {}
    }

    // Do not rely on a queued timeout running before a Bluetooth callback after sleep.
    // Pairing has its own confirmation deadline and never uses a transfer window.
    private boolean admitted() {
        if (done) return false;
        if (pairing || incoming!=null || identity.transferAllowed()) return true;
        end("EXPIRED");
        return false;
    }

    private void post(Runnable action) {
        loop.post(() -> {
            try { if (admitted()) action.run(); } catch (RuntimeException ex) { end("ERROR_" + phase); }
        });
    }

    private void phaseError(Exception ex) {
        if (pipe != null && pipe.wrongKey()) end("PIN_REJECTED");
        else if (ex instanceof javax.net.ssl.SSLPeerUnverifiedException) end("NO_CERT");
        else if (ex instanceof javax.net.ssl.SSLHandshakeException) end("HANDSHAKE_FAILED");
        else if (ex instanceof javax.net.ssl.SSLException) end("TLS_REJECTED");
        else if (ex instanceof java.security.GeneralSecurityException) end("KEY_ERROR");
        else end("FAILED_" + phase);
    }

    private void checkTrust() throws Exception {
        identity.authorizeFrame(pipe,pairing);
    }

    public void startWithRouteCheck() {
        if (phone || pairing || !background || !"START".equals(phase)) throw new IllegalStateException();
        verifyRoute=true;
        start();
    }

    public void start() {
        post(() -> {
            BluetoothManager manager=context.getSystemService(BluetoothManager.class);
            BluetoothAdapter bt=manager.getAdapter();
            if (bt==null || !bt.isEnabled()) { end("NO_BT"); return; }
            if (phone) {
                advertiser = bt.getBluetoothLeAdvertiser();
                if (advertiser == null) { end("NO_ADVERTISER"); return; }
                stage("REGISTER");
                server = manager.openGattServer(context, peripheral);
                BluetoothGattService svc = new BluetoothGattService(service, BluetoothGattService.SERVICE_TYPE_PRIMARY);
                svc.addCharacteristic(new BluetoothGattCharacteristic(FIELD,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_WRITE | BluetoothGattCharacteristic.PERMISSION_READ));
                if (rollingLink() && !svc.addCharacteristic(new BluetoothGattCharacteristic(ROUTE,
                        BluetoothGattCharacteristic.PROPERTY_READ,BluetoothGattCharacteristic.PERMISSION_READ))) {
                    end("SERVER_FAILED"); return;
                }
                if (server == null || !server.addService(svc)) end("SERVER_FAILED");
            } else {
                scanner = bt.getBluetoothLeScanner();
                if (scanner == null) { end("NO_SCANNER"); return; }
                stage("SCAN");
                searchStartNs=SystemClock.elapsedRealtimeNanos();
                searchStart=searchStartNs/1_000_000L;
                scanner.startScan(List.of(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(service)).build()),
                    new ScanSettings.Builder().setScanMode(background ? ScanSettings.SCAN_MODE_BALANCED : ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan);
                observe("SEARCH");
                armScanDeadline();
            }
        });
    }

    // Bluetooth registration can block. Its elapsed time belongs to the same
    // search budget as callbacks. Never start another 15 s after it returns.
    private void armScanDeadline() {
        if (scanner == null || !admitted()) return;
        long age = SystemClock.elapsedRealtime() - searchStart;
        if (!LinkRetry.withinScan(age) || !loop.postDelayed(scanTimeout, LinkRetry.SEARCH_MS - age)) {
            end("TIMEOUT_SCAN");
            return;
        }
        // Handler time pauses during suspend. This listener can only stop a live
        // scan. No persistent intent, recurring alarm or additional connection.
        if (!background || phone || pairing || context == null) return;
        try {
            scanAlarm = context.getSystemService(AlarmManager.class);
            if (scanAlarm != null) scanAlarm.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                searchStart + LinkRetry.SEARCH_MS, "local-search-stop", stopSearch, loop);
        } catch (RuntimeException unavailable) {
            cancelScanAlarm(); // The handler deadline and elapsed admission checks remain.
        }
    }

    private void cancelScanAlarm() {
        AlarmManager active = scanAlarm;
        scanAlarm = null;
        if (active != null) {
            try { active.cancel(stopSearch); } catch (RuntimeException ignored) {}
        }
    }

    private final AdvertiseCallback ad = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settings) {
            post(() -> { if ("ADVERTISE".equals(phase)) stage("READY"); });
        }
        @Override public void onStartFailure(int error) {
            post(() -> { if ("ADVERTISE".equals(phase)) end("ADV_FAILED_" + error); });
        }
    };

    private String outcome() {
        if (identity.delivery!=null) return identity.delivery.result();
        return pairing ? "PAIRED" : "VERIFIED";
    }

    private void checkServer() {
        if (pipe.success() && !served) {
            served=true;
            stage(outcome());
            loop.postDelayed(() -> end(phase),2200);
        }
    }

    private final BluetoothGattServerCallback peripheral = new BluetoothGattServerCallback() {
        @Override public void onMtuChanged(BluetoothDevice device,int mtu) {
            post(()->{
                if (!wide() || mtu<SecurePipe.CHUNK+4) return;
                if (writer!=null && !writer.equals(device)) return;
                negotiatedDevice=device;
                negotiated=SecurePipe.capacity(mtu);
                if (device.equals(writer) && chunk!=SecurePipe.COMPACT) chunk=negotiated;
            });
        }

        @Override public void onServiceAdded(int status, BluetoothGattService svc) {
            post(() -> {
                if (!"REGISTER".equals(phase)) return;
                if (status != OK || !service.equals(svc.getUuid())) { end("SERVICE_FAILED"); return; }
                stage("ADVERTISE");
                advertiser.startAdvertising(new AdvertiseSettings.Builder().setConnectable(true)
                    .setAdvertiseMode(incoming!=null ? AdvertiseSettings.ADVERTISE_MODE_LOW_POWER :
                        AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTimeout(incoming!=null ? 0 : identity.receptionActive()?32000:25000).build(),
                    new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(service)).build(), ad);
            });
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice d,int id,
                BluetoothGattCharacteristic c,boolean prepared,boolean respond,int off,byte[] value) {
            post(() -> {
                if ((writer==null && !"READY".equals(phase) && !"ADVERTISE".equals(phase)) ||
                        (writer!=null && !writer.equals(d)) || prepared || !respond || off!=0 ||
                        !FIELD.equals(c.getUuid()) || value==null || value.length<1 ||
                        value.length>(wide()?SecurePipe.MAX_CHUNK:SecurePipe.CHUNK)+1 || value[0]!=1 || value.length<2) {
                    if (respond) server.sendResponse(d,id,REJECT,0,null);
                    return;
                }
                if (writer==null) {
                    if (incoming!=null) {
                        try {
                            pipe=incoming.open();
                            if (pipe==null) {
                                try { server.sendResponse(d,id,REJECT,0,null); } finally { end("LOW_POWER"); }
                                return;
                            }
                            incoming=null;
                            if (!admitted()) return;
                        } catch (Exception denied) {
                            try { server.sendResponse(d,id,REJECT,0,null); } finally { end("BLOCKED"); }
                            return;
                        }
                    }
                    writer=d;
                    // A short first TLS fragment can only reduce the response size.
                    if (identity.delivery!=null && identity.delivery.wide() && value.length<=SecurePipe.COMPACT+1)
                        chunk=SecurePipe.COMPACT;
                    else if (d.equals(negotiatedDevice)) chunk=negotiated;
                    observe("STOP");
                    advertiser.stopAdvertising(ad);
                    advertiser=null;
                    stage("TLS");
                }
                try {
                    identity.acceptFrame(pipe,pairing,value);
                    if (!admitted()) return;
                    if (!server.sendResponse(d,id,OK,0,null)) { end("WRITE_ERROR"); return; }
                    checkServer();
                } catch (SecurePipe.Interrupted cut) {
                    // Fail the write without sending a TLS receipt. Close this attempt.
                    try { server.sendResponse(d,id,REJECT,0,null); } finally { end(cut.stage); }
                } catch (Exception ex) {
                    server.sendResponse(d,id,REJECT,0,null);
                    phaseError(ex);
                }
            });
        }
        @Override public void onCharacteristicReadRequest(BluetoothDevice d,int id,int off,
                BluetoothGattCharacteristic c) {
            post(() -> {
                if (ROUTE.equals(c.getUuid())) {
                    if (off==0 && rollingLink() && writer==null &&
                            ("READY".equals(phase) || "ADVERTISE".equals(phase))) {
                        serverRead=server.sendResponse(d,id,OK,0,new byte[0])?"EMPTY":"FAILED";
                    } else server.sendResponse(d,id,REJECT,0,null);
                    return;
                }
                if (!d.equals(writer) || off!=0 || !FIELD.equals(c.getUuid())) {
                    server.sendResponse(d,id,REJECT,0,null);
                    return;
                }
                try {
                    byte[] data=identity.nextFrame(pipe,pairing,chunk);
                    if (!admitted()) return;
                    if (!server.sendResponse(d,id,OK,0,data)) { end("READ_ERROR"); return; }
                    checkServer();
                } catch (Exception ex) { phaseError(ex); }
            });
        }
        @Override public void onConnectionStateChange(BluetoothDevice d,int status,int next) {
            if (next==BluetoothProfile.STATE_CONNECTED && status==OK) post(()->connectedNotice=true);
            if (next==BluetoothProfile.STATE_DISCONNECTED) post(() -> {
                if (d.equals(writer)) end(served ? phase : "LOST");
            });
        }
    };
    private final ScanCallback scan = new ScanCallback() {
        @Override public void onBatchScanResults(List<ScanResult> results) {
            var snapshot=results==null?null:new java.util.ArrayList<>(results);
            post(() -> {
                if (scanner==null || !"SCAN".equals(phase)) return;
                observe("BATCH");
                if (!verifyRoute || snapshot==null) return;
                for (ScanResult result:snapshot) {
                    if (scanner==null || !"SCAN".equals(phase) || !admitted()) break;
                    consider(result);
                }
            });
        }
        @Override public void onScanFailed(int code) {
            post(() -> { if ("SCAN".equals(phase)) end("SCAN_ERROR_" + code); });
        }
        @Override public void onScanResult(int type, ScanResult result) {
            post(() -> consider(result));
        }
        private void consider(ScanResult result) {
            if (scanner == null || !"SCAN".equals(phase)) return;
            // Handler delays exclude sleep. Discard a scan result queued past the search budget.
            long nowNs=SystemClock.elapsedRealtimeNanos();
            long age=nowNs/1_000_000L-searchStart;
            if (!LinkRetry.withinScan(age)) {
                observe("LATE");
                end("TIMEOUT_SCAN"); return;
            }
            if (result==null || !result.isConnectable()) {
                observe("UNAVAILABLE"); return;
            }
            ScanRecord record = result.getScanRecord();
            if (record == null || record.getServiceUuids() == null ||
                    !record.getServiceUuids().contains(new ParcelUuid(service))) {
                observe("FORMAT"); return;
            }
            // A callback delivered now may describe an earlier advertising window.
            // Ignore it without consuming the one connection or extending the scan.
            long observed=result.getTimestampNanos();
            if (observed<=0 || observed<searchStartNs || observed>nowNs) {
                skippedObservation=true;
                observe("STALE");
                return;
            }
            observationAge=(nowNs-observed)/1_000_000L;
            scanMs=age;
            observe("MATCH");
            observe("STOP");
            scanner.stopScan(scan);
            scanner = null;
            loop.removeCallbacks(scanTimeout);
            cancelScanAlarm();
            connect(result.getDevice());
        }
    };

    private void connect(BluetoothDevice device) {
        if (!admitted()) return;
        try {
            checkTrust();
            if (!admitted()) return;
            stage("CONNECT");
            invalidated=false;
            boolean bounded=rollingLink();
            if (bounded) {
                long now=SystemClock.elapsedRealtime();
                long wait=LinkRetry.connectWait(reconnects,now-searchStart);
                if (wait==0) { end("TIMEOUT_CONNECT"); return; }
                connectDeadline=now+wait;
            }
            connectionStart=SystemClock.elapsedRealtime();
            client=device.connectGatt(context,false,central,BluetoothDevice.TRANSPORT_LE);
            if (client==null) { end("NO_CLIENT"); return; }
            if (bounded) {
                BluetoothGatt pending=client;
                connecting=()->{
                    if (done || client!=pending || !"CONNECT".equals(phase)) return;
                    try { lostLink(pending,"TIMEOUT_CONNECT",false); }
                    catch (RuntimeException unavailable) { end("LOST_CONNECT"); }
                };
                loop.postDelayed(connecting,Math.max(0,connectDeadline-SystemClock.elapsedRealtime()));
            }
        } catch (Exception ex) { phaseError(ex); }
    }

    private void cancelConnectDeadline() {
        if (connecting!=null) loop.removeCallbacks(connecting);
        connecting=null;
    }

    private BluetoothGattCharacteristic channel,route;
    private void advance() {
        if (!admitted()) return;
        try {
            if (pipe.success()) { checkTrust(); end(outcome()); return; }
            byte[] data=identity.nextFrame(pipe,pairing,chunk);
            if (!admitted()) return;
            if (data.length>1) {
                writes++;
                if (client.writeCharacteristic(channel,data,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                        != BluetoothStatusCodes.SUCCESS) end("WRITE_FAILED");
            } else {
                reads++;
                if (!client.readCharacteristic(channel)) end("READ_FAILED");
            }
        } catch (Exception ex) { phaseError(ex); }
    }

    private boolean rollingLink() {
        return background && !pairing && (incoming!=null || identity.receptionActive()) && wide();
    }

    private void settle(BluetoothGatt g) {
        // Let the link settle after the connected callback. The radio window never restarts.
        stage("DISCOVER");
        settling=()->{
            if (!admitted() || client!=g || !"DISCOVER".equals(phase)) return;
            try {
                if (!rollingLink() || SystemClock.elapsedRealtime()-searchStart>=LinkRetry.SEARCH_MS) {
                    discoveryEvents[reconnects]="BUDGET";
                    end("TIMEOUT_DISCOVER"); return;
                }
                checkTrust();
                if (!admitted()) return;
                settling=null;
                discover(g);
            } catch (Exception failure) { phaseError(failure); }
        };
        loop.postDelayed(settling,reconnects==0?LinkRetry.FIRST_SETTLE_MS:LinkRetry.RETRY_SETTLE_MS);
    }

    private void discover(BluetoothGatt g) {
        if (!"DISCOVER".equals(phase)) stage("DISCOVER");
        discoveryStart=SystemClock.elapsedRealtime();
        discoveryUptime=SystemClock.uptimeMillis();
        discoveryBudget=reconnects==0?LinkRetry.firstDiscovery(discoveryStart-searchStart):
            LinkRetry.repeatDiscovery(discoverMs[0]);
        discoveryEvents[reconnects]="WAIT";
        boolean accepted=g.discoverServices();
        long spent=SystemClock.elapsedRealtime()-discoveryStart;
        if (rollingLink() && spent>=discoveryBudget) {
            discoveryEvent("LATE");
            lostLink(g,"TIMEOUT_DISCOVER",false);
            return;
        }
        if (!accepted) { discoveryEvent("REFUSED"); lostLink(g,"DISCOVERY_FAILED",false); return; }
        if (!rollingLink()) return;
        discoveryTimeout=()->{
            if (done || client!=g || !"DISCOVER".equals(phase)) return;
            try {
                discoveryEvent(invalidated?"CHANGED":"SILENT");
                lostLink(g,"TIMEOUT_DISCOVER",false);
            }
            catch (RuntimeException denied) { end("DISCOVERY_FAILED"); }
        };
        loop.postDelayed(discoveryTimeout,discoveryBudget-spent);
    }

    private void cancelDiscoveryDeadline() {
        if (routeTimeout!=null) loop.removeCallbacks(routeTimeout);
        routeTimeout=null;
        route=null;
        if (settling!=null) loop.removeCallbacks(settling);
        settling=null;
        if (discoveryTimeout!=null) loop.removeCallbacks(discoveryTimeout);
        discoveryTimeout=null;
    }

    // A cached service may be visible before ATT routes requests to the new server.
    // Only an empty response on the dedicated handle proves a round trip.
    // It proves neither identity nor authority. No TLS bytes consumed.
    private void checkRoute(BluetoothGatt g,BluetoothGattService svc) {
        try {
            checkTrust();
            if (!admitted()) return;
            route=svc.getCharacteristic(ROUTE);
            if (route==null || route==channel) { end("NO_SERVICE"); return; }
            long now=SystemClock.elapsedRealtime();
            routeStart=now;
            routeDeadline=now+LinkRetry.routeWait(reconnects,now-searchStart);
            routeReads[reconnects]="WAIT";
            routeTimeout=()->{
                if (!admitted() || client!=g || routeTimeout==null) return;
                routeReads[reconnects]="SILENT";
                try { lostLink(g,"TIMEOUT_DISCOVER",false); }
                catch (RuntimeException denied) { end("DISCOVERY_FAILED"); }
            };
            boolean started=g.readCharacteristic(route);
            long left=routeDeadline-SystemClock.elapsedRealtime();
            if (!started || left<=0) routeReads[reconnects]=started?"LATE":"FAILED";
            if (!started || left<=0 || !loop.postDelayed(routeTimeout,left))
                lostLink(g,started?"TIMEOUT_DISCOVER":"DISCOVERY_FAILED",false);
        } catch (Exception failure) { phaseError(failure); }
    }

    private void readyForStream(BluetoothGatt g) {
        if (rollingLink() && !mtuRequested) requestSize(g); else beginStream();
    }

    private void requestSize(BluetoothGatt g) {
        stage("MTU");
        mtuRequested=true;
        boolean bounded=rollingLink();
        if (bounded) mtuDeadline=SystemClock.elapsedRealtime()+LinkRetry.MTU_WAIT_MS;
        boolean accepted=g.requestMtu(247);
        if (bounded && SystemClock.elapsedRealtime()>=mtuDeadline) {
            lostLink(g,"TIMEOUT_MTU",false);
            return;
        }
        if (!accepted) {
            if (reconnects==1 && channel!=null) beginStream();
            else lostLink(g,"MTU_FAILED",false);
            return;
        }
        if (!bounded) return;
        mtuTimeout=()->{
            if (done || client!=g || !"MTU".equals(phase)) return;
            try { lostLink(g,"TIMEOUT_MTU",false); }
            catch (RuntimeException denied) { end("MTU_FAILED"); }
        };
        loop.postDelayed(mtuTimeout,Math.max(0,mtuDeadline-SystemClock.elapsedRealtime()));
    }

    private void cancelMtuDeadline() {
        if (mtuTimeout!=null) loop.removeCallbacks(mtuTimeout);
        mtuTimeout=null;
    }

    private void beginStream() {
        toStreamMs=SystemClock.elapsedRealtime()-searchStart;
        stage("TLS");
        advance();
    }

    // Keep a timed-out connection or discovery client only for its disconnect callback.
    // Release even without a callback, within the existing reconnect delay.
    private void releaseRetired() {
        BluetoothGatt old=retiring;
        if (old==null) return;
        retiring=null;
        old.close();
    }

    private void lostLink(BluetoothGatt g,String failure,boolean disconnected) {
        if (!admitted() || client!=g) return;
        if ("CONNECT".equals(phase)) {
            connectMs[reconnects]=SystemClock.elapsedRealtime()-connectionStart;
            if (reconnects==0 && "TIMEOUT_CONNECT".equals(failure)) firstConnect="LIMIT";
        }
        if ("DISCOVER".equals(phase) && discoveryTimeout!=null && discoverMs[reconnects]<0)
            discoverMs[reconnects]=SystemClock.elapsedRealtime()-discoveryStart;
        boolean checkingRoute="DISCOVER".equals(phase) && routeTimeout!=null;
        cancelConnectDeadline();
        cancelDiscoveryDeadline();
        cancelMtuDeadline();
        long age=SystemClock.elapsedRealtime()-searchStart;
        int delay=checkingRoute?LinkRetry.routeRetry(rollingLink(),reconnects,age,operations(),routeStart-searchStart):
            LinkRetry.initialLink(rollingLink(),phase,reconnects,age,operations(),discoveryStart-searchStart);
        if (delay<0) { end(failure); return; }
        firstFailure=failure;
        BluetoothDevice previous=g.getDevice();
        client=null;
        channel=null;
        if (!disconnected && ("TIMEOUT_DISCOVER".equals(failure) || "TIMEOUT_CONNECT".equals(failure))) {
            retiring=g;
            try { g.disconnect(); }
            catch (RuntimeException denied) { releaseRetired(); throw denied; }
        } else {
            try {
                if (!disconnected) g.disconnect();
            } finally { g.close(); }
        }
        stage("WAIT_CONNECT");
        loop.postDelayed(()->{
            if (!admitted()) return;
            try {
                releaseRetired();
                if (!rollingLink() || SystemClock.elapsedRealtime()-searchStart>12000) {
                    end("LOST_CONNECT"); return;
                }
                reconnects++;
                connect(previous);
            } catch (RuntimeException denied) { end("LOST_CONNECT"); }
        },delay);
    }

    private final BluetoothGattCallback central = new BluetoothGattCallback() {
        @Override public void onServiceChanged(BluetoothGatt g) {
            post(()->{
                if (g!=client || !rollingLink() || settling!=null) return;
                // Never reuse handles invalidated by a database change. Only one outstanding
                // ATT operation per client, and no restart after the first TLS operation.
                if ("DISCOVER".equals(phase)) invalidated=true;
                else if ("MTU".equals(phase)) lostLink(g,"LOST_MTU",false);
                else if ("TLS".equals(phase)) end("LOST_TLS");
            });
        }
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int next) {
            post(() -> {
                if (g==retiring && next==BluetoothProfile.STATE_DISCONNECTED) {
                    releaseRetired();
                    return;
                }
                if (g!=client) return;
                if (reconnects==0 && "CONNECT".equals(phase)) {
                    if (status!=OK) {
                        if (Build.VERSION.SDK_INT>=35 && status==BluetoothGatt.GATT_CONNECTION_TIMEOUT)
                            firstConnect="TIMEOUT";
                        else firstConnect=status==BluetoothGatt.GATT_FAILURE?"FAILED":"OTHER";
                    } else if (next==BluetoothProfile.STATE_DISCONNECTED) firstConnect="CLOSED";
                    else if (next==BluetoothProfile.STATE_CONNECTED) firstConnect="OK";
                }
                if (next==BluetoothProfile.STATE_DISCONNECTED) {
                    lostLink(g,"LOST_"+phase,true);
                }
                else if (status!=OK) end("LOST_"+phase);
                else if (next==BluetoothProfile.STATE_CONNECTED && "CONNECT".equals(phase)) {
                    if (connecting!=null && SystemClock.elapsedRealtime()>=connectDeadline) {
                        lostLink(g,"TIMEOUT_CONNECT",false);
                        return;
                    }
                    cancelConnectDeadline();
                    connectMs[reconnects]=SystemClock.elapsedRealtime()-connectionStart;
                    if (reconnects==1) {
                        // Begin with the minimum ATT payload. A failed discovery may
                        // have left the sole MTU request for this window unused.
                        if (!rollingLink()) { end("LOST_CONNECT"); return; }
                        chunk=SecurePipe.COMPACT;
                        settle(g);
                        return;
                    }
                    // Finish discovery on a fresh delivery connection before requesting a larger MTU.
                    // Pairing and the small verification exchange keep their original sequence.
                    if (rollingLink()) settle(g); else requestSize(g);
                }
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g,int mtu,int status) {
            post(() -> {
                if (g!=client || !"MTU".equals(phase)) return;
                // Handler delays stop during suspend. A queued reply cannot extend
                // the deadline or enable the compact fallback after expiry.
                if (mtuTimeout!=null && SystemClock.elapsedRealtime()>=mtuDeadline) {
                    lostLink(g,"TIMEOUT_MTU",false);
                    return;
                }
                cancelMtuDeadline();
                if (reconnects==1 && channel!=null && (status!=OK || mtu<SecurePipe.CHUNK+4)) {
                    beginStream();
                    return;
                }
                if (status!=OK) { lostLink(g,"MTU_FAILED",false); return; }
                if (mtu<SecurePipe.CHUNK+4) { end("MTU_FAILED"); return; }
                if ((identity.delivery!=null && identity.delivery.wide())) chunk=SecurePipe.capacity(mtu);
                if (channel==null) discover(g); else beginStream();
            });
        }
        @Override public void onServicesDiscovered(BluetoothGatt g,int status) {
            long arrival=SystemClock.elapsedRealtime();
            post(() -> {
                if (g!=client || !"DISCOVER".equals(phase)) return;
                if (settling!=null || routeTimeout!=null) return;
                // A suspended handler can receive a stale callback before its deadline runs.
                boolean late=discoveryTimeout!=null &&
                    SystemClock.elapsedRealtime()-discoveryStart>=discoveryBudget;
                discoveryEvent(invalidated?"CHANGED":late?
                    (arrival-discoveryStart>=discoveryBudget?"LATE":"QUEUED"):
                    status==OK?"OK":"ERROR");
                cancelDiscoveryDeadline();
                if (invalidated) { lostLink(g,"LOST_DISCOVER",false); return; }
                if (late || status!=OK) {
                    lostLink(g,late?"TIMEOUT_DISCOVER":"DISCOVERY_FAILED",false);
                    return;
                }
                BluetoothGattService svc=g.getService(service);
                channel=svc==null ? null : svc.getCharacteristic(FIELD);
                if (channel==null) { end("NO_SERVICE"); return; }
                // Never issue a second MTU request, even with a replacement GATT client.
                if (verifyRoute && rollingLink()) checkRoute(g,svc); else readyForStream(g);
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status) {
            post(() -> {
                if (g!=client || !"TLS".equals(phase)) return;
                if (c!=channel || status!=OK) { end("WRITE_REJECTED"); return; }
                advance();
            });
        }
        @Override public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value,int status) {
            post(() -> {
                if (g!=client) return;
                if (routeTimeout!=null) {
                    if (c!=route || invalidated || SystemClock.elapsedRealtime()>=routeDeadline ||
                            status!=OK || value==null || value.length!=0) {
                        routeReads[reconnects]=c!=route || invalidated?"CHANGED":
                            SystemClock.elapsedRealtime()>=routeDeadline?"LATE":status!=OK?"ERROR":"UNEXPECTED";
                        lostLink(g,"DISCOVERY_FAILED",false);
                        return;
                    }
                    routeReads[reconnects]="EMPTY";
                    cancelDiscoveryDeadline();
                    try {
                        checkTrust();
                        if (admitted()) readyForStream(g);
                    } catch (Exception failure) { phaseError(failure); }
                    return;
                }
                if (!"TLS".equals(phase)) return;
                if (c!=channel || status!=OK) { end("READ_REJECTED"); return; }
                try {
                    identity.acceptFrame(pipe,pairing,value);
                    if (value.length==1 && !pipe.success()) loop.postDelayed(Radio.this::advance,pipe.waiting()?750:100);
                    else advance();
                } catch (Exception ex) { phaseError(ex); }
            });
        }
    };
    private void end(String result) {
        if (done) return;
        close();
        listener.finish(result);
    }

    public void close() {
        if (done) return;
        done=true;
        incoming=null;
        cancelScanAlarm();
        if (pipe!=null) pipe.close();
        observe("STOP");
        loop.removeCallbacksAndMessages(null);
        routeTimeout=null;
        route=null;
        connecting=null;
        settling=null;
        discoveryTimeout=null;
        mtuTimeout=null;
        try { if (scanner != null) scanner.stopScan(scan); } catch (RuntimeException ignored) {}
        try { if (advertiser != null) advertiser.stopAdvertising(ad); } catch (RuntimeException ignored) {}
        try { if (client != null) client.disconnect(); } catch (RuntimeException ignored) {}
        try { if (client != null) client.close(); } catch (RuntimeException ignored) {}
        try { releaseRetired(); } catch (RuntimeException ignored) {}
        try { if (server != null) server.clearServices(); } catch (RuntimeException ignored) {}
        try { if (server != null) server.close(); } catch (RuntimeException ignored) {}
        client=null;
        channel=null;
        server=null;
        writer=negotiatedDevice=null;
    }
}
