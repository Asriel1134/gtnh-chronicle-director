package cn.gtnh.chronicle.director;

/** Tiny no-op outside an explicitly opted-in owned render. Do not link MC in ASM. */
public final class AudioBridge {
    interface Sink {
        void play(Object sound,Object entry,Object category) throws Exception;
        void stop(Object sound); void clear(); void tick() throws Exception; boolean playing(Object sound);
        void fault(Throwable t);void packet(int ms);void clientTick()throws Exception;
    }
    private static volatile Sink target;
    private AudioBridge(){}
    static synchronized void attach(Sink sink){if(target!=null)throw new IllegalStateException("Audio job already running");target=sink;}
    static synchronized void detach(Sink sink){if(target==sink)target=null;}
    public static void selected(Object sound,Object entry,Object cat){Sink s=target;if(s!=null)try{s.play(sound,entry,cat);}catch(Exception|LinkageError e){s.fault(e);}}
    public static void stop(Object sound){Sink s=target;if(s!=null)try{s.stop(sound);}catch(RuntimeException e){s.fault(e);}}
    public static void clear(){Sink s=target;if(s!=null)try{s.clear();}catch(RuntimeException e){s.fault(e);}}
    public static void tick(){Sink s=target;if(s!=null)try{s.tick();}catch(Exception|LinkageError e){s.fault(e);}}
    public static void packetStart(int ms){Sink s=target;if(s!=null)s.packet(ms);}
    public static void packetEnd(){Sink s=target;if(s!=null)s.packet(-1);}
    public static void clientTick(){Sink s=target;if(s!=null)try{s.clientTick();}catch(Exception|LinkageError e){s.fault(e);}}
    public static boolean playing(boolean nativeResult,Object sound){Sink s=target;try{return nativeResult||(s!=null&&s.playing(sound));}catch(RuntimeException e){s.fault(e);return nativeResult;}}
}
