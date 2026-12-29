package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static cn.gtnh.chronicle.director.BridgeContract.*;

/** Real FFmpeg and Java queue. Synthetic stereo clicks and moving pixels, no game assets or music. */
public final class AudioExportContract {
    static int count;
    static void ok(boolean yes,String why){if(!yes)throw new AssertionError(why);count++;}
    static byte[] runTool(String...cmd)throws Exception{
        Process p=new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try{p.getOutputStream().close();byte[] data=readAll(p.getInputStream());
            if(!p.waitFor(20,TimeUnit.SECONDS)||p.exitValue()!=0)throw new IOException("fixture command failed");
            return data;
        }finally{if(p.isAlive())p.destroyForcibly();}
    }
    static byte[] videoHash(Path ff,Path v,boolean copy)throws Exception{
        return runTool(ff.toString(),"-v","error","-i",v.toString(),"-map","0:v:0","-c:v",copy?"copy":"rawvideo","-f","hash","-hash","sha256","-");
    }
    static void picture(Path ff,Path v,int frames,int fps)throws Exception{
        runTool(ff.toString(),"-v","error","-nostdin","-f","lavfi","-i","testsrc2=s=320x180:r="+fps,
            "-frames:v",Integer.toString(frames),"-c:v","libx264","-threads","1","-pix_fmt","yuv420p","-an",v.toString());
    }
    static void pcm(Path path,int samples,boolean quiet)throws IOException{
        ByteBuffer b=ByteBuffer.allocate(44+4*samples).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(36+4*samples).putInt(0x45564157);
        b.putInt(0x20746d66).putInt(16).putShort((short)1).putShort((short)2).putInt(48000).putInt(192000).putShort((short)4).putShort((short)16);
        b.putInt(0x61746164).putInt(4*samples);
        Random r=new Random(42);
        for(int i=0;i<samples;i++)for(int c=0;c<2;c++){int start=samples*(1+2*c)/4;
            b.putShort((short)(!quiet&&i>=start&&i<start+128?r.nextInt(24000)-12000:0));}
        Files.write(path,b.array(),StandardOpenOption.CREATE_NEW);
    }
    static void timing(Path ff,Path v,int samples)throws Exception{
        byte[] pcm=runTool(ff.toString(),"-v","error","-i",v.toString(),"-map","0:a:0","-c:a","pcm_s16le","-f","s16le","-");
        // AAC decode may expose final packet padding; presentation-stream length is independently checked in Media.
        ok(pcm.length>=samples*4&&pcm.length<(samples+1024)*4,"AAC decode length");
        ByteBuffer b=ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for(int c=0;c<2;c++){double energy=0,centroid=0;
            for(int i=0;i<samples;i++){double a=b.getShort(i*4+c*2);energy+=a*a;centroid+=i*a*a;}
            ok(energy>0&&Math.abs(centroid/energy-(samples*(1+2*c)/4+64))<100,"decoded stereo click time "+c);}
    }
    static String job(String id,int fps,int frames,String audio){
        int ms=(frames*1000+fps-1)/fps;
        return BridgeContract.queueSpec(id).replace("\"fps\":30","\"fps\":"+fps).replace("\"t\":1000","\"t\":"+ms)
            .replace("\"mbps\":8","\"mbps\":8,\"audio\":"+audio);
    }
    // A real deliberately throttled FFmpeg stream: cancellation must kill the child process,
    // retire its private output, and leave the originals intact. No reliance on process names.
    static void cancelDuringMux(DirectorQueue q,Path ff,Path root)throws Exception{
        Path slow=Files.createDirectory(root.resolve("slow-media")),encoder=slow.resolve("ffmpeg");
        Path invoked=slow.resolve("started");
        Files.copy(Media.peer(ff),slow.resolve("ffprobe"),StandardCopyOption.COPY_ATTRIBUTES);
        // This tiny test-only shell attaches an input rate to otherwise unmodified FFmpeg arguments.
        // Paths are provided as arguments by the wrapper rather than interpolated into user commands.
        String rootEsc=invoked.toString().replace("'","'\\''");
        String toolEsc=ff.toString().replace("'","'\\''");
        String sh="#!/bin/sh\n: > '"+rootEsc+"'\nexec '"+toolEsc+"' -readrate 0.02 \"$@\"\n";
        Files.write(encoder,sh.getBytes(java.nio.charset.StandardCharsets.UTF_8));ok(encoder.toFile().setExecutable(true),"fixture executable");
        String id=uuid(901);request(q,id,job(id,30,180,"\"game\""));DirectorQueue.Ticket real=q.prepareNext();
        ok(real!=null&&q.start(real),"slow job started");
        DirectorQueue.Ticket t=new DirectorQueue.Ticket(real.spec,real.folder,encoder,real.preset,real.duration);
        picture(ff,t.film,180,30);pcm(t.wav,288000,false);
        java.util.concurrent.FutureTask<Boolean> stopper=new java.util.concurrent.FutureTask<Boolean>(()->{
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(!Files.isRegularFile(invoked)){if(System.nanoTime()>=deadline)return false;Thread.sleep(20);}
            Files.createFile(q.cancel.resolve(id+".cancel"));return true;
        });
        Thread trigger=new Thread(stopper,"test cancel actual FFmpeg");trigger.setDaemon(true);trigger.start();
        long began=System.nanoTime();
        try{q.success(t);throw new AssertionError("cancelled mux published");}catch(InterruptedIOException expected){q.abandon(t,expected);}
        ok(stopper.get(1,TimeUnit.SECONDS)&&System.nanoTime()-began<TimeUnit.SECONDS.toNanos(20),"bounded interruption of actual reader/encoder");
        ok(state(q,id).equals("cancelled")&&!Files.exists(q.out.resolve(id))&&!Files.exists(t.folder),"no external or private incomplete output");
    }
    static void restartReceipt(DirectorQueue q)throws Exception{
        // Simulate crash after rename, before status transaction: use an actual verified result from above.
        String id=uuid(100);Path pair=q.out.resolve(id),folder=Files.createDirectory(q.work.resolve(id));
        Map<String,Object> verified=Json.map(Json.parse(DirectorQueue.read(q.status.resolve(id+".json"),65536)));
        String token=UUID.randomUUID().toString();verified.put("nonce",token);
        Files.write(folder.resolve(".director-owner"),id.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        Files.write(pair.resolve(".director-receipt"),token.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        DirectorQueue.write(folder.resolve("publish.json"),verified);
        Files.move(q.history.resolve(id+".json"),q.running.resolve(id+".json"));q.info(id,"rendering","fixture",null);
        // A mismatched published directory cannot be taken over, even with identical byte lengths.
        verified.put("nonce","different");DirectorQueue.write(folder.resolve("publish.json"),verified);
        ok(!q.recoverPair(id)&&state(q,id).equals("rendering"),"no recovery of unrelated publication");
        verified.put("nonce",token);DirectorQueue.write(folder.resolve("publish.json"),verified);
        q.recover();
        ok(state(q,id).equals("succeeded")&&!Files.exists(folder)&&!Files.exists(pair.resolve(".director-receipt"))&&
           Files.isRegularFile(pair.resolve("game.wav"))&&Files.isRegularFile(pair.resolve("clip.mp4")),"both media recovered atomically with verified status");
    }
    static void run(Path root)throws Exception{
        String sid=uuid(100);
        ok(!JobSpec.parse(BridgeContract.queueSpec(sid),sid).gameAudio&&!JobSpec.parse(job(sid,30,30,"\"off\""),sid).gameAudio,"silent backwards compatibility");
        for(String x:new String[]{"true","null","{}", "\"music\"","\"off \""})try{JobSpec.parse(job(sid,30,30,x),sid);throw new AssertionError(x);}catch(IllegalArgumentException expected){count++;}
        Path instance=Files.createDirectory(root.resolve("media test 游戏"));
        Path source=Files.createDirectory(instance.resolve("replay_recordings")).resolve("example.mcpr");
        zip(source,null,"20000",true);byte[] original=hash(source);Path ff=Media.ffmpeg(instance);
        try(DirectorQueue q=new DirectorQueue(instance)){
            Files.createFile(q.root.resolve("enabled"));int index=0;
            for(int fps:new int[]{24,25,30,48,50,60}){
                int frames=fps==48?1:7;String id=uuid(100+(index++));
                request(q,id,job(id,fps,frames,"\"game\""));DirectorQueue.Ticket t=q.prepareNext();
                ok(t!=null&&q.start(t)&&t.wav!=null,"job started "+fps);
                picture(ff,t.film,frames,fps);int samples=frames*48000/fps;boolean quiet=fps==50;
                pcm(t.wav,samples,quiet);byte[] bits=videoHash(ff,t.film,true),pixels=videoHash(ff,t.film,false),raw=hash(t.wav);
                t.audioEvidence=Json.obj("renderedFrames",frames);q.success(t);
                Path pair=q.out.resolve(id),v=pair.resolve("clip.mp4"),a=pair.resolve("game.wav");
                ok(state(q,id).equals("succeeded")&&Files.isRegularFile(v)&&Files.isRegularFile(a)&&!Files.exists(q.out.resolve(id+".mp4")),"complete pair");
                Map<String,Object> s=Json.map(Json.parse(DirectorQueue.read(q.status.resolve(id+".json"),65536)));
                ok(("replay_videos/chronicle/"+id+"/clip.mp4").equals(s.get("output"))&&("replay_videos/chronicle/"+id+"/game.wav").equals(s.get("audioOutput")),"exact pair path");
                Map<String,Object> proof=Json.map(s.get("audio"));
                ok(Integer.toString(samples).equals(proof.get("sampleFrames").toString())&&"aac".equals(proof.get("codec"))&&Boolean.valueOf(quiet).equals(proof.get("silent")),"clock and quiet proof");
                ok(Json.map(s.get("captureEvidence")).get("renderedFrames").toString().equals(Integer.toString(frames)),"native proof preserved");
                ok(Arrays.equals(hash(a),raw),"unchanged WAV");
                ok(Arrays.equals(bits,videoHash(ff,v,true))&&Arrays.equals(pixels,videoHash(ff,v,false)),"unchanged H264 bitstream and decoded pixels");
                if(!quiet)timing(ff,v,samples);
                ok(!Files.exists(t.folder)&&!Files.exists(q.running.resolve(id+".json")),"successful cleanup");
            }
            for(String why:new String[]{"missing","truncated","one sample short","collision","late cancel","native error"}){
                String id=uuid(200+(index++));request(q,id,job(id,30,7,"\"game\""));DirectorQueue.Ticket t=q.prepareNext();
                ok(t!=null&&q.start(t),"negative fixture "+why);picture(ff,t.film,7,30);
                if(!why.equals("missing"))pcm(t.wav,11200-(why.equals("one sample short")?1:0),false);
                if(why.equals("truncated"))try(java.nio.channels.FileChannel ch=java.nio.channels.FileChannel.open(t.wav,StandardOpenOption.WRITE)){ch.truncate(Files.size(t.wav)-10);}
                if(why.equals("collision"))Files.createFile(q.out.resolve(id));
                if(why.equals("late cancel"))Files.createFile(q.cancel.resolve(id+".cancel"));
                if(why.equals("native error"))q.abandon(t,new IOException("game_audio: 当前游戏声音后端不可用。"));
                else try{q.success(t);if(!why.equals("late cancel"))throw new AssertionError("silently passed "+why);}catch(IOException e){q.abandon(t,e);}
                Map<String,Object> report=Json.map(Json.parse(DirectorQueue.read(q.status.resolve(id+".json"),65536)));
                ok((why.equals("late cancel")?"cancelled":"failed").equals(report.get("state"))&&!report.containsKey("output"),"no false success");
                if(why.equals("native error"))ok("audio_capture_failed".equals(report.get("code")),"capture failure reason");
                if(why.equals("one sample short"))ok("audio_sample_mismatch".equals(report.get("code")),"sample-exact rejection");
                if(why.equals("collision"))ok(Files.isRegularFile(q.out.resolve(id))&&Files.size(q.out.resolve(id))==0,"no overwrite");
                else ok(!Files.exists(q.out.resolve(id)),"no partial publication");
                ok(!Files.exists(t.folder)&&Arrays.equals(original,hash(source)),"failed cleanup and protected source");
            }
            cancelDuringMux(q,ff,root);restartReceipt(q);
        }
        System.out.println("Java audio + FFmpeg, 6 frame rates: "+count+" checks");
    }
}
