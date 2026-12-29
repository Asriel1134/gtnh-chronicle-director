package cn.gtnh.chronicle.director;
import java.io.*;import java.nio.*;import java.nio.file.*;import java.util.*;
import com.replaymod.render.capturer.*;import com.replaymod.replay.camera.CameraEntity;
import net.minecraft.client.audio.*;import net.minecraft.util.ResourceLocation;

/** Container/fixtures are intentionally synthetic; real production capture/decoder/mixer are not mocked. */
public final class GameSoundCaptureContract {
    public static final class MC {public net.minecraft.util.Timer getTimer(){return timer;}private final net.minecraft.util.Timer timer=new net.minecraft.util.Timer();public SoundHandler func_147118_V(){return new SoundHandler();}}
    public static final class Handler {final CameraEntity camera=new CameraEntity();public CameraEntity getCameraEntity(){return camera;}}
    public static final class Pipeline{private final OpenGlFrameCapturer capturer;Pipeline(RenderInfo i){capturer=new OpenGlFrameCapturer(i);}}
    public static final class Sound implements ITickableSound{
        int ticks,repeatDelay; public void func_73660_a(){ticks++;}public boolean func_147667_k(){return false;}
        public ResourceLocation func_147650_b(){return new ResourceLocation("local:block.machine");}public float func_147653_e(){return 1;}public float func_147655_f(){return 1;}
        public float func_147649_g(){return -1;}public float func_147654_h(){return 0;}public float func_147651_i(){return 0;}
        public boolean func_147657_c(){return true;}public int func_147652_d(){return repeatDelay;}public Att func_147656_j(){return Att.LINEAR;}
    }
    public static final class Renderer implements RenderInfo{
        final Pipeline renderingPipeline=new Pipeline(this);int n;boolean bad,cancelled,packetTest,repeatTest;
        final Sound s=new Sound();final SoundPoolEntry file=new SoundPoolEntry("local:sounds/machine.ogg"),other=new SoundPoolEntry("local:sounds/invalid.ogg");
        public int getFramesDone(){return n;}public void cancel(){cancelled=true;}
        public float updateForNextFrame(){
            if(repeatTest){
                if(n==0){s.repeatDelay=4;AudioBridge.selected(s,file,SoundCategory.BLOCKS);}
                else {AudioBridge.clientTick();AudioBridge.tick();}n++;return 0;
            }
            if(packetTest){
                if(n==1){
                    AudioBridge.packetStart(10);AudioBridge.selected(s,file,SoundCategory.BLOCKS);AudioBridge.packetEnd();
                    AudioBridge.packetStart(40);AudioBridge.stop(s);AudioBridge.packetEnd();
                }n++;return 0;
            }
            if(n==0){
                AudioBridge.selected(s,other,SoundCategory.MUSIC);AudioBridge.selected(s,other,SoundCategory.RECORDS);
                AudioBridge.selected(s,new SoundPoolEntry("local:sounds/music/hidden.ogg"),SoundCategory.AMBIENT);
            }else if(n==1){
                AudioBridge.selected(s,bad?other:file,SoundCategory.BLOCKS);
                if(!bad&&!AudioBridge.playing(false,s))throw new AssertionError("live sound not tracked");
            }else if(n==3||n==4)AudioBridge.tick();
            else if(n==5){AudioBridge.stop(s);if(AudioBridge.playing(false,s))throw new AssertionError();}
            n++;return 0;
        }
    }
    static Map<Object,Float> levels(){Map<Object,Float> m=new HashMap<>();for(SoundCategory c:SoundCategory.values())m.put(c,1f);return m;}
    static double time(long t){if(t<=100)return t;if(t<=150)return 100;return 100+(t-150)*2;}
    static long energy(byte[] data,int frame,int channel){ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);long sum=0;for(int i=0;i<2400;i++)sum+=Math.abs((int)b.getShort(44+(frame*2400+i)*4+channel*2));return sum;}
    public static void main(String[] a)throws Exception{
        Path d=Paths.get(a[0]),ff=Paths.get(a[1]);MC mc=new MC();Handler h=new Handler();Map<Object,Float> l=levels();
        GameSoundCapture.requireReady(mc,l);l.put(SoundCategory.MASTER,0f);try{GameSoundCapture.requireReady(mc,l);throw new AssertionError();}catch(IOException expected){}l.put(SoundCategory.MASTER,1f);
        byte[] first=null;
        for(int run=0;run<4;run++){
            Renderer r=new Renderer();r.bad=run==2;Path out=d.resolve("g"+run+".wav");
            GameSoundCapture cap=new GameSoundCapture(out,ff,r,h,mc,l,7,20,GameSoundCaptureContract::time);cap.install();
            AudioBridge.selected(r.s,r.other,SoundCategory.BLOCKS); // pre-roll before first frame: must not read resource
            int prev=SoundManager.opens;
            for(int i=0;i<(run==3?3:7);i++){r.renderingPipeline.capturer.step();if(r.cancelled)break;}
            if(run==2){assert cap.failure()!=null&&r.cancelled;
                try{cap.close(true);throw new AssertionError("broken asset reported as silent");}catch(IOException expected){}
                assert !Files.exists(out);
            }else if(run==3){cap.close(false);assert !Files.exists(out);}
            else{
                cap.close(true);assert r.s.ticks==2&&SoundManager.opens-prev==1;
                byte[] b=Files.readAllBytes(out);assert b.length==44+7*2400*4;
                assert energy(b,0,0)+energy(b,0,1)==0;
                assert energy(b,1,1)>80000 && energy(b,1,1)>energy(b,1,0)*3 : "right spatial mix or decode missing";
                assert energy(b,2,0)+energy(b,2,1)==0:"freeze advanced/played sound";
                assert energy(b,3,1)>80000:"resume after freeze missing";
                assert energy(b,5,0)+energy(b,5,1)==0:"stopped loop leaked";
                assert ((Number)cap.evidence().get("excluded")).intValue()==3;
                if(run==0)first=b;else assert Arrays.equals(first,b):"jobs were not deterministic";
            }
            assert r.renderingPipeline.capturer.access()==r;
            AudioBridge.selected(r.s,r.other,SoundCategory.BLOCKS);
            assert !AudioBridge.playing(false,r.s);
        }
        { // Both turns happen in ONE native frame update. The short voice must remain audible for the correct interior samples.
            Renderer r=new Renderer();r.packetTest=true;Path out=d.resolve("packet.wav");GameSoundCapture cap=new GameSoundCapture(out,ff,r,h,mc,l,3,20,q->q);
            cap.install();for(int i=0;i<3;i++)r.renderingPipeline.capturer.step();cap.close(true);
            byte[] pcm=Files.readAllBytes(out);ByteBuffer b=ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);long peak=0;
            for(int i=0;i<2400;i++){int sample=Math.abs((int)b.getShort(44+i*4+2));if(i<480||i>=1920)assert sample==0:"packet outside 10–40ms";
                else peak=Math.max(peak,sample);}assert peak>500;assert ((Number)cap.evidence().get("packetTimedStarts")).intValue()==1;
        }
        { Renderer r=new Renderer();r.repeatTest=true;Path out=d.resolve("repeat.wav");GameSoundCapture cap=new GameSoundCapture(out,ff,r,h,mc,l,27,20,q->q);
          cap.install();for(int i=0;i<27;i++)r.renderingPipeline.capturer.step();cap.close(true);
          byte[] b=Files.readAllBytes(out);assert SoundManager.repeats==1;
          for(int i=7;i<24;i++)assert energy(b,i,0)+energy(b,i,1)==0:"premature repeat before grace + original game ticks";
          assert energy(b,24,1)>80000:"delayed loop did not re-enter actual game selection";
        }
        for(int fps:new int[]{24,60,120}){
            Renderer r=new Renderer();Path out=d.resolve("clock"+fps+".wav");GameSoundCapture cap=new GameSoundCapture(out,ff,r,h,mc,l,2,fps,q->q);
            java.lang.reflect.Method m=GameSoundCapture.class.getDeclaredMethod("sourceFrame",int.class);m.setAccessible(true);
            double last=0;for(int i=1;i<=fps*30;i++){double at=((Number)m.invoke(cap,i)).doubleValue();
                assert Math.abs((at-last)-1000.0/fps)<1e-8:"1x clock jitter";last=at;}cap.close(false);
        }
        System.out.println("REAL_OGG_FRAME_CAPTURE_OK opt-in, exact chosen local OGG, spatial, respeed/freeze, stop, exclusions, repeated runs, missing asset and cancel cleanup");
    }
}
