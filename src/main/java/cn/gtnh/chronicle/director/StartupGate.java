package cn.gtnh.chronicle.director;

import java.io.IOException;

/** Wall-clock gate for an asynchronously opened ReplayMod session; no sleeps, packet jumps or nested ticks. */
final class StartupGate {
    static final long TIMEOUT_NS = 120_000_000_000L;
    enum ScreenKind { CLEAR, OWNED_INPUT, LOADING, OTHER }
    static final class Failure extends IOException {
        final String code, diagnostic;
        Failure(String code,String message,String diagnostic){super(message);this.code=code;this.diagnostic=diagnostic;}
    }
    private long since, stableTick;
    private Object stableWorld, stableCamera;
    private boolean opened, started;
    String phase="world";

    void opened(long now) { if(opened)throw new IllegalStateException("Already opened");opened=true;since=now; }
    boolean ready(long now,long clientTick,Object world,Object camera,boolean positionPacket,
                  boolean deferred,ScreenKind screen,String diagnostic) throws IOException {
        if(!opened || started)throw new IllegalStateException("Invalid startup transition");
        boolean safeScreen=screen==ScreenKind.CLEAR||screen==ScreenKind.OWNED_INPUT;
        if(!safeScreen)phase="screen";
        else if(world==null||camera==null||!positionPacket)phase="world";
        else if(deferred)phase="packets";
        else phase="settling";
        if(now-since>=TIMEOUT_NS) {
            if("screen".equals(phase))throw new Failure("startup_screen_wait",
                    "回放仍有等待关闭的加载/交互界面，未开始渲染。请先手动打开该录像核对。",diagnostic);
            if("packets".equals(phase))throw new Failure("startup_packets_wait",
                    "回放世界仍有未完成加载的网络包，未进入渲染。",diagnostic);
            if("settling".equals(phase))throw new Failure("startup_tick_wait",
                    "回放世界已出现，但等待游戏完成正常更新超时。",diagnostic);
            throw new Failure("world_not_loaded",
                    "回放在可用启动时间内没有载入完整世界和玩家。请先手动确认该回放能打开。",diagnostic);
        }
        if(!"settling".equals(phase)){stableWorld=null;stableCamera=null;return false;}
        // Wait until an additional normal client tick (not just another render frame) after
        // world, position packet, camera and compatible screen are all present. The fork can
        // requeue packets after world assignment on a subsequent tick.
        if(stableWorld!=world||stableCamera!=camera){stableWorld=world;stableCamera=camera;stableTick=clientTick;return false;}
        if(clientTick==stableTick)return false;
        started=true;phase="ready";return true;
    }
    boolean started(){return started;}
    static ScreenKind screen(Object actual,Object input,boolean loading){
        if(actual==null)return ScreenKind.CLEAR;
        if(actual==input)return ScreenKind.OWNED_INPUT;
        return loading?ScreenKind.LOADING:ScreenKind.OTHER;
    }
    static void checkPreroll(int dispatched,int firstSource)throws IOException{
        // VideoRenderer.renderVideo pre-rolls from (first - 1000 + 50)ms for shots starting after 1s.
        // Seeking behind the initial login frame would reset the world and reproduce the broken sync login.
        int firstDispatch=firstSource>1000?firstSource-950:firstSource;
        if(dispatched>firstDispatch)throw new IOException("早于回放世界就绪时间，请将镜头起点设在 "+(dispatched/1000+2)+" 秒或之后。");
    }
}
