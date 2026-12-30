package local.health.storage;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.function.LongSupplier;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.net.ssl.SSLException;
import local.health.protocol.SyncBatch;

/** Bounded exchange inside an already mutually authenticated stream. No transport or enrollment. */
public final class SyncSession {
    @FunctionalInterface public interface Trust {
        /** Return the currently authenticated scope, or null when the session is no longer live. */
        String current() throws Exception;
    }
    public interface Storage {
        // prepare/receive return owned arrays. Inputs are borrowed only during the call.
        long pendingCount();
        default boolean hasTail(int prepared) { return pendingCount()>prepared; }
        long committedCount();
        byte[] prepare(String scope);
        default byte[] prepareDirect(String scope) { return prepare(scope); }
        byte[] receive(String scope,byte[] challenge,byte[] payload);
        void acknowledge(String scope,byte[] challenge,byte[] receipt);
    }
    private final boolean phone;
    private final Storage queue;
    private final Trust trust;
    private final String scope;
    private final byte[] nonce = new byte[SyncBatch.NONCE];
    private final ByteBuffer buffer;
    private final int maxPayload;
    private static final int LEGACY_LIMIT=3, DIRECT_LIMIT=192;
    // Leave room for handshake, record overhead and framing under SecurePipe's 120000 byte cap.
    private static final int PAYLOAD_LIMIT=90*1024;
    private static final int PACKED=1<<30;
    private static final int CHARGING_TAIL=1<<29;
    private boolean allowHint, later;
    private java.util.function.Consumer<Boolean> progress;
    private final LongSupplier remaining;
    private final int limit;
    private int bytesLeft=PAYLOAD_LIMIT;
    private long offeredAt, estimateMs=1500;
    private boolean packed;
    private final boolean multi;
    private boolean started, sent, more, fresh, closed;
    private int packets, duplicates;
    private String result;

    public SyncSession(boolean phone,Storage queue,String scope,Trust trust,boolean multi) {
        this(phone,queue,scope,trust,multi,null);
    }

    public static SyncSession direct(boolean phone,Storage queue,String scope,Trust trust,LongSupplier remaining) {
        return new SyncSession(phone,queue,scope,trust,true,java.util.Objects.requireNonNull(remaining));
    }

    public void observeProgress(boolean allowHint,java.util.function.Consumer<Boolean> listener) {
        if (started || closed || remaining==null || progress!=null) throw new IllegalStateException();
        progress=java.util.Objects.requireNonNull(listener);
        this.allowHint=allowHint;
    }

    private SyncSession(boolean phone,Storage queue,String scope,Trust trust,boolean multi,LongSupplier remaining) {
        this.remaining=remaining;
        maxPayload=remaining==null ? SyncBatch.MAX_BYTES : SyncBatch.DIRECT_BYTES;
        buffer=ByteBuffer.allocate(maxPayload+SyncBatch.NONCE);
        limit=remaining==null?LEGACY_LIMIT:DIRECT_LIMIT;
        this.multi=multi;
        this.phone=phone;
        this.queue=queue;
        this.trust=java.util.Objects.requireNonNull(trust);
        if (!scope.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
        this.scope=scope;
    }

    public byte kind() { return (byte)(multi?11:10); }
    public int packets() { return packets; }
    public int duplicates() { return duplicates; }
    public boolean finished() { return result!=null; }
    public String result() { return result; }

    public void close() {
        if (closed) return;
        closed=true;
        Arrays.fill(nonce,(byte)0);
        Arrays.fill(buffer.array(),(byte)0);
    }

    private void checkTrust() throws Exception {
        if (!scope.equals(trust.current()) || remaining!=null && remaining.getAsLong()<=0)
            throw new SSLException("Inactive pair");
    }

    public byte[] start() throws Exception {
        if (closed || started) throw new SSLException("Unexpected start");
        checkTrust();
        started=true;
        buffer.limit(phone?4:nonce.length);
        if (!phone) return null;
        new SecureRandom().nextBytes(nonce);
        return nonce.clone();
    }

    public byte[] receive(byte value) throws Exception {
        if (closed || !started || finished()) throw new SSLException("Unexpected data");
        buffer.put(value);
        if (buffer.hasRemaining()) return null;
        buffer.flip();
        int length=buffer.limit();
        try {
            return consume();
        } catch (Exception failure) {
            close();
            throw failure;
        } finally {
            Arrays.fill(buffer.array(),0,length,(byte)0);
            if (finished()) close();
        }
    }

    private byte[] consume() throws Exception {
        if (phone && !sent) {
            int length=buffer.getInt();
            more=multi && length<0;
            if (more) {
                if (packets+1>=limit) throw new SSLException("Too many packets");
                length &= Integer.MAX_VALUE;
            }
            packed=remaining!=null && (length&PACKED)!=0;
            if (packed) length &= ~PACKED;
            later=remaining!=null && (length&CHARGING_TAIL)!=0;
            if (later) length &= ~CHARGING_TAIL;
            if (length<13 || length>maxPayload || length>bytesLeft)
                throw new SSLException("Invalid length");
            bytesLeft-=length;
            buffer.clear().limit(nonce.length+length);
            sent=true;
            return null;
        }
        checkTrust();
        if (!phone && !sent) {
            buffer.get(nonce);
            // A retry is always the first batch of a new window, with the full byte budget.
            // Near the end of the stream there can still be room for a smaller fresh batch.
            boolean wide=remaining!=null && bytesLeft>=SyncBatch.DIRECT_BYTES;
            byte[] data=wide ? queue.prepareDirect(scope) : queue.prepare(scope), wire=null;
            try {
                int count=(wide ? SyncBatch.Companion.readDirect(data) : SyncBatch.Companion.read(data)).getRows().size();
                wire=remaining==null ? data : pack(data);
                bytesLeft-=wire.length;
                if (bytesLeft<0) throw new SSLException("Transfer budget");
                boolean tail=multi && queue.hasTail(count);
                later=allowHint && tail;
                more=tail && packets+1<(allowHint ? limit : Math.min(limit,64)) && bytesLeft>=SyncBatch.MAX_BYTES;
                checkTrust();
                if (remaining!=null) {
                    offeredAt=remaining.getAsLong();
                    if (offeredAt<=0) throw new SSLException("Expired");
                    // The header promises one more batch. Budget for this one, the next
                    // and the final close, without requesting a new wake or extending time.
                    more=more && offeredAt>=2*estimateMs+1200;
                }
                sent=true;
                buffer.clear().limit(32);
                int header=wire.length | (more ? Integer.MIN_VALUE : 0) | (wire!=data ? PACKED : 0)
                    | (later ? CHARGING_TAIL : 0);
                return ByteBuffer.allocate(4+nonce.length+wire.length).putInt(header).put(nonce).put(wire).array();
            } finally {
                Arrays.fill(data,(byte)0);
                if (wire!=null && wire!=data) Arrays.fill(wire,(byte)0);
            }
        }
        if (phone) {
            byte[] echo=new byte[nonce.length];
            try {
                buffer.get(echo);
                if (!java.security.MessageDigest.isEqual(nonce,echo)) throw new SSLException("Stale challenge");
            } finally { Arrays.fill(echo,(byte)0); }
            byte[] data=unpack();
            byte[] ack=null;
            try {
                long before=queue.committedCount();
                checkTrust();
                ack=queue.receive(scope,nonce,data);
                long after=queue.committedCount();
                checkTrust();
                packets++;
                if (before==after) duplicates++; else fresh=true;
                if (progress!=null) progress.accept(later && fresh);
                if (more) {
                    // Commit each packet separately. Supply the next fresh challenge after the receipt.
                    sent=false;
                    buffer.clear().limit(4);
                    new SecureRandom().nextBytes(nonce);
                    return ByteBuffer.allocate(ack.length+nonce.length).put(ack).put(nonce).array();
                }
                result=fresh?"EVENT_RECEIVED":"EVENT_DUPLICATE";
                return ack.clone();
            } finally {
                Arrays.fill(data,(byte)0);
                if (ack!=null) Arrays.fill(ack,(byte)0);
            }
        }
        byte[] ack=new byte[32];
        buffer.get(ack);
        try { queue.acknowledge(scope,nonce,ack); }
        finally { Arrays.fill(ack,(byte)0); }
        packets++;
        long left=remaining==null?0:remaining.getAsLong();
        if (progress!=null) progress.accept(later);
        if (more) {
            if (remaining!=null) {
                long cost=offeredAt-left;
                estimateMs=Math.max(500,Math.max(cost,(estimateMs+cost)/2));
            }
            sent=false;
            buffer.clear().limit(nonce.length);
        } else result="EVENT_ACK";
        return null;
    }

    // One dictionary per canonical batch. No key, challenge, peer input or receipt
    // enters the compressor. Keep the original framing for small / poorly packed rows.
    private static byte[] pack(byte[] raw) {
        if (raw.length<384) return raw;
        Deflater codec=new Deflater(Deflater.BEST_SPEED);
        byte[] scratch=new byte[raw.length];
        try {
            codec.setInput(raw);
            codec.finish();
            int n=codec.deflate(scratch);
            return codec.finished() && n>=13 && n+128<=raw.length ? Arrays.copyOf(scratch,n) : raw;
        } finally { codec.end(); Arrays.fill(scratch,(byte)0); }
    }

    private byte[] unpack() throws Exception {
        if (!packed) {
            byte[] raw=new byte[buffer.remaining()];
            buffer.get(raw);
            return raw;
        }
        Inflater codec=new Inflater();
        byte[] scratch=new byte[maxPayload+1];
        try {
            int length=buffer.remaining();
            codec.setInput(buffer.array(),buffer.position(),length);
            int n=codec.inflate(scratch);
            if (!codec.finished() || codec.getRemaining()!=0 || n>maxPayload || n<length+128)
                throw new SSLException("Invalid packed batch");
            return Arrays.copyOf(scratch,n);
        } finally { codec.end(); Arrays.fill(scratch,(byte)0); }
    }
}
