package local.health.link;

import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.util.ArrayDeque;
import java.util.Arrays;
import javax.net.ssl.*;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.*;

/** Bounded TLS 1.3 byte stream. One fresh context per attempt. No sockets or fallback. */
public final class SecurePipe {
    public interface Flow {
        default boolean wide() { return false; }
        // Returned blocks belong to the stream and are cleared after wrapping.
        byte[] start() throws Exception;
        byte[] receive(byte value) throws Exception;
        default void release() {}
        boolean finished();
        String result();
        default byte kind() { return BATCH; }
    }

    public static class Interrupted extends Exception {
        public final String stage;
        protected Interrupted(String stage) { this.stage=stage; }
    }

    public interface Host {
        void compare(SSLEngine engine, byte[] context) throws Exception;
        void remember(byte[] binding) throws Exception;
        default void activate() throws Exception {}
    }
    // Default LE ATT MTU (23), minus three ATT bytes and our framing byte.
    public static final int COMPACT = 19, CHUNK = 128, MAX_CHUNK = 480;

    public static int capacity(int mtu) {
        if (mtu<CHUNK+4) throw new IllegalArgumentException();
        return Math.min(MAX_CHUNK,mtu-4);
    }
    private static final byte OFFER=1, YES=2, STORED=3, RESUME=4, PING=5, PONG=6, ACK=7, DONE=8, BATCH=9;
    private final ByteBuffer input = ByteBuffer.allocate(65536);
    private final ByteBuffer output = ByteBuffer.allocate(65536);
    private final ByteBuffer clear = ByteBuffer.allocate(32768);
    private final ArrayDeque<ByteBuffer> send = new ArrayDeque<>();
    private final Flow delivery;
    private void queue(byte value) { send.add(ByteBuffer.wrap(new byte[]{value})); }
    private void queueBlock(byte[] bytes) { if (bytes!=null) send.add(ByteBuffer.wrap(bytes)); }
    private final SSLEngine tls;
    private final Host host;
    private final boolean client, first;
    private final byte[] local, expected;
    private byte[] binding;
    private boolean hello, shown, approved, remoteYes, saved, ping, pong, ack;
    private boolean handshake, complete, failed, closed;
    private int budget = 120000;
    private final Peer trust;

    private static void require(boolean valid) throws SSLException {
        if (!valid) throw new SSLException("Invalid trial state");
    }

    private static byte[] pin(X509Certificate cert) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
    }

    // Platform operations only. The profile is deliberately narrower than public web PKI.
    private static void validateLeaf(X509Certificate c,boolean server) throws GeneralSecurityException {
        if (c==null || !c.getIssuerX500Principal().equals(c.getSubjectX500Principal())
                || c.hasUnsupportedCriticalExtension() || c.getBasicConstraints()>=0
                || !"1.2.840.10045.4.3.2".equals(c.getSigAlgOID())
                || !(c.getPublicKey() instanceof ECPublicKey ec)) throw new CertificateException();
        c.checkValidity();
        boolean[] usage=c.getKeyUsage();
        if (usage!=null && (usage.length==0 || !usage[0])) throw new CertificateException();
        var purposes=c.getExtendedKeyUsage();
        if (purposes!=null && !purposes.contains(server?"1.3.6.1.5.5.7.3.1":"1.3.6.1.5.5.7.3.2"))
            throw new CertificateException();
        AlgorithmParameters parameters=AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec required=parameters.getParameterSpec(ECParameterSpec.class), actual=ec.getParams();
        if (actual==null || !required.getCurve().equals(actual.getCurve())
                || !required.getGenerator().equals(actual.getGenerator())
                || !required.getOrder().equals(actual.getOrder())
                || required.getCofactor()!=actual.getCofactor()) throw new CertificateException();
        c.verify(c.getPublicKey());
    }

    // Only the supplied private key handle is exposed to the TLS provider.
    private static final class SingleKey extends X509ExtendedKeyManager {
        final PrivateKey key;
        final X509Certificate cert;
        SingleKey(PrivateKey k, X509Certificate c) { key=k; cert=c; }
        private String select(String type) { return "EC".equals(type) ? "probe" : null; }
        @Override public String chooseEngineServerAlias(String t, Principal[] p, SSLEngine e) { return select(t); }
        @Override public String chooseEngineClientAlias(String[] types, Principal[] p, SSLEngine e) {
            for (String t : types) if (select(t) != null) return "probe";
            return null;
        }
        @Override public PrivateKey getPrivateKey(String a) { return "probe".equals(a) ? key : null; }
        @Override public X509Certificate[] getCertificateChain(String a) {
            return "probe".equals(a) ? new X509Certificate[]{cert} : null;
        }
        @Override public String[] getClientAliases(String t, Principal[] p) {
            return select(t)==null ? null : new String[]{"probe"};
        }
        @Override public String[] getServerAliases(String t, Principal[] p) { return getClientAliases(t,p); }
        @Override public String chooseClientAlias(String[] t, Principal[] p, Socket s) { return chooseEngineClientAlias(t,p,null); }
        @Override public String chooseServerAlias(String t, Principal[] p, Socket s) { return select(t); }
    }

    // First contact is provisional. No binding until both people-facing prompts are approved.
    private final class Peer implements X509TrustManager {
        private boolean mismatch;
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        public void checkClientTrusted(X509Certificate[] chain,String auth) throws CertificateException {
            check(chain, false);
        }
        public void checkServerTrusted(X509Certificate[] chain,String auth) throws CertificateException {
            check(chain, true);
        }
        private void check(X509Certificate[] chain, boolean server) throws CertificateException {
            if (server != client || chain == null || chain.length != 1) throw new CertificateException();
            X509Certificate c = chain[0];
            try {
                validateLeaf(c,server);
                byte[] candidate=pin(c);
                if (MessageDigest.isEqual(local,candidate)) throw new CertificateException();
                if (expected != null && !MessageDigest.isEqual(expected,candidate)) {
                    mismatch=true;
                    throw new CertificateException();
                }
            } catch (GeneralSecurityException ex) { throw new CertificateException(ex); }
        }
    }

    public SecurePipe(boolean isClient, PrivateKey key, X509Certificate cert, byte[] knownPeer, Host host)
            throws Exception {
        this(isClient,key,cert,knownPeer,host,null);
    }

    public SecurePipe(boolean isClient, PrivateKey key, X509Certificate cert, byte[] knownPeer, Host host,
               Flow delivery) throws Exception {
        this(isClient,key,cert,knownPeer,host,delivery,knownPeer==null);
    }

    public SecurePipe(boolean isClient, PrivateKey key, X509Certificate cert, byte[] knownPeer, Host host,
               Flow delivery, boolean enrollment) throws Exception {
        require(enrollment ? delivery==null && host!=null : knownPeer!=null);
        validateLeaf(cert,!isClient);
        this.delivery=delivery;
        this.host=host;
        client=isClient;
        local=pin(cert);
        first=enrollment;
        expected=knownPeer==null ? null : knownPeer.clone();
        require(expected==null || (expected.length==32 && !MessageDigest.isEqual(local,expected)));
        trust=new Peer();
        SSLContext context=SSLContext.getInstance("TLSv1.3");
        context.init(new KeyManager[]{new SingleKey(key,cert)},new TrustManager[]{trust},null);
        tls=context.createSSLEngine();
        tls.setUseClientMode(client);
        tls.setEnabledProtocols(new String[]{"TLSv1.3"});
        if (!client) tls.setNeedClientAuth(true);
        tls.beginHandshake();
        pump();
    }

    public boolean wrongKey() { return trust.mismatch; }
    public boolean success() { return complete && !failed && send.isEmpty() && output.position()==0; }
    public boolean waiting() { return !closed && shown && (!approved || !remoteYes); }

    // Called on the same link thread as accept/next. A partial exchange must
    // never turn into a success merely because its pending output was cleared.
    public void close() {
        if (closed) return;
        closed=true;
        if (!success()) failed=true;
        Arrays.fill(clear.array(),(byte)0);
        for (var pending:send) Arrays.fill(pending.array(),(byte)0);
        send.clear();
        if (delivery!=null) delivery.release();
    }

    public void confirm() throws Exception {
        try {
            require(!closed && !failed && shown && !approved && !complete);
            approved=true;
            queue(YES);
            commitIfApproved();
            pump();
        } catch (Exception ex) { failed=true; close(); throw ex; }
    }

    private void commitIfApproved() throws Exception {
        if (approved && remoteYes && !saved) {
            host.remember(binding.clone());
            saved=true;
            queue(STORED);
        }
    }

    private void established() throws Exception {
        require(!handshake && "TLSv1.3".equals(tls.getSession().getProtocol()));
        var chain=tls.getSession().getPeerCertificates();
        require(chain.length==1 && chain[0] instanceof X509Certificate);
        X509Certificate peer=(X509Certificate)chain[0];
        trust.check(new X509Certificate[]{peer},client);
        binding=ByteBuffer.allocate(64).put(local).put(pin(peer)).array();
        handshake=true;
        queue(first ? OFFER : delivery!=null ? delivery.kind() : RESUME);
    }

    private void receive(byte b) throws Exception {
        require(handshake && !complete);
        if (!hello) {
            require(b==(first ? OFFER : delivery!=null ? delivery.kind() : RESUME));
            hello=true;
            if (first) {
                // Both public-key pins in canonical phone,watch order bind the displayed TLS exporter.
                byte[] context=client ? ByteBuffer.allocate(64).put(binding,32,32).put(local).array() : binding.clone();
                shown=true;
                host.compare(tls,context);
            } else if (delivery!=null) queueBlock(delivery.start());
            else if (client) queue(PING);
        } else if (first) {
            if (b==YES && !remoteYes) {
                remoteYes=true;
                commitIfApproved();
            } else {
                require(b==STORED && saved && remoteYes);
                host.activate();
                complete=true;
            }
        } else if (delivery!=null) {
            if (!delivery.finished()) {
                queueBlock(delivery.receive(b));
                if (client && delivery.finished()) queue(ACK);
            } else {
                require(b==(client ? DONE : ACK));
                if (!client) queue(DONE);
                complete=true;
            }
        } else if (!client && b==PING && !ping) {
            ping=true;
            queue(PONG);
        } else if (client && b==PONG && !pong) {
            pong=true;
            queue(ACK);
        } else if (!client && b==ACK && ping && !ack) {
            ack=true;
            queue(DONE);
            complete=true;
        } else if (client && b==DONE && pong) {
            complete=true;
        } else throw new SSLException("Out of order");
    }

    // The leading byte is BLE framing. Empty polls never count as TLS or application messages.
    public byte[] next() throws Exception { return next(CHUNK); }

    public byte[] next(int capacity) throws Exception {
        require(!closed && !failed && (capacity==COMPACT || (capacity>=CHUNK && capacity<=MAX_CHUNK)));
        output.flip();
        int n=Math.min(capacity,output.remaining());
        byte[] frame=new byte[1+n];
        frame[0]=(byte)(n==0 ? 0 : 1);
        output.get(frame,1,n);
        output.compact();
        return frame;
    }

    public void accept(byte[] frame) throws Exception {
        try {
            require(!closed && !failed && frame!=null && frame.length>0 && frame.length<=1+MAX_CHUNK);
            require((budget-=frame.length)>0);
            if (frame.length==1) { require(frame[0]==0); return; }
            require(frame[0]==1 && frame.length-1<=input.remaining());
            input.put(frame,1,frame.length-1);
            pump();
        } catch (Exception ex) { failed=true; close(); throw ex; }
    }

    private void pump() throws Exception {
        for (int guard=0; guard<128; guard++) {
            SSLEngineResult.HandshakeStatus status=tls.getHandshakeStatus();
            if (status==NEED_TASK) {
                Runnable task=tls.getDelegatedTask();
                require(task!=null);
                task.run();
                continue;
            }
            if (status==NOT_HANDSHAKING && !handshake) established();
            SSLEngineResult result;
            if (status==NEED_WRAP || (status==NOT_HANDSHAKING && !send.isEmpty())) {
                boolean payload=status==NOT_HANDSHAKING;
                ByteBuffer src=payload ? send.element() : ByteBuffer.allocate(0);
                int begin=src.position();
                result=tls.wrap(src,output);
                if (payload) Arrays.fill(src.array(),begin,src.position(),(byte)0);
                if (payload && !src.hasRemaining()) send.remove();
            } else {
                if (input.position()==0) return;
                input.flip();
                clear.clear();
                result=tls.unwrap(input,clear);
                input.compact();
                int produced=clear.position();
                clear.flip();
                try {
                    if (result.getStatus()==SSLEngineResult.Status.BUFFER_UNDERFLOW) return;
                    while (clear.hasRemaining()) receive(clear.get());
                } finally { Arrays.fill(clear.array(),0,produced,(byte)0); }
            }
            require(result.getStatus()==SSLEngineResult.Status.OK);
            if (result.getHandshakeStatus()==FINISHED && !handshake) established();
            if (result.bytesConsumed()==0 && result.bytesProduced()==0 && tls.getHandshakeStatus()==status) return;
        }
        throw new SSLException("TLS work limit");
    }
}
