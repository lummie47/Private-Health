package local.health.link;

public final class LinkRetry {
    private LinkRetry() {}
    static final int SEARCH_MS=15000;
    static final int CONNECT_MS=5000;
    private static final int LAST_RETRY_MS=9000;
    private static final int RETRY_PAUSE_MS=2400;
    private static final int DISCOVERY_GRACE_MS=1000;
    private static final int SCHEDULING_MARGIN_MS=250;
    static final int DISCOVERY_MS=5000;
    static final int RETRY_DISCOVERY_MS=9000;
    private static final int SHIFT_MS=2500;
    static final int RETRY_SETTLE_MS=600;
    static final int FIRST_SETTLE_MS=400;
    static final int MTU_WAIT_MS=3000;
    public static boolean withinScan(long age) { return age>=0 && age<SEARCH_MS; }
    // Keep at least 900 ms for releasing a silent client before the 11.4 s target.
    private static final int ROUTE_LIMIT_MS=LAST_RETRY_MS+RETRY_PAUSE_MS-900;
    static long routeWait(int retries,long age) {
        if (retries!=0 || age<0 || age>LAST_RETRY_MS) return 2000L;
        return Math.min(2000L,ROUTE_LIMIT_MS-SCHEDULING_MARGIN_MS-age);
    }

    static int routeRetry(boolean rolling,int retries,long age,int operations,long started) {
        if (!rolling || retries!=0 || operations!=0 || started<0 || started>LAST_RETRY_MS ||
                age<started || age>started+routeWait(0,started)+SCHEDULING_MARGIN_MS) return -1;
        return RETRY_PAUSE_MS-(int)Math.max(0,age-LAST_RETRY_MS);
    }
    // Only interrupt an early connection if a replacement would still fit.
    // A late first connection and the retry share the original absolute search deadline.
    static long connectWait(int retries,long age) {
        if (!withinScan(age)) return 0;
        if (retries==0 && age<=LAST_RETRY_MS-CONNECT_MS) return CONNECT_MS;
        return SEARCH_MS-age;
    }
    // Let an early discovery use some of the second attempt's budget. Retain
    // 250 ms of scheduling margin before the reconnect cut-off.
    static int firstDiscovery(long age) {
        if (!withinScan(age)) return DISCOVERY_MS;
        // Late starts already had one longer attempt without a replacement.
        if (age>LAST_RETRY_MS-DISCOVERY_MS) return DISCOVERY_MS+SHIFT_MS;
        return (int)Math.min(DISCOVERY_MS+SHIFT_MS,
            LAST_RETRY_MS+DISCOVERY_GRACE_MS-SCHEDULING_MARGIN_MS-age);
    }

    static int repeatDiscovery(long firstUsed) {
        long shifted=Math.max(0,Math.min(SHIFT_MS,firstUsed-DISCOVERY_MS));
        return RETRY_DISCOVERY_MS-(int)shifted;
    }
    // Only before the first TLS frame. The same device, no rescan.
    public static int initialLink(boolean rolling,String phase,int retries,long age,int operations) {
        return initialLink(rolling,phase,retries,age,operations,-1);
    }

    static int initialLink(boolean rolling,String phase,int retries,long age,int operations,long discoveryAt) {
        if (!rolling || retries!=0 || operations!=0 || age<0) return -1;
        boolean discover="DISCOVER".equals(phase);
        if (!discover && !"CONNECT".equals(phase) && !"MTU".equals(phase)) return -1;
        if (age<=LAST_RETRY_MS) return RETRY_PAUSE_MS;
        // Only a discovery actually started in the original retry range may borrow
        // from the pause. The replacement is still due by 11.4 s after scan start.
        if (!discover || discoveryAt<0 || discoveryAt>LAST_RETRY_MS-DISCOVERY_MS ||
                age>discoveryAt+firstDiscovery(discoveryAt)+SCHEDULING_MARGIN_MS) return -1;
        return RETRY_PAUSE_MS-(int)(age-LAST_RETRY_MS);
    }
}
