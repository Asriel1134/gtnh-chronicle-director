package cn.gtnh.chronicle.director;

import java.io.IOException;

/** A bounded, monotonic lead-in to ReplayMod's unchanged native first-frame preroll. */
final class WarmupGate {
    static final long SEEK_LIMIT_NS=180_000_000_000L, MESH_LIMIT_NS=20_000_000_000L;
    private static final long STABLE_NS=750_000_000L, FALLBACK_NS=3_000_000_000L;
    static final int STEP_MS=20000;
    final int target;
    private int cursor;
    private final long began;
    private long meshBegan, quietSince;
    private boolean hasPose, quiet, finished;
    private String warning="";
    WarmupGate(int primed,int firstSource,long now)throws IOException{
        StartupGate.checkPreroll(primed,firstSource);
        // V2.0 VideoRenderer starts its normal preroll at firstSource-1000 and sends
        // the first packet batch at firstSource-950. Never advance past that point.
        target=Math.max(primed,firstSource>1000?firstSource-1000:firstSource);
        cursor=primed;began=now;
    }
    boolean reached(){return cursor==target;}
    int next(){return (int)Math.min((long)target,(long)cursor+STEP_MS);}
    void advanced(int actual)throws IOException{
        if(reached()||actual!=next())throw new IOException("Native preseek did not reach its requested replay time");
        cursor=actual;
    }
    void checkDeadline(long now)throws StartupGate.Failure{
        if(now-began>=SEEK_LIMIT_NS)throw new StartupGate.Failure("warmup_seek_timeout",
                "回放预热等待超时，未开始导出。请确认未打开暂停菜单，并检查镜头起点。","phase=warmup_deadline cursorMs="+cursor+" targetMs="+target);
    }
    void posed(long now){
        if(!reached())throw new IllegalStateException("Pose before the preroll target");
        hasPose=true;quiet=false;meshBegan=now;
    }
    void resetPose(){hasPose=false;quiet=false;}
    boolean hasPose(){return hasPose;}
    boolean meshReady(long now,boolean known,int visible,boolean idle){
        if(!hasPose||finished)throw new IllegalStateException("Unexpected mesh readiness check");
        if(known&&idle&&visible>0){
            if(!quiet){quiet=true;quietSince=now;}
            if(now-quietSince>=STABLE_NS){finished=true;return true;}
        }else quiet=false;
        if(!known&&now-meshBegan>=FALLBACK_NS){warning="terrain_probe_unavailable";finished=true;return true;}
        if(now-meshBegan>=MESH_LIMIT_NS){
            warning=visible<=0?"terrain_no_visible_geometry":"terrain_build_not_settled";
            finished=true;return true;
        }
        return false;
    }
    String warning(){return warning;}
}
