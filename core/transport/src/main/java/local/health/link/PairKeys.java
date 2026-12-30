package local.health.link;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.nio.ByteBuffer;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.security.auth.x500.X500Principal;

/** One local trust slot. Revocation never deletes the independent history key. */
public class PairKeys {
    public static final String STORE="AndroidKeyStore", SELF="tls-identity", SEAL="seal";
    protected final KeyStore keys;
    public enum State { EMPTY, PENDING, ACTIVE, REVOKED }
    private final android.util.AtomicFile file;
    protected final File dir;
    protected final boolean phone;
    private byte[] lease;
    // The pipe keeps its original role through the final STORED frame. Activation
    // changes the durable grant, never the kinds of frames this pipe can carry.
    private boolean enrollment, sealed, saved, activated;
    private SecurePipe livePipe;
    SecurePipe.Flow delivery;

    public PairKeys(File dir, boolean phone) throws Exception {
        this.phone=phone;
        this.dir=dir;
        keys=KeyStore.getInstance(STORE);
        keys.load(null);
        file=new android.util.AtomicFile(new File(dir,"paired"));
    }

    protected static void check(boolean ok) throws GeneralSecurityException {
        if (!ok) throw new GeneralSecurityException();
    }

    protected boolean emptyAllowed() { return true; }
    protected void onBinding(byte[] pins, State prior) throws Exception {}
    public boolean receptionActive() { return false; }
    protected boolean transferAllowed() { return true; }

    // Radio serializes these calls and changes to the trust slot on the same looper.
    // A buffered TLS frame still belongs to the exact session that produced it.
    public final void authorizeFrame(SecurePipe pipe,boolean pairing) throws Exception {
        check(pipe!=null && livePipe==pipe && pairing==enrollment);
        if (pairing) checkEnrollment();
        else check(transferAllowed() && current());
    }

    private void checkEnrollment() throws Exception {
        // Revocation removes the seal but deliberately preserves the encrypted
        // file. Comparing only that file would miss a withdrawal during recheck.
        check(enrollment && livePipe!=null && lease!=null &&
            keys.containsAlias(SEAL)==sealed && MessageDigest.isEqual(lease,box()));
    }

    public final byte[] nextFrame(SecurePipe pipe,boolean pairing,int capacity) throws Exception {
        authorizeFrame(pipe,pairing);
        return pipe.next(capacity);
    }

    public final void acceptFrame(SecurePipe pipe,boolean pairing,byte[] frame) throws Exception {
        authorizeFrame(pipe,pairing);
        pipe.accept(frame);
    }

    private byte[] box() throws Exception {
        if (!file.getBaseFile().exists()) return new byte[0];
        check(file.getBaseFile().length()==93);
        return file.readFully();
    }

    private byte[] stateBytes() throws Exception {
        check(keys.containsAlias(SELF) && keys.containsAlias(SEAL));
        byte[] raw=box();
        Cipher aes=Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE,keys.getKey(SEAL,null),new GCMParameterSpec(128,raw,0,12));
        aes.updateAAD(role());
        byte[] plain=aes.doFinal(raw,12,raw.length-12);
        byte[] own=MessageDigest.getInstance("SHA-256").digest(keys.getCertificate(SELF).getPublicKey().getEncoded());
        check(plain.length==65 && (plain[0]==1 || plain[0]==2) &&
                MessageDigest.isEqual(Arrays.copyOfRange(plain,1,33),own));
        return plain;
    }

    protected byte[] binding() throws Exception { return Arrays.copyOfRange(stateBytes(),1,65); }

    public State state() throws Exception {
        if (!file.getBaseFile().exists()) {
            check(!keys.containsAlias(SEAL) && emptyAllowed());
            return State.EMPTY;
        }
        check(keys.containsAlias(SELF));
        if (!keys.containsAlias(SEAL)) return State.REVOKED;
        return stateBytes()[0]==1 ? State.PENDING : State.ACTIVE;
    }

    public String fingerprint() throws Exception {
        byte[] bytes=stateBytes();
        byte[] a=Arrays.copyOfRange(bytes,1,33), b=Arrays.copyOfRange(bytes,33,65);
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        sha.update(phone ? a : b);
        byte[] hash=sha.digest(phone ? b : a);
        StringBuilder text=new StringBuilder();
        for (int i=0;i<6;i++) {
            if (i==2 || i==4) text.append(' ');
            text.append(String.format(java.util.Locale.ROOT,"%02X",hash[i]&255));
        }
        return text.toString();
    }

    public boolean live(byte[] pins) throws Exception {
        return pins!=null && current() && state()==State.ACTIVE && MessageDigest.isEqual(pins,binding());
    }

    public boolean current() throws Exception {
        return lease!=null && keys.containsAlias(SEAL) && MessageDigest.isEqual(lease,box());
    }

    public byte[] ticket() throws Exception {
        check(state()==State.ACTIVE);
        return box();
    }

    public boolean matches(byte[] ticket) throws Exception {
        return state()==State.ACTIVE && MessageDigest.isEqual(ticket,box());
    }

    public void revoke() throws Exception {
        State state=state();
        check(state==State.ACTIVE || state==State.PENDING);
        if (lease!=null) check(current());
        if (livePipe!=null) livePipe.close();
        keys.deleteEntry(SEAL);
        check(state()==State.REVOKED);
    }

    public String scope() throws Exception {
        check(state()==State.ACTIVE);
        return scopeFor(binding());
    }

    protected static String scopeFor(byte[] pins) throws Exception {
        check(pins.length==64);
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(pins);
        StringBuilder text=new StringBuilder();
        for (byte value:hash) text.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
        return text.toString();
    }

    public SecurePipe enroll(SecurePipe.Host host) throws Exception {
        return openSession(true,host,null,SELF);
    }

    public SecurePipe exchange(SecurePipe.Flow event) throws Exception {
        check(event!=null);
        return openSession(false,null,event,SELF);
    }

    protected final SecurePipe openSession(boolean pairing, SecurePipe.Host host, SecurePipe.Flow flow,
                                           String alias) throws Exception {
        if (livePipe!=null) livePipe.close();
        livePipe=null;
        delivery=flow;
        enrollment=pairing;
        saved=false;
        activated=false;
        State state=state();
        sealed=state==State.ACTIVE || state==State.PENDING;
        lease=box();
        byte[] expected=null;
        if (enrollment && (state==State.EMPTY || state==State.REVOKED)) {
            if (!keys.containsAlias(SELF)) generate(SELF);
        } else {
            check(state==State.ACTIVE || (enrollment && state==State.PENDING));
            byte[] binding=binding();
            expected=Arrays.copyOfRange(binding,32,64);
        }
        PrivateKey key=(PrivateKey)keys.getKey(alias,null);
        check(key!=null && key.getEncoded()==null);
        X509Certificate cert=(X509Certificate)keys.getCertificate(alias);
        cert.verify(cert.getPublicKey());
        livePipe=new SecurePipe(!phone,key,cert,expected,host,delivery,enrollment);
        return livePipe;
    }

    private void write(byte status,byte[] pins,SecretKey secret) throws Exception {
        Cipher aes=Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE,secret);
        aes.updateAAD(role());
        byte[] encrypted=aes.doFinal(ByteBuffer.allocate(65).put(status).put(pins).array());
        check(aes.getIV().length==12 && encrypted.length==81);
        byte[] data=ByteBuffer.allocate(93).put(aes.getIV()).put(encrypted).array();
        java.io.FileOutputStream out=file.startWrite();
        try {
            out.write(data);
            file.finishWrite(out);
        } catch (Exception ex) { file.failWrite(out); throw ex; }
        check(MessageDigest.isEqual(box(),data));
        lease=data;
    }

    public void save(byte[] pins) throws Exception {
        checkEnrollment();
        check(!saved && pins!=null && pins.length==64);
        State prior=state();
        check(sealed==(prior==State.ACTIVE || prior==State.PENDING));
        if (prior==State.ACTIVE || prior==State.PENDING) {
            check(current() && MessageDigest.isEqual(binding(),pins));
            onBinding(pins,prior);
        } else {
            onBinding(pins,prior);
            write((byte)1,pins,newKey(SEAL));
            sealed=true;
        }
        saved=true;
    }

    public void activate() throws Exception {
        checkEnrollment();
        check(saved && !activated && current());
        if (state()==State.PENDING) write((byte)2,binding(),(SecretKey)keys.getKey(SEAL,null));
        check(state()==State.ACTIVE);
        activated=true;
    }

    protected void generate(String alias) throws Exception {
        KeyPairGenerator generator=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,STORE);
        generator.initialize(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                // TLS may supply an already computed digest to the Keystore signer.
                .setDigests(KeyProperties.DIGEST_SHA256,KeyProperties.DIGEST_NONE)
                .setCertificateSubject(new X500Principal("CN=Local Device")).build());
        generator.generateKeyPair();
    }

    private byte[] role() { return new byte[]{1,(byte)(phone ? 1 : 2)}; }

    public static SecretKey newKey(String alias) throws Exception {
        KeyGenerator kg=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,STORE);
        kg.init(new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setKeySize(256)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return kg.generateKey();
    }
}
