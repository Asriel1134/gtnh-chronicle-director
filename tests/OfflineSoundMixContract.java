package cn.gtnh.chronicle.director;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

/** Independent WAV reader tests on actual emitted PCM, with synthetic nonmusical pulse fixtures. */
public final class OfflineSoundMixContract {
    private static final int FPS = 48;
    private static final double MS = 1000.0 / FPS;

    private static final class Wave {
        final ByteBuffer data;
        final int count;
        Wave(Path path) throws IOException {
            byte[] bytes = Files.readAllBytes(path);
            data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            check("RIFF".equals(text(0)), "RIFF signature");
            check(data.getInt(4) == bytes.length - 8, "RIFF length");
            check("WAVE".equals(text(8)) && "fmt ".equals(text(12)), "WAVE/fmt signature");
            check(data.getInt(16) == 16 && data.getShort(20) == 1, "PCM format");
            check(data.getShort(22) == 2 && data.getInt(24) == 48000, "stereo 48k");
            check(data.getInt(28) == 192000 && data.getShort(32) == 4 && data.getShort(34) == 16, "block format");
            check("data".equals(text(36)) && data.getInt(40) == bytes.length - 44, "data size");
            count = data.getInt(40) / 4;
        }
        String text(int offset) {
            return new String(data.array(), offset, 4, java.nio.charset.StandardCharsets.US_ASCII);
        }
        int l(int i) { if (i >= count) throw new AssertionError("Outside WAV"); return data.getShort(44 + 4*i); }
        int r(int i) { if (i >= count) throw new AssertionError("Outside WAV"); return data.getShort(46 + 4*i); }
        void quiet(int start,int stop) {
            for (int i=start;i<stop;i++) check(l(i)==0&&r(i)==0, "Unexpected audio at "+i);
        }
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void near(double actual,double expected,String message) {
        check(Math.abs(actual-expected)<=1,message+" actual="+actual+" expected="+expected);
    }

    private static OfflineSoundMix.Pcm pulse(int len,short l,short r) {
        short[] data = new short[len*2];
        for (int i=0;i<len;i++) { data[2*i]=l; data[2*i+1]=r; }
        return new OfflineSoundMix.Pcm(data);
    }

    private static OfflineSoundMix.Pcm stepped(int length) {
        short[] samples = new short[length * 2];
        for (int i=0;i<length;i++) {
            short value = i < 200 ? (short) 4000
                    : i < 700 ? (short) 8000 : (short) -12000;
            samples[2*i]=value;
            samples[2*i+1]=value;
        }
        return new OfflineSoundMix.Pcm(samples);
    }

    private static void frame(OfflineSoundMix mix,int i,double a,double b) throws IOException {
        mix.frame(i,a*MS,b*MS,0,0,0,1,0,0);
    }

    private static void gain(OfflineSoundMix mix,Object key,double rate) {
        mix.voice(key,1,rate,0,0,0,16,false);
    }

    private static void rates(Path path) throws Exception {
        try (OfflineSoundMix mix = new OfflineSoundMix(path,FPS)) {
            // Pulse onset, pause holds phase, slow playback advances half a frame,
            // fast playback advances double, then a natural one-shot end.
            mix.play("pulse",stepped(3000),false);
            gain(mix,"pulse",1);
            frame(mix,0,0,0.5);
            check(mix.playing("pulse"),"slow active");
            frame(mix,1,0.5,0.5);
            check(mix.playing("pulse"),"freeze active");
            frame(mix,2,0.5,1.0);
            frame(mix,3,1,3);
            check(!mix.playing("pulse"),"fast one-shot pruned");
            frame(mix,4,3,4);
            check(mix.frames()==5 && mix.sampleFrames()==5000 && mix.eventsStarted()==1,"clock/statistics");
        }
        Wave w=new Wave(path);
        check(w.count==5000,"sample frames");
        near(w.l(0),3500,"onset");
        near(w.l(200),3500,"half speed remains first pulse");
        near(w.l(600),7000,"half speed crosses first edge");
        w.quiet(1000,2000);
        near(w.l(2000),7000,"freeze preserves source phase");
        near(w.l(2500),-10500,"second pulse reaches final edge");
        near(w.l(3998),-10500,"fast final pulse");
        w.quiet(4000,5000);
    }

    private static void spatial(Path path) throws Exception {
        try (OfflineSoundMix mix=new OfflineSoundMix(path,FPS)) {
            OfflineSoundMix.Pcm tone=pulse(7,(short)12000,(short)4000); // short looping pulse.
            mix.play("p",tone,true);
            mix.voice("p",1,1,-4,0,0,8,true); frame(mix,0,0,1);
            mix.voice("p",1,1,4,0,0,8,true); frame(mix,1,1,2);
            mix.frame(2,2*MS,3*MS,0,0,0,-1,0,0); // camera turn flips pan.
            mix.voice("p",1,1,0,0,0,8,true); frame(mix,3,3,4);
            mix.voice("p",1,1,20,0,0,8,true); frame(mix,4,4,5);
            mix.voice("p",0.5,1,0,0,0,8,false); frame(mix,5,5,6);
            check(mix.liveKeys().contains("p"),"loop still active");
            mix.stop("p"); frame(mix,6,6,7);
            check(mix.liveKeys().isEmpty(),"manual stop");
            mix.play("p",tone,true); gain(mix,"p",1);
            mix.clear(); frame(mix,7,7,8);
            check(mix.maxVoices()==1 && mix.eventsStarted()==2,"voice stats");
        }
        Wave w=new Wave(path);
        near(w.l(0),3500,"left distance attenuation"); near(w.r(0),0,"left pan");
        near(w.l(1000),0,"right pan"); near(w.r(1000),3500,"right attenuation");
        near(w.l(2000),3500,"listener right changed"); near(w.r(2000),0,"listener right changed");
        near(w.l(3000),7000/Math.sqrt(2),"equal power center"); near(w.r(3000),7000/Math.sqrt(2),"equal power center");
        w.quiet(4000,5000);
        near(w.l(5000),5250,"non-positional stereo left"); near(w.r(5000),1750,"non-positional stereo right");
        w.quiet(6000,8000);
    }

    private static void pitchAndLoop(Path path) throws Exception {
        // Verify continuous, fractional interpolation and loop-seam interpolation.
        short[] samples={0,10000,10000,20000,20000,30000};
        try (OfflineSoundMix mix=new OfflineSoundMix(path,FPS)) {
            OfflineSoundMix.Pcm pcm=new OfflineSoundMix.Pcm(samples);
            Arrays.fill(samples,(short)0); // mixer has an immutable own copy
            mix.play(1,pcm,true); gain(mix,1,0.5);
            frame(mix,0,0,1); // positions 0,.5,1,1.5,2,2.5,0
            check(mix.playing(1),"fractional loop remains playing");
            mix.clear();
            mix.play(2,pulse(1000,(short)1000,(short)1000),false);
            mix.voice(2,0,1,0,0,0,8,true);
            frame(mix,1,1,3); // voice ages while inaudible
            check(!mix.playing(2),"inaudible one-shot pruned");
        }
        Wave w=new Wave(path);
        double[] expect={0,5000,10000,15000,20000,10000,0};
        for(int i=0;i<expect.length;i++) near(w.l(i),expect[i]*0.875,"pitch/loop interpolation index "+i);
        w.quiet(1000,2000);
    }

    private static void longClock(Path path) throws Exception {
        final int fps=29, frames=29*121+7;
        long expected=(long)frames*48000/fps;
        try(OfflineSoundMix mix=new OfflineSoundMix(path,fps)) {
            // Entire movie held at one source timestamp; exact 29fps sample count
            // despite a >120-second nonintegral rational clock.
            for(int i=0;i<frames;i++) mix.frame(i,1234,1234,0,0,0,1,0,0);
            check(mix.sampleFrames()==expected && mix.frames()==frames,"no drift");
            check(mix.peakSample()==0 && mix.clippedSamples()==0,"quiet stats");
        }
        Wave w=new Wave(path);
        check(w.count==expected,"29fps header/data drift");
        w.quiet(0,w.count);
    }

    private static void intraFrame(Path path) throws Exception {
        try (OfflineSoundMix mix = new OfflineSoundMix(path,FPS)) {
            mix.beginFrame(0,0,MS*4,0,0,0,1,0,0); // 4x speed, 1000 output samples
            mix.advanceTo(-1); // clamped to first sample
            mix.advanceTo(0.125);
            mix.play("transient",pulse(2000,(short)10000,(short)-10000),false);
            gain(mix,"transient",1);
            mix.advanceTo(0.250);
            // Explicit stop before frame end, otherwise transient would disappear.
            mix.stop("transient");
            mix.advanceTo(0.20); // a late event cannot rewrite prior samples
            mix.advanceTo(0.5);
            mix.play("natural",pulse(400,(short)-12000,(short)6000),false);
            gain(mix,"natural",1);
            mix.advanceTo(0.6);
            check(!mix.playing("natural"),"intra-frame natural expiration");
            mix.advanceTo(2); // clamped to last sample
            check(mix.frames()==0 && mix.sampleFrames()==0,"no partial frame commit");
            mix.endFrame();
            check(mix.frames()==1 && mix.sampleFrames()==1000,"committed exactly once");
        }
        Wave w=new Wave(path);
        w.quiet(0,125);
        for(int i=125;i<250;i++){
            near(w.l(i),8750,"transient start and stop in same frame");
            near(w.r(i),-8750,"transient stereo polarity");
        }
        w.quiet(250,500);
        for(int i=500;i<600;i++){
            near(w.l(i),-10500,"second impulse");
            near(w.r(i),5250,"second impulse stereo polarity");
        }
        w.quiet(600,1000);
    }

    private static void segmentedPhase(Path path,boolean segmented) throws Exception {
        short[] sample=new short[226];
        for(int i=0;i<sample.length;i++) sample[i]=(short)((i*19317)%63000-31000);
        try(OfflineSoundMix mix=new OfflineSoundMix(path,29)) {
            mix.play("loop",new OfflineSoundMix.Pcm(sample),true);
            gain(mix,"loop",0.73172);
            for(int i=0;i<181;i++) {
                double start=i*8300.31/29, end=(i+1)*8300.31/29;
                mix.beginFrame(i,start,end,0,0,0,1,0,0);
                if(segmented) {
                    for(double f:new double[]{0.001,0.13,0.207,0.61,0.7007,0.917,0.988}) mix.advanceTo(f);
                }
                mix.endFrame();
            }
        }
    }

    private static void pitchBoundaryAndFreeze(Path path) throws Exception {
        short[] ramp=new short[6000];
        for(int i=0;i<3000;i++){ramp[i*2]=(short)(i*8);ramp[i*2+1]=(short)(-i*8);}
        try(OfflineSoundMix mix=new OfflineSoundMix(path,FPS)){
            mix.play("ramp",new OfflineSoundMix.Pcm(ramp),false);
            gain(mix,"ramp",1);
            mix.beginFrame(0,0,MS,0,0,0,1,0,0);
            mix.advanceTo(0.5);
            gain(mix,"ramp",2);
            mix.advanceTo(0.731);
            mix.endFrame();
            mix.beginFrame(1,MS,MS,0,0,0,1,0,0); // held source timestamp
            mix.advanceTo(0.1);
            mix.play("in-freeze",pulse(40,(short)16000,(short)16000),true);
            gain(mix,"in-freeze",1);
            mix.advanceTo(0.99);
            mix.stop("in-freeze");
            mix.endFrame();
            mix.beginFrame(2,MS,MS*2,0,0,0,1,0,0);
            gain(mix,"ramp",1);
            mix.endFrame();
            // A canceled/incomplete frame must not extend the committed file.
            mix.beginFrame(3,MS*2,MS*3,0,0,0,1,0,0);
            mix.advanceTo(0.25);
        }
        Wave w=new Wave(path);
        check(w.count==3000,"canceled partial frame excluded");
        near(w.l(499),499*8*0.875,"pitch transition before");
        near(w.l(500),500*8*0.875,"pitch transition retains phase");
        near(w.l(501),502*8*0.875,"new pitch takes effect");
        near(w.l(999),1498*8*0.875,"new pitch advanced exact source time");
        w.quiet(1000,2000);
        near(w.l(2000),1500*8*0.875,"segmented freeze retains source phase");
    }

    private static void clippingAndSafety(Path path) throws Exception {
        try (OfflineSoundMix mix=new OfflineSoundMix(path,FPS)) {
            try { new OfflineSoundMix(path,FPS); throw new AssertionError("Overwrote existing WAV"); }
            catch (FileAlreadyExistsException expected) { /* required */ }
            try { frame(mix,1,0,1); throw new AssertionError("Accepted gap"); }
            catch(IllegalArgumentException expected) { /* required */ }
            try { frame(mix,0,2,1); throw new AssertionError("Accepted reverse clock"); }
            catch(IllegalArgumentException expected) { /* required */ }
            try { mix.frame(0,0,1,0,0,0,0,0,0); throw new AssertionError("Accepted invalid camera"); }
            catch(IllegalArgumentException expected) { /* required */ }
            for (int i=0;i<4;i++) {
                mix.play(i,pulse(17,Short.MAX_VALUE,Short.MIN_VALUE),true); gain(mix,i,1);
            }
            frame(mix,0,0,1);
            check(mix.peakSample()==32768 && mix.clippedSamples()==2000 && mix.maxVoices()==4,"clip stats");
            mix.close();
            mix.close();
            try { frame(mix,1,1,2); throw new AssertionError("Write after close"); }
            catch (IllegalStateException expected) { /* required */ }
        }
        Wave w=new Wave(path); check(w.count==1000,"invalid operations didn't extend output");
        for(int i=0;i<w.count;i++) check(w.l(i)==32767&&w.r(i)==-32768,"saturated not wrapped");
    }

    public static void main(String[] args) throws Exception {
        Path root=Paths.get(args[0]);
        rates(root.resolve("rates.wav"));
        spatial(root.resolve("spatial.wav"));
        pitchAndLoop(root.resolve("pitch.wav"));
        longClock(root.resolve("clock.wav"));
        clippingAndSafety(root.resolve("clip.wav"));
        intraFrame(root.resolve("intra.wav"));
        segmentedPhase(root.resolve("segmented.wav"),true);
        segmentedPhase(root.resolve("whole.wav"),false);
        check(Arrays.equals(Files.readAllBytes(root.resolve("segmented.wav")),Files.readAllBytes(root.resolve("whole.wav"))),"unchanged voice phase depends on event segmentation");
        pitchBoundaryAndFreeze(root.resolve("boundary.wav"));
        spatial(root.resolve("repeat.wav"));
        check(Arrays.equals(Files.readAllBytes(root.resolve("spatial.wav")),Files.readAllBytes(root.resolve("repeat.wav"))),"repeat-job nondeterminism");
        System.out.println("OFFLINE_SOUND_MIX_OK: real PCM, rate changes, freeze, looping, pitch, camera pan, attenuation, stop/clear, clipping, 121s at 29fps no drift, repeat jobs, intra-frame transients, segmented phase identity");
    }
}
