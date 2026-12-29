package cn.gtnh.chronicle.director;

import java.io.*;
import java.lang.reflect.*;
import java.net.URL;
import java.nio.file.*;
import java.util.*;

/**
 * An isolated software mix of the SoundPoolEntry actually selected by Minecraft.
 * We never point the game's OpenAL context at a different device. While ReplayMod
 * has its ordinary SFX categories muted, capture reads the original category gains.
 * Source events are accepted only in the actual frame update, not warmup, renderer
 * UI or endReplay. The renderer's own clock drives everything (never wall-clock).
 */
final class GameSoundCapture implements AudioBridge.Sink {
    interface Clock { double sourceAt(long outputMs)throws Exception; }
    private static Class<?> c(String name)throws Exception{return Class.forName(name,false,GameSoundCapture.class.getClassLoader());}
    private static Method method(Class<?> t,String mcp,String srg,Class<?>...args)throws Exception{
        for(String s:new String[]{srg,mcp})try{return t.getMethod(s,args);}catch(NoSuchMethodException ignored){}
        throw new NoSuchMethodException(t.getName()+"."+mcp);
    }
    private static Field f(Class<?> t,String... names)throws Exception{for(String n:names)try{return t.getField(n);}catch(NoSuchFieldException ignored){}throw new NoSuchFieldException(t.getName());}
    private static Field priv(Class<?> t,String... names)throws Exception{for(String n:names)try{Field f=t.getDeclaredField(n);f.setAccessible(true);return f;}catch(NoSuchFieldException ignored){}throw new NoSuchFieldException(t.getName());}
    static IOException fail(String text,Throwable cause){return new IOException("game_audio: "+text,cause);}
    private static final String AUDIO="net.minecraft.client.audio.";
    private final Path wav,ffmpeg;private final OfflineSoundMix mix;
    private final Set<Sample> frameSamples=Collections.newSetFromMap(new IdentityHashMap<Sample,Boolean>());
    private final ArrayList<Change> pending=new ArrayList<Change>();
    private static final class Change {final double at;final Runnable op;Change(double at,Runnable op){this.at=at;this.op=op;}}
    private int packetTime=-1,gameTickSeq,packetStarts,tickStarts,boundaryStarts;private double tickTime=Double.NaN;
    private double intervalStart, intervalEnd,clearFloor,maxEventTime;
    private double[] listener;
    private final Thread owner=Thread.currentThread();private final Object renderer,handler,mc;
    private final Method getTimer;private final Field elapsedTicks, partial;private final Clock clock;
    private final int expected,fps;private int soundTicks,frames, observed, filtered,moving,starts,decodes,stops,repeats,muted;
    private final Class<?> tickable, categoryClass;private final Map<Object,Float> levels;private final float master;
    private final Method vol,pitch,x,y,z,repeat,delay,attenuation,attenuationType,entryVol,entryPitch,location,key,stream,resourceUrl,tick,done;
    private final Method getCamera,getDone,playAgain; private final Object manager;
    private final Field cx,cy,cz,yaw,pit,roll,infoField;private final Object capturer,original,proxy;
    private final IdentityHashMap<Object,Voice> voices=new IdentityHashMap<Object,Voice>();
    private final LinkedHashMap<Object,Sample> cache=new LinkedHashMap<Object,Sample>(32,.75f,true);
    private long cacheBytes, maxResidentBytes;private boolean inside,installed,closed;
    private volatile Throwable failure;
    private static final class Sample{final OfflineSoundMix.Pcm pcm;final long bytes;Sample(short[] data){pcm=new OfflineSoundMix.Pcm(data);bytes=data.length*2L;}}
    private static final class Voice{final Object sound,entry,cat;final boolean ticking;final int delay;int remaining;boolean waiting;int bornTick;double lastAt,samplePhase,phaseStamp,lastPitch=1;Sample sample;Voice(Object s,Object e,Object c,boolean t,int d){sound=s;entry=e;cat=c;ticking=t;delay=d;}}
    static void requireReady(Object mc,Map<Object,Float> gains)throws IOException{
        try{
            if(!Integer.valueOf(1).equals(c("com.replaymod.replay.FullReplaySender").getMethod("chronicleDirectorPacketBridge").invoke(null)))throw new IOException("回放包时间戳接口不匹配");
            Class<?> manager=c(AUDIO+"SoundManager");
            if(!Integer.valueOf(1).equals(manager.getMethod("chronicleDirectorSoundBridge").invoke(null)))throw new IOException("声音引擎的方块/实体音效接口不匹配");
            Object handler=method(mc.getClass(),"getSoundHandler","func_147118_V").invoke(mc);
            Object sm=priv(c(AUDIO+"SoundHandler"),"sndManager","field_147694_f").get(handler);
            if(!priv(manager,"loaded","field_148617_f").getBoolean(sm))throw new IOException("客户端声音引擎没有就绪");
            Object master=c(AUDIO+"SoundCategory").getField("MASTER").get(null);
            if(!(gains.get(master)>0))throw new IOException("游戏主音量为零");
        }catch(Exception|LinkageError e){throw fail("游戏音效接口未就绪："+e.getMessage()+"。请核对模组、启用游戏声音，或选择无声导出。",e);}
    }
    GameSoundCapture(Path wav,Path ffmpeg,Object renderer,Object handler,Object mc,Map<Object,Float> levels,
                     int expected,int fps,Clock clock)throws Exception{
        this.mc=mc;getTimer=mc.getClass().getMethod("getTimer");Class<?> timerType=getTimer.getReturnType();
        elapsedTicks=f(timerType,"elapsedTicks","field_74280_b");partial=f(timerType,"renderPartialTicks","field_74281_c");
        this.wav=wav;this.ffmpeg=ffmpeg;this.renderer=renderer;this.handler=handler;this.levels=levels;this.expected=expected;this.fps=fps;this.clock=clock;
        Class<?> manager=c(AUDIO+"SoundManager"), sound=c(AUDIO+"ISound"),entry=c(AUDIO+"SoundPoolEntry"),resource=c("net.minecraft.util.ResourceLocation");
        if(!Integer.valueOf(1).equals(manager.getMethod("chronicleDirectorSoundBridge").invoke(null)))throw fail("游戏音效接口不匹配；请检查导演台版本",null);
        Object sounds=method(mc.getClass(),"getSoundHandler","func_147118_V").invoke(mc);
        Object sm=priv(c(AUDIO+"SoundHandler"),"sndManager","field_147694_f").get(sounds);
        this.manager=sm;playAgain=method(manager,"playSound","func_148611_c",sound);
        if(!priv(manager,"loaded","field_148617_f").getBoolean(sm))throw fail("客户端声音引擎没有就绪，请启用游戏声音后重试",null);
        if(!Integer.valueOf(1).equals(c("com.replaymod.replay.FullReplaySender").getMethod("chronicleDirectorPacketBridge").invoke(null)))throw fail("回放包时间戳接口未接入",null);
        this.categoryClass=c(AUDIO+"SoundCategory");Object masterCat=categoryClass.getField("MASTER").get(null);
        this.master=levels.containsKey(masterCat)?levels.get(masterCat):0;
        if(!(master>0))throw fail("游戏主音量为零，请先解除静音或选择无声导出",null);
        tickable=c(AUDIO+"ITickableSound");
        vol=method(sound,"getVolume","func_147653_e");pitch=method(sound,"getPitch","func_147655_f");
        x=method(sound,"getXPosF","func_147649_g");y=method(sound,"getYPosF","func_147654_h");z=method(sound,"getZPosF","func_147651_i");
        repeat=method(sound,"canRepeat","func_147657_c");delay=method(sound,"getRepeatDelay","func_147652_d");
        attenuation=method(sound,"getAttenuationType","func_147656_j");attenuationType=method(attenuation.getReturnType(),"getTypeInt","func_148586_a");
        entryVol=method(entry,"getVolume","func_148649_c");entryPitch=method(entry,"getPitch","func_148650_b");
        location=method(entry,"getSoundPoolEntryLocation","func_148652_a");key=method(sound,"getPositionedSoundLocation","func_147650_b");stream=method(entry,"isStreamingSound","func_148648_d");
        Method u=null;for(String n:new String[]{"func_148612_a","getURLForSoundResource"})try{u=manager.getDeclaredMethod(n,resource);break;}catch(NoSuchMethodException ignored){}
        if(u==null)throw fail("客户端缺少原生声音资源解析接口",null);resourceUrl=u;u.setAccessible(true);
        tick=method(tickable,"update","func_73660_a");done=method(tickable,"isDonePlaying","func_147667_k");
        Class<?> r=renderer.getClass();getDone=r.getMethod("getFramesDone");getCamera=handler.getClass().getMethod("getCameraEntity");
        Class<?> cam=c("com.replaymod.replay.camera.CameraEntity");cx=f(cam,"posX","field_70165_t");cy=f(cam,"posY","field_70163_u");cz=f(cam,"posZ","field_70161_v");
        yaw=f(cam,"rotationYaw","field_70177_z");pit=f(cam,"rotationPitch","field_70125_A");roll=f(cam,"roll");
        Object pipeline=priv(r,"renderingPipeline").get(renderer);capturer=priv(pipeline.getClass(),"capturer").get(pipeline);
        Class<?> base=c("com.replaymod.render.capturer.OpenGlFrameCapturer"), api=c("com.replaymod.render.capturer.RenderInfo");
        if(!base.isInstance(capturer))throw fail("该捕获模式未通过声音时钟核验",null);
        infoField=priv(base,"renderInfo");original=infoField.get(capturer);if(original!=renderer)throw fail("帧时钟已被其他扩展接管",null);
        proxy=Proxy.newProxyInstance(api.getClassLoader(),new Class<?>[]{api},(p,m,a)->{
            if(!m.getName().equals("updateForNextFrame"))return invokeOriginal(m,a);
            if(Thread.currentThread()!=owner)throw new IllegalStateException("Audio frame thread changed");
            int before=((Number)getDone.invoke(renderer)).intValue();boolean ok=before==frames&&before<expected;
            if(!ok)fault(new IOException("帧时钟不连续"));
            Object result;pending.clear();frameSamples.clear();clearFloor=0;maxEventTime=0;for(Voice v:voices.values()){v.lastAt=0;if(v.sample!=null)frameSamples.add(v.sample);}gameTickSeq=0;packetTime=-1;tickTime=Double.NaN;
            if(ok&&failure==null)try{
                intervalStart=sourceFrame(Math.max(0,before-1));intervalEnd=sourceFrame(before);
            }catch(Exception e){fault(e);}
            inside=ok&&failure==null;
            try{result=invokeOriginal(m,a);}finally{inside=false;}
            if(ok&&failure==null)try{
                if(((Number)getDone.invoke(renderer)).intValue()!=before+1)throw new IOException("帧更新未提交");
                if(before==0){for(Change edit:pending)edit.op.run();}
                else renderPending(before-1);
                pending.clear();listener=pose();frames++;
            }catch(Exception|LinkageError e){fault(e);}
            if(failure!=null)try{renderer.getClass().getMethod("cancel").invoke(renderer);}catch(ReflectiveOperationException ignored){}
            return result;
        });
        // Last operation of construction: a failed ABI check must never leave a WAV or active hook.
        mix=new OfflineSoundMix(wav,fps);
    }
    private Object invokeOriginal(Method m,Object[] a)throws Throwable{try{return m.invoke(original,a);}catch(InvocationTargetException e){throw e.getCause();}}
    void install()throws Exception{
        try{infoField.set(capturer,proxy);if(infoField.get(capturer)!=proxy)throw fail("无法接入视频帧时钟",null);AudioBridge.attach(this);installed=true;}
        catch(Exception e){try{close(false);}catch(Exception cleanup){e.addSuppressed(cleanup);}throw e;}
    }
    static boolean allowedCategory(String raw){String s=raw.toUpperCase(Locale.ROOT);
        return s.equals("WEATHER")||s.equals("BLOCKS")||s.equals("BLOCK")||s.equals("MOBS")||s.equals("ANIMALS")||s.equals("HOSTILE")||s.equals("NEUTRAL")||s.equals("PLAYERS")||s.equals("PLAYER")||s.equals("AMBIENT");}
    static boolean deniedResource(String id){String s=id.toLowerCase(Locale.ROOT);return s.contains("music")||s.contains("record")||s.contains("jukebox")||s.contains("soundtrack")||s.contains("bgm")||s.contains("musicdisc")||s.contains("voicechat")||s.contains("/disc/")||s.contains(".disc.")||s.contains("/song")||s.contains(":song")||s.contains(".song");}
    private boolean accept(){return inside&&failure==null;}
    public void packet(int at){if(accept()&&Thread.currentThread()==owner)packetTime=at;}
    public void clientTick()throws Exception{
        if(!accept()||Thread.currentThread()!=owner)return;
        packetTime=-1;Object timer=getTimer.invoke(mc);int n=elapsedTicks.getInt(timer);double phase=partial.getFloat(timer);
        gameTickSeq++;
        if(n>0 && gameTickSeq<=n && phase>=0&&phase<1.00001)
            tickTime=intervalEnd-50*(n-gameTickSeq+phase);
    }
    private double stamp(){return packetTime>=0?packetTime:Double.isFinite(tickTime)?tickTime:intervalEnd;}
    private void change(Voice owner,Runnable op){
        if(pending.size()>=32768)throw new IllegalStateException("单帧音效变化过多，未截断混音");
        double stamp=stamp();
        double f=intervalEnd>intervalStart?Math.max(0,Math.min(1,(stamp-intervalStart)/(intervalEnd-intervalStart))):1;
        if(owner==null){f=Math.max(f,maxEventTime);clearFloor=f;} // reset cannot resurrect older pending voices
        else{f=Math.max(clearFloor,Math.max(f,owner.lastAt));owner.lastAt=f;}
        maxEventTime=Math.max(maxEventTime,f);pending.add(new Change(f,op));
    }
    public void play(Object sound,Object entry,Object cat)throws Exception{
        if(!accept())return;if(Thread.currentThread()!=owner){fault(new IOException("音效不在游戏帧线程"));return;}
        observed++;String category=((Enum<?>)cat).name();if(!allowedCategory(category)||Boolean.TRUE.equals(stream.invoke(entry))){filtered++;return;}
        if(!levels.containsKey(cat)||levels.get(cat)<=0){muted++;return;}
        Object loc=location.invoke(entry);if(deniedResource(String.valueOf(key.invoke(sound)))||deniedResource(String.valueOf(loc))){filtered++;return;}
        if(voices.size()>=256&&!voices.containsKey(sound))throw new IOException("同时活动音效超过 256 个，未截断混音");
        Voice v=new Voice(sound,entry,cat,tickable.isInstance(sound),Boolean.TRUE.equals(repeat.invoke(sound))?((Number)delay.invoke(sound)).intValue():-1);
        Voice prev=voices.put(sound,v);if(prev!=null)change(prev,()->mix.stop(prev));
        start(v);starts++;if(v.ticking)moving++;
        if(packetTime>=0)packetStarts++;else if(Double.isFinite(tickTime))tickStarts++;else boundaryStarts++;
    }
    private void start(Voice v)throws Exception{
        Object loc=location.invoke(v.entry);Sample s=cache.get(loc);
        if(s==null){URL u=(URL)resourceUrl.invoke(null,loc);
            if(!"mcsounddomain".equals(u.getProtocol()))throw new IOException("声音资源不来自客户端已加载资源包");
            s=new Sample(AudioDecode.decode(ffmpeg,u.openStream()));cache.put(loc,s);cacheBytes+=s.bytes;decodes++;
            while(cacheBytes>48L*1024*1024&&cache.size()>1){Iterator<Sample> i=cache.values().iterator();cacheBytes-=i.next().bytes;i.remove();}
        }
        Set<Sample> live=Collections.newSetFromMap(new IdentityHashMap<Sample,Boolean>());
        live.addAll(cache.values());live.addAll(frameSamples);live.add(s);for(Voice active:voices.values())if(active!=v&&active.sample!=null)live.add(active.sample);
        long bytes=0;for(Sample a:live)bytes+=a.bytes;if(bytes>96L*1024*1024)throw new IOException("活动音效与缓存超过 96 MiB，未截断混音");
        maxResidentBytes=Math.max(maxResidentBytes,bytes);
        frameSamples.add(s);v.sample=s;v.bornTick=soundTicks;v.phaseStamp=stamp();v.waiting=false;final Sample selected=s;change(v,()->mix.play(v,selected.pcm,v.delay==0));update(v);
    }
    private static double num(Method m,Object o)throws Exception{return ((Number)m.invoke(o)).doubleValue();}
    private void update(Voice v)throws Exception{Object s=v.sound,e=v.entry;double raw=num(vol,s);
        double g=Math.max(0,Math.min(1,raw*num(entryVol,e)*levels.get(v.cat)))*master;
        double p=Math.max(.5,Math.min(2,num(pitch,s)*num(entryPitch,e)));v.lastPitch=p;boolean positional=((Number)attenuationType.invoke(attenuation.invoke(s))).intValue()!=0;
        double sx=num(x,s),sy=num(y,s),sz=num(z,s),radius=16*Math.max(1,raw);
        change(v,()->mix.voice(v,g,p,sx,sy,sz,radius,positional));
    }
    public void stop(Object sound){if(!accept()||Thread.currentThread()!=owner)return;Voice v=voices.remove(sound);if(v!=null){change(v,()->mix.stop(v));stops++;}}
    public void clear(){if(!accept()||Thread.currentThread()!=owner)return;voices.clear();change(null,()->mix.clear());}
    public boolean playing(Object sound){if(!accept()||Thread.currentThread()!=owner)return false;Voice v=voices.get(sound);return v!=null&&!v.waiting;}
    public void tick()throws Exception{if(!accept()||Thread.currentThread()!=owner)return;soundTicks++;
        for(Voice v:new ArrayList<Voice>(voices.values())){
            if(voices.get(v.sound)!=v)continue;
            if(v.waiting){if(--v.remaining<=0){
                // Let the game apply other mods' Forge replacement and its weighted choice again.
                // A delayed repeat is a new playSound(), not a replay of the same OGG.
                voices.remove(v.sound);playAgain.invoke(manager,v.sound);repeats++;
            }continue;}
            if(v.delay>0){ // Native SoundManager retains finished sources at least 20 simulation ticks.
                double now=stamp();v.samplePhase+=Math.max(0,now-v.phaseStamp)*48*v.lastPitch;v.phaseStamp=Math.max(v.phaseStamp,now);
                if(soundTicks-v.bornTick>=20&&v.samplePhase>=v.sample.bytes/4.0){v.waiting=true;v.remaining=v.delay;continue;}
            }
            if(v.ticking){tick.invoke(v.sound);if(Boolean.TRUE.equals(done.invoke(v.sound))){stop(v.sound);continue;}if(voices.get(v.sound)==v)update(v);}
        }
    }
    public void fault(Throwable t){if(failure==null)failure=t;}
    Throwable failure(){return failure;}
    private double[] pose()throws Exception{
        Object cam=getCamera.invoke(handler);if(cam==null)throw new IOException("回放相机丢失");
        double Y=Math.toRadians(yaw.getFloat(cam)),P=Math.toRadians(pit.getFloat(cam)),R=Math.toRadians(roll.getFloat(cam));
        double rx=-Math.cos(Y)*Math.cos(R)-Math.sin(Y)*Math.sin(P)*Math.sin(R),
               ry=Math.cos(P)*Math.sin(R),rz=-Math.sin(Y)*Math.cos(R)+Math.cos(Y)*Math.sin(P)*Math.sin(R);
        // Native 1.7 CameraEntity position is already the viewer coordinate (same xyz as SoundManager listener).
        return new double[]{cx.getDouble(cam),cy.getDouble(cam),cz.getDouble(cam),rx,ry,rz};
    }
    private void renderPending(int frame)throws Exception{
        mix.beginFrame(frame,intervalStart,intervalEnd,listener[0],listener[1],listener[2],listener[3],listener[4],listener[5]);
        // Stable sort: packet dispatch for the whole interval precedes some game ticks in native rendering.
        // Distinct sounds must not be artificially stacked at the frame boundary.
        Collections.sort(pending,(a,b)->Double.compare(a.at,b.at));
        for(Change edit:pending){mix.advanceTo(edit.at);edit.op.run();}
        mix.endFrame();
        Iterator<Voice> it=voices.values().iterator();while(it.hasNext()){Voice v=it.next();if(v.waiting||mix.playing(v))continue;if(v.delay<=0)it.remove();}
    }
    private double sourceFrame(int n)throws Exception{
        final long tick=(long)n*1000/fps,rem=(long)n*1000%fps;double a=clock.sourceAt(tick);
        if(rem==0)return a;
        // n/fps cannot exceed the integral native timeline end; ceil is also valid.
        return a+(clock.sourceAt(tick+1)-a)*rem/fps;
    }
    Map<String,Object> evidence(){Map<String,Object> m=new LinkedHashMap<String,Object>();
        m.put("backend","minecraft-selected-sfx");m.put("frames",frames);m.put("sampleFrames",mix.sampleFrames());m.put("selectedEvents",observed);m.put("started",starts);
        m.put("packetTimedStarts",packetStarts);m.put("tickTimedStarts",tickStarts);m.put("boundaryTimedStarts",boundaryStarts);
        m.put("excluded",filtered);m.put("muted",muted);m.put("decodedAssets",decodes);m.put("tickableStarts",moving);m.put("stopped",stops);m.put("delayedRepeats",repeats);
        m.put("peakResidentPcmBytes",maxResidentBytes);m.put("clippedSamples",mix.clippedSamples());m.put("peak",mix.peakSample());return m;}
    void close(boolean complete)throws Exception{
        if(closed)return;closed=true;inside=false;AudioBridge.detach(this);Exception ex=null;
        try{Object now=infoField.get(capturer);if(now==proxy)infoField.set(capturer,original);else if(installed)throw fail("视频帧时钟归属发生变化",null);}
        catch(Exception e){ex=e;}
        if(complete&&failure==null&&frames==expected)try{
            // After the last native image there is no subsequent packet dispatch; carry only
            // already-active voices across its exposure, never invent the next visual frame.
            pending.clear();intervalStart=sourceFrame(frames-1);intervalEnd=sourceFrame(frames);renderPending(frames-1);
        }catch(Exception e){if(ex==null)ex=e;else ex.addSuppressed(e);}
        try{mix.close();}catch(Exception e){if(ex==null)ex=e;else ex.addSuppressed(e);}
        voices.clear();pending.clear();cache.clear();frameSamples.clear();
        if(complete&&(failure!=null||frames!=expected||mix.sampleFrames()!=(long)frames*48000/fps)){
            Exception e=fail("未获得完整的游戏音效帧或无法读取本地声音资源，未发布。"+(failure==null?"":String.valueOf(failure.getMessage())),failure);
            if(ex==null)ex=e;else ex.addSuppressed(e);
        }
        if(!complete||ex!=null)try{Files.deleteIfExists(wav);}catch(IOException e){if(ex!=null)ex.addSuppressed(e);else ex=e;}
        if(ex!=null)throw ex;
    }
}
