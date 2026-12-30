#!/usr/bin/env bash
# Deterministic host check of the actual Radio callbacks. No Bluetooth or device access.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}/platforms/android-36/android.jar"
test -r "$sdk"
mkdir -p "$work/classes"
cat >"$work/PairKeys.java" <<'JAVA'
package local.health.link;
class PairKeys {
    boolean trusted=true, active=true, allowed=true;
    protected boolean transferAllowed() { return allowed; }
    void authorizeFrame(SecurePipe pipe,boolean pairing) throws Exception {
        if (!trusted) throw new java.security.GeneralSecurityException();
    }
    boolean expireDuringFrame;
    int calls;
    private void expire() {
        if (!expireDuringFrame || !allowed) throw new AssertionError();
        calls++;
        allowed=false;
    }
    byte[] nextFrame(SecurePipe pipe,boolean pairing,int capacity) throws Exception {
        if (delivery.exchange==null) { expire(); return new byte[2]; }
        authorizeFrame(pipe,pairing);
        return pipe.next(capacity);
    }
    void acceptFrame(SecurePipe pipe,boolean pairing,byte[] frame) throws Exception {
        if (delivery.exchange==null) { expire(); return; }
        authorizeFrame(pipe,pairing);
        pipe.accept(frame);
    }
    boolean receptionActive() { return active; }
    final Flow delivery=new Flow();
    static class Flow {
        SecurePipe.Flow exchange;
        boolean wide() { return true; }
        String result() { return exchange.result(); }
    }
}
JAVA
# Compile against the platform first. Replace Android radio objects, keep the JVM TLS engine.
javac -encoding UTF-8 -cp "$sdk" -d "$work/classes" "$work/PairKeys.java" \
    core/transport/src/main/java/local/health/link/{SecurePipe,LinkRetry,Radio}.java
for type in bluetooth.BluetoothGattCallback bluetooth.BluetoothGattServerCallback \
            bluetooth.le.ScanCallback bluetooth.le.AdvertiseCallback; do
    printf 'package android.%s; public class %s {}\n' "${type%.*}" "${type##*.}" >"$work/${type##*.}.java"
done
cat >"$work/SystemClock.java" <<'JAVA'
package android.os;
public class SystemClock {
    public static long now;
    public static long suspended;
    public static long uptimeMillis() { return now-suspended; }
    public static long elapsedRealtime() { return now; }
    public static long elapsedRealtimeNanos() { return now*1_000_000L; }
}
JAVA
cat >"$work/Build.java" <<'JAVA'
package android.os;
public class Build { public static class VERSION { public static int SDK_INT=36; } }
JAVA
cat >"$work/ParcelUuid.java" <<'JAVA'
package android.os;
public record ParcelUuid(java.util.UUID value) {}
JAVA
cat >"$work/ScanRecord.java" <<'JAVA'
package android.bluetooth.le;
public class ScanRecord {
    public java.util.UUID service;
    public java.util.List<android.os.ParcelUuid> getServiceUuids() {
        return java.util.List.of(new android.os.ParcelUuid(service));
    }
}
JAVA
cat >"$work/ScanResult.java" <<'JAVA'
package android.bluetooth.le;
public class ScanResult {
    public final android.bluetooth.BluetoothDevice device=new android.bluetooth.BluetoothDevice();
    public final ScanRecord record=new ScanRecord();
    public boolean connectable=true;
    public long observed;
    public ScanRecord getScanRecord() { return record; }
    public android.bluetooth.BluetoothDevice getDevice() { return device; }
    public boolean isConnectable() { return connectable; }
    public long getTimestampNanos() { return observed; }
}
JAVA
cat >"$work/Context.java" <<'JAVA'
package android.content;
public class Context {
    public final android.app.AlarmManager alarm=new android.app.AlarmManager();
    public <T> T getSystemService(Class<T> type) { return type.cast(alarm); }
}
JAVA
cat >"$work/AlarmManager.java" <<'JAVA'
package android.app;
public class AlarmManager {
    public interface OnAlarmListener { void onAlarm(); }
    public static final int ELAPSED_REALTIME_WAKEUP=2;
    public OnAlarmListener pending;
    public long deadline;
    public boolean refuse;
    public void setExact(int type,long target,String tag,OnAlarmListener listener,android.os.Handler handler) {
        if (type!=ELAPSED_REALTIME_WAKEUP || pending!=null || handler==null) throw new AssertionError();
        if (refuse) throw new SecurityException();
        pending=listener;
        deadline=target;
    }
    public void cancel(OnAlarmListener listener) {
        if (pending==listener) pending=null;
    }
}
JAVA
cat >"$work/BluetoothLeScanner.java" <<'JAVA'
package android.bluetooth.le;
public class BluetoothLeScanner {
    public int stops;
    public void stopScan(ScanCallback callback) { stops++; }
}
JAVA
cat >"$work/Handler.java" <<'JAVA'
package android.os;
public class Handler {
    public static final java.util.TreeMap<Long,Runnable> due=new java.util.TreeMap<>();
    public Handler(Looper unused) {}
    public static boolean defer;
    public boolean post(Runnable action) {
        if (defer) return postDelayed(action,0);
        action.run();
        return true;
    }
    public boolean postDelayed(Runnable action,long ms) {
        if (due.putIfAbsent(SystemClock.now+ms,action)!=null) throw new AssertionError();
        return true;
    }
    public static void next() {
        var entry=due.pollFirstEntry();
        SystemClock.now=Math.max(SystemClock.now,entry.getKey());
        entry.getValue().run();
    }
    public void removeCallbacks(Runnable action) { due.values().removeIf(item->item==action); }
    public void removeCallbacksAndMessages(Object unused) { due.clear(); }
}
JAVA
cat >"$work/BluetoothDevice.java" <<'JAVA'
package android.bluetooth;
public class BluetoothDevice {
    public BluetoothGatt latest;
    public BluetoothGatt connectGatt(android.content.Context ctx,boolean auto,BluetoothGattCallback cb,int transport) {
        if (auto || transport!=2) throw new AssertionError();
        return latest=new BluetoothGatt(this);
    }
}
JAVA
cat >"$work/BluetoothLeAdvertiser.java" <<'JAVA'
package android.bluetooth.le;
public class BluetoothLeAdvertiser {
    public int stops;
    public void stopAdvertising(AdvertiseCallback callback) { stops++; }
}
JAVA
cat >"$work/BluetoothGatt.java" <<'JAVA'
package android.bluetooth;
public class BluetoothGatt {
    public static final int GATT_REQUEST_NOT_SUPPORTED=6;
    private final BluetoothDevice device;
    public boolean accepted=true, closed;
    public int discoveries,disconnects,closes,requests;
    public int probes;
    public byte[] sent;
    public int writeCharacteristic(BluetoothGattCharacteristic channel,byte[] data,int mode) {
        if (sent!=null || closed || mode!=2 || channel==null) throw new AssertionError();
        sent=data.clone();
        return 0;
    }
    public boolean acceptRead=true;
    public boolean readCharacteristic(BluetoothGattCharacteristic channel) {
        if (channel==null) throw new AssertionError();
        probes++;
        return acceptRead;
    }
    public BluetoothGatt(BluetoothDevice d) { device=d; }
    public BluetoothDevice getDevice() { return device; }
    public long requestDelay,discoveryDelay;
    public boolean requestMtu(int size) {
        requests++;
        android.os.SystemClock.now+=requestDelay;
        return accepted;
    }
    public BluetoothGattService getService(java.util.UUID id) { return new BluetoothGattService(); }
    public boolean discoverServices() {
        discoveries++;
        android.os.SystemClock.now+=discoveryDelay;
        return true;
    }
    public void disconnect() { disconnects++; }
    public void close() { closed=true; closes++; }
}
JAVA
cat >"$work/BluetoothGattService.java" <<'JAVA'
package android.bluetooth;
public class BluetoothGattService {
    public BluetoothGattCharacteristic getCharacteristic(java.util.UUID id) {
        var result=new BluetoothGattCharacteristic();
        result.id=id;
        return result;
    }
}
JAVA
cat >"$work/BluetoothGattCharacteristic.java" <<'JAVA'
package android.bluetooth;
public class BluetoothGattCharacteristic {
    public java.util.UUID id;
    public java.util.UUID getUuid() { return id; }
}
JAVA
cat >"$work/BluetoothGattServer.java" <<'JAVA'
package android.bluetooth;
public class BluetoothGattServer {
    public boolean closed;
    public int responses,lastStatus;
    public byte[] response;
    public boolean sendResponse(BluetoothDevice d,int id,int status,int offset,byte[] value) {
        responses++;
        lastStatus=status;
        response=value;
        return true;
    }
    public void clearServices() {}
    public void close() { closed=true; }
}
JAVA
cp="$work/classes:$sdk"
javac -encoding UTF-8 -cp "$cp" -d "$work/classes" "$work"/*.java checks/pair-probe/fixture/{RadioCheck,RadioStreamCheck}.java
java -cp "$cp" local.health.link.RadioCheck
for id in watch phone other; do
    keytool -genkeypair -storetype PKCS12 -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
        -alias test -keystore "$work/$id" -storepass temporary -dname CN=Fixture -validity 1 >/dev/null 2>&1
done
java -cp "$cp" local.health.link.RadioStreamCheck "$work"
if [[ $# -ne 0 ]]; then
    [[ $# -eq 2 && $1 == --queue && -n "$2" ]] || exit 2
    cp="$work/classes:$2:$sdk"
    javac -encoding UTF-8 -cp "$cp" -d "$work/classes" checks/pair-probe/fixture/{RadioQueueCheck,VirtualWatch,EventDayCheck}.java
    java -cp "$cp" local.health.link.RadioQueueCheck "$work"
    java -cp "$cp" local.health.link.EventDayCheck "$work"
fi
