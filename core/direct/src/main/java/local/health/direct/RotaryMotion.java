package local.health.direct;

/** One watch scroll trajectory. Input adds distance, display frames advance it. */
final class RotaryMotion {
    private static final double RATE=1.0/23.0; // inverse milliseconds
    private double position,target,velocity;
    private int displayed,direction;
    private long frame,last;
    private boolean moving;

    boolean moving() { return moving; }

    void stop() {
        moving=false;
        direction=0;
        velocity=0;
    }

    void turn(long now,int current,int end,double distance) {
        if (!Double.isFinite(distance) || distance==0) return;
        int sign=distance>0 ? 1 : -1;
        // A reversal must take effect at the visible pixel, even halfway through a burst.
        if (sign!=direction || displayed!=current || now<last || now-last>280) {
            position=target=displayed=current;
            velocity=0;
            frame=now;
        }
        if (!moving) frame=now;
        direction=sign;
        last=now;
        target=Math.max(0,Math.min(end,target+distance));
        moving=Math.round(target)!=current;
        if (!moving) {
            position=current;
            velocity=0;
        }
    }

    int step(long now,int current,int end,double scale) {
        // An external scroll (including accessibility) owns the new position.
        if (!moving || current!=displayed || current>end || target>end || now<frame) {
            stop();
            return current;
        }
        if (scale>0 && Double.isFinite(scale) && now-last<230*scale) {
            // Exact critically damped response over this frame. Keep velocity between ticks.
            double dt=(now-frame)/scale;
            double gap=position-target;
            double slope=velocity+RATE*gap;
            double decay=Math.exp(-RATE*dt);
            position=target+(gap+slope*dt)*decay;
            velocity=(velocity-RATE*slope*dt)*decay;
            frame=now;
            if ((target-position)*direction>0 && Math.round(position)!=Math.round(target))
                return displayed=(int)Math.round(position);
        }
        moving=false;
        velocity=0;
        displayed=(int)Math.round(target);
        position=displayed;
        return displayed;
    }
}
