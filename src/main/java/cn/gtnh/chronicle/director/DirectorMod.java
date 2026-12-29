package cn.gtnh.chronicle.director;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.relauncher.Side;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Mod(modid="chronicle_director",name="GTNH Chronicle Director",version="1.1.0",acceptedMinecraftVersions="[1.7.10]",acceptableRemoteVersions="*")
public final class DirectorMod {
    private static final String PIN="00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09";
    private ScheduledExecutorService disk,pulse;
    private volatile DirectorQueue q;private volatile DirectorQueue.Ticket ready;
    private final AtomicBoolean active=new AtomicBoolean();
    private volatile boolean mainMenu,compatible;
    private volatile String error="启动中",activity="boot";
    private volatile int frames,total; private volatile boolean cancelActive; private long progressAt;
    private long clientTick; // client-thread serial for the native startup barrier
    private volatile String startupPhase="world";
    private long heartbeat;private volatile boolean failedInit;
    private Object mc;private Field world,screen;
    // Game-thread-owned; clear before renderVideo drives nested ticks.
    private final FrameDriver frameDriver=new FrameDriver();

    @Mod.EventHandler public void init(FMLInitializationEvent e){
        if(e.getSide()!=Side.CLIENT)return;
        try{
            Class<?> type=Class.forName("net.minecraft.client.Minecraft");mc=method(type,"func_71410_x","getMinecraft").invoke(null);
            world=field(type,"field_71441_e","theWorld");screen=field(type,"field_71462_r","currentScreen");
            final File base=(File)field(type,"field_71412_D","mcDataDir").get(mc);
            final ModContainer replay=Loader.instance().getIndexedModList().get("replaymod");
            final File jar=replay==null?null:replay.getSource();
            disk=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"Chronicle Director disk");t.setDaemon(true);return t;});
            pulse=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"Chronicle Director pulse");t.setDaemon(true);return t;});
            pulse.scheduleWithFixedDelay(()->{try{if(q!=null&&!failedInit)report(true);}catch(IOException ignored){}},3,5,TimeUnit.SECONDS);
            disk.execute(()->{
                try{
                    q=new DirectorQueue(base.toPath());
                    compatible=jar!=null&&jar.isFile()&&PIN.equals(hash(jar.toPath()));
                    error=compatible?"":"未载入受支持的 Strawxg ReplayMod V2.0 正式包；不会启动任何作业。";
                    activity=compatible?"idle":"unavailable";report(true);
                }catch(Exception ex){failedInit=true;System.err.println("[Chronicle Director] Startup refused: "+ex.getClass().getSimpleName());}
            });
            disk.scheduleWithFixedDelay(()->{try{poll();}catch(Exception e1){System.err.println("[Chronicle Director] Queue I/O: "+e1.getClass().getSimpleName());}},1,1,TimeUnit.SECONDS);
            FMLCommonHandler.instance().bus().register(this);
        }catch(Exception|LinkageError ex){failedInit=true;System.err.println("[Chronicle Director] Client ABI unavailable; director disabled ("+ex.getClass().getSimpleName()+")");}
    }
    private void poll()throws IOException{
        DirectorQueue queue=q;if(queue==null||failedInit)return;report(false);
        if(!compatible)return;
        if(active.get()){
            DirectorQueue.Ticket t=ready;
            if(t!=null&&("rendering".equals(activity)||"opening".equals(activity))){
                cancelActive=queue.cancelled(t.spec.id);long now=System.currentTimeMillis();
                if("opening".equals(activity)&&now-progressAt>=1500){
                    String msg=cancelActive?"已请求取消。":"foreground".equals(startupPhase)?"游戏窗口有交互界面且未在前台，请切回游戏；如有暂停菜单请手动继续。":
                            "manual_pause".equals(startupPhase)?"游戏处于暂停菜单，请手动返回回放，不会自动关闭菜单。":
                            "seek".equals(startupPhase)?"已载入回放，正在分段推进至镜头前的场景。":
                            "warmup".equals(startupPhase)?"正在首帧机位预热区块网格；尚未编码输出。":
                            "screen".equals(startupPhase)?"等待回放加载/交互界面自然退出。":
                            "packets".equals(startupPhase)?"等待回放完成暂存网络包处理。":"settling".equals(startupPhase)?"回放已载入，等待正常游戏更新完成。":"等待回放世界、摄像机与初始位置。";
                    queue.info(t.spec.id,"preparing",msg,Json.obj("durationMs",t.duration,"startup",startupPhase));progressAt=now;
                }else if(total>0&&now-progressAt>=1500){queue.info(t.spec.id,"rendering",cancelActive?"已请求取消；等待游戏渲染循环。":"正在游戏内渲染。",Json.obj("framesDone",frames,"framesTotal",total,"durationMs",t.duration));progressAt=now;}
            }return;
        }
        DirectorQueue.Ticket t=ready;
        if(t!=null){
            if(queue.cancelled(t.spec.id)&&active.compareAndSet(false,true)){
                try{queue.abandon(t,new InterruptedIOException("已取消"));ready=null;}finally{active.set(false);}
            }
            return;
        }
        if(!mainMenu)return;
        activity="checking";try{DirectorQueue.Ticket next=queue.prepareNext();ready=next;activity=next==null?"idle":"ready";error="";}catch(DirectorQueue.MissingMediaTools e){activity="waiting_tools";error=e.getMessage();}catch(IOException e){activity="idle";throw e;}finally{report(false);}
    }
    private synchronized void report(boolean force)throws IOException{
        DirectorQueue queue=q;long now=System.currentTimeMillis();if(queue==null||(!force&&now-heartbeat<5000))return;
        String state=!compatible?"unavailable":active.get()?("opening".equals(activity)?"opening":"rendering"):!queue.armed()?"paused":!mainMenu?"waiting_menu":activity;
        DirectorQueue.write(queue.root.resolve("client.json"),Json.obj("schema",1,"version","1.1.0","state",state,"updatedMs",now,"compatible",compatible,"message",error));heartbeat=now;
    }
    private boolean atMenu()throws IllegalAccessException{
        if(world.get(mc)!=null)return false;Object gui=screen.get(mc);if(gui==null)return false;
        for(Class<?> c=gui.getClass();c!=null;c=c.getSuperclass()){
            String s=c.getName();
            if(s.equals("net.minecraft.client.gui.GuiMainMenu"))return true;
            if(s.equals("lumien.custommainmenu.gui.GuiCustom"))try{Object cfg=c.getField("guiConfig").get(gui);return cfg!=null&&"mainmenu".equals(cfg.getClass().getField("name").get(cfg));}catch(ReflectiveOperationException ex){return false;}
        }return false;
    }
    @SubscribeEvent public void tick(TickEvent.ClientTickEvent e){
        if(e.phase==TickEvent.Phase.START){AudioBridge.clientTick();return;}
        if(e.phase!=TickEvent.Phase.END||failedInit)return;
        clientTick++;
        if(active.get()){ReplayAdapter.poll();return;}
        try{mainMenu=atMenu();}catch(IllegalAccessException ex){mainMenu=false;return;}
        DirectorQueue queue=q;DirectorQueue.Ticket t=ready;
        if(queue==null||!compatible||!mainMenu||t==null||!active.compareAndSet(false,true))return;
        boolean handedOff=false;
        try{
            if(!queue.start(t)){if(queue.cancelled(t.spec.id)||!Files.exists(queue.running.resolve(t.spec.id+".json"),LinkOption.NOFOLLOW_LINKS))ready=null;return;}
            // Repeat after the ready handshake. Only the render thread can ever call the replay adapter.
            if(!atMenu())throw new IOException("当前不是空闲主菜单，未打开回放");
            frames=0;total=0;cancelActive=false;startupPhase="world";activity="opening";
            final ReplayAdapter.Session session=ReplayAdapter.open(t.copy,t.preset,t.film,t.media,t.spec.width,t.spec.height,t.spec.fps,t.spec.mbps,t.spec.gameAudio?t.wav:null,new ReplayAdapter.Watch(){
                public boolean cancelled(){return cancelActive;}
                public void progress(int done,int size){frames=done;total=size;}
                public void startup(String phase){startupPhase=phase;}
                public void warning(String code){t.warning=code;}
            });
            frameDriver.open(new FrameDriver.Job(){
                public boolean ready()throws Exception{return session.ready(clientTick);}
                public void render()throws Exception{activity="rendering";t.stage="渲染镜头";session.renderReady();}
                public void finish(Exception failure){Exception closed=session.close(failure);t.audioEvidence=session.audioEvidence;DirectorMod.this.finish(queue,t,closed);}
            });
            handedOff=true;
        }catch(Exception ex){
            if(ex instanceof ReflectiveOperationException){compatible=false;error="当前客户端缺少已核验的 ReplayMod 或游戏接口。请核对实例；后续任务仍在排队。";}
            finish(queue,t,ex);handedOff=true;
        }
        catch(LinkageError ex){compatible=false;error="游戏模组依赖不兼容；后续队列已保留，请检查实例并重启。";finish(queue,t,new IOException("回放模组接口不兼容，未发布镜头"));handedOff=true;}
        finally{if(!handedOff)active.set(false);}
    }
    @SubscribeEvent public void frame(TickEvent.RenderTickEvent event) {
        if(event.phase==TickEvent.Phase.END && !failedInit)frameDriver.step();
    }
    private void finish(final DirectorQueue queue,final DirectorQueue.Ticket t,final Exception failure){
        if(failure instanceof StartupGate.Failure){
            StartupGate.Failure startup=(StartupGate.Failure)failure;
            ReplayAdapter.startupLog("failed="+startup.code+" "+startup.diagnostic);
        }else if(failure!=null)ReplayAdapter.startupLog("phase="+activity+" errorType="+failure.getClass().getSimpleName());
        disk.execute(()->{
            try{
                activity="checking_video";if(failure!=null)queue.abandon(t,failure);
                else try{queue.success(t);}catch(Exception fail){queue.abandon(t,fail);}
            }catch(Exception ex){System.err.println("[Chronicle Director] Status update failed: "+ex.getClass().getSimpleName());}
            finally{ready=null;activity="idle";
                if(!ReplayAdapter.healthy() || failure!=null && (failure instanceof ReflectiveOperationException || failure.getCause() instanceof LinkageError)){compatible=false;error="ReplayMod 渲染器未能完整恢复。请重启客户端；后续任务仍保留在队列里。";activity="unavailable";}
                active.set(false);try{report(true);}catch(IOException ignored){}
            }
        });
    }
    private static Field field(Class<?> type,String...names)throws Exception{for(String s:names)try{return type.getField(s);}catch(NoSuchFieldException ignore){}throw new NoSuchFieldException(names[0]);}
    private static Method method(Class<?> type,String...names)throws Exception{for(String s:names)try{return type.getMethod(s);}catch(NoSuchMethodException ignore){}throw new NoSuchMethodException(names[0]);}
    private static String hash(Path p)throws Exception{MessageDigest d=MessageDigest.getInstance("SHA-256");try(InputStream in=Files.newInputStream(p)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;)d.update(b,0,n);}StringBuilder s=new StringBuilder(64);for(byte b:d.digest())s.append(String.format(Locale.ROOT,"%02x",b&255));return s.toString();}
}
