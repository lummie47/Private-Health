package local.health.link;

import local.health.storage.SyncSession;

/** The same bounded exchange for the isolated fixture and the Direct variant. */
public class QueueFlow implements SecurePipe.Flow {
    private final SyncSession session;

    public QueueFlow(SyncSession session) { this.session=session; }

    @Override public boolean wide() { return true; }
    @Override public void release() { session.close(); }
    public int packets() { return session.packets(); }
    public int duplicates() { return session.duplicates(); }
    @Override public byte kind() { return session.kind(); }
    @Override public boolean finished() { return session.finished(); }
    @Override public String result() { return session.result(); }
    @Override public byte[] start() throws Exception { return session.start(); }
    @Override public byte[] receive(byte value) throws Exception { return session.receive(value); }
}
