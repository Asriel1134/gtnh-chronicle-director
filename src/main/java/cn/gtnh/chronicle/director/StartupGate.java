package cn.gtnh.chronicle.director;

import java.io.IOException;

/** Wall-clock gate for an asynchronously opened ReplayMod session; no sleeps, packet jumps or nested ticks. */
final class StartupGate {
    static final long TIMEOUT_NS = 120_000_000_000L;
    private long since;
    private boolean opened, started;
    void opened(long now) { if(opened)throw new IllegalStateException("Already opened");opened=true;since=now; }
    boolean ready(long now,boolean world,boolean camera,boolean loadingScreen) throws IOException {
        if(!opened || started)throw new IllegalStateException("Invalid startup transition");
        if(world && camera && !loadingScreen){started=true;return true;}
        if(now-since>=TIMEOUT_NS)throw new IOException("Replay did not load a world/player in the startup window");
        return false;
    }
    boolean started(){return started;}
    static void checkPreroll(int dispatched,int firstSource)throws IOException{
        // VideoRenderer.renderVideo pre-rolls from (first - 1000 + 50)ms for shots starting after 1s.
        // Seeking behind the initial login frame would reset the world and reproduce the broken sync login.
        int firstDispatch=firstSource>1000?firstSource-950:firstSource;
        if(dispatched>firstDispatch)throw new IOException("早于回放世界就绪时间，请将镜头起点设在 "+(dispatched/1000+2)+" 秒或之后。");
    }
}
