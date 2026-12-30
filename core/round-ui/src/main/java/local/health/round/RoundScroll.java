package local.health.round;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;

/** Viewport decoration shared by the watch's Compose lists and pairing ScrollView.
 * No touch surface, animation loop, timer or offscreen layer. */
public final class RoundScroll {
    private final Paint shade=new Paint();
    private final Paint arc=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density,depth;

    public RoundScroll(float density) {
        this.density=density;
        depth=22*density;
        shade.setShader(new LinearGradient(0,0,0,depth,
            new int[]{0xff000000,0xff000000,0xb3000000,0x00000000},
            new float[]{0f,0.22f,0.63f,1f},Shader.TileMode.CLAMP));
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
    }

    public void draw(Canvas canvas,float width,float height,boolean above,boolean below,float fraction) {
        if ((!above && !below) || width<=0 || height<=2*depth) return;
        if (above) canvas.drawRect(0,0,width,depth,shade);
        if (below) {
            int saved=canvas.save();
            canvas.translate(0,height);
            canvas.scale(1,-1);
            canvas.drawRect(0,0,width,depth,shade);
            canvas.restoreToCount(saved);
        }
        float cx=width/2,cy=height/2,r=Math.min(cx,cy)-5*density;
        if (r<=0 || Math.abs(width-height)>2*density) return;
        float progress=!above?0:!below?1:Float.isFinite(fraction)?Math.max(0,Math.min(1,fraction)):0;
        arc.setStrokeWidth(1.25f*density);
        arc.setColor(0xff303d3b);
        canvas.drawArc(cx-r,cy-r,cx+r,cy+r,-22,44,false,arc);
        arc.setStrokeWidth(2*density);
        arc.setColor(0xff91ddc7);
        canvas.drawArc(cx-r,cy-r,cx+r,cy+r,-22+31*progress,11,false,arc);
    }
}
