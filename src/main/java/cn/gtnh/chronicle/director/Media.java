package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class Media {
    private static final int RATE=48000, CHANNELS=2, BLOCK=4;
    interface Stop { boolean now(); }
    static final class AudioError extends IOException {
        private static final long serialVersionUID=1L;
        final String code;
        AudioError(String code,String message){super(message);this.code=code;}
    }
    static void check(Stop stop)throws InterruptedIOException {
        if(stop.now()||Thread.currentThread().isInterrupted())throw new InterruptedIOException("成片处理已取消");
    }
    private static boolean win(){return System.getProperty("os.name","").toLowerCase(Locale.ROOT).startsWith("windows");}
    static Path ffmpeg(Path instance)throws IOException{
        boolean win=win();String exe=win?"ffmpeg.exe":"ffmpeg";
        for(String p:Arrays.asList("ffmpeg/ffmpeg-9.1-essentials_build/bin","ffmpeg/bin","ffmpeg")){
            Path file=instance.resolve(p).resolve(exe);
            if(Files.isRegularFile(file,NOFOLLOW_LINKS)&&file.toRealPath().equals(file.toAbsolutePath().normalize())&&Files.isExecutable(file)){
                peer(file);return file;}
        }
        if(!win){Path file=Paths.get("/usr/bin/ffmpeg");if(Files.isRegularFile(file)&&Files.isExecutable(file)){peer(file);return file;}}
        throw new IOException("未找到本地 FFmpeg 与同目录的 ffprobe；请见安装说明");
    }
    static Path peer(Path ffmpeg)throws IOException{
        Path p=ffmpeg.resolveSibling(win()?"ffprobe.exe":"ffprobe");
        if(!Files.isRegularFile(p,NOFOLLOW_LINKS)||!Files.isExecutable(p)||!p.toRealPath().equals(p.toAbsolutePath().normalize()))throw new IOException("缺少同目录的 ffprobe，不能验收导出");return p;
    }

    // Fixed argument lists only. Never leak replay paths or process output into public job receipts.
    private static String tool(List<String> args,int timeoutSeconds,Stop stop,IOException failure)throws Exception {
        check(stop);
        Process process=new ProcessBuilder(args).redirectErrorStream(true).start();
        FutureTask<String> read=new FutureTask<String>(()->{
            try(InputStream stream=process.getInputStream()){return Archive.utf(stream,64*1024);}
        });
        Thread reader=new Thread(read,"Chronicle media reader");reader.setDaemon(true);reader.start();
        try{
            process.getOutputStream().close();
            long began=System.nanoTime();
            while(!process.waitFor(100,TimeUnit.MILLISECONDS)){
                check(stop);
                if(read.isDone()||System.nanoTime()-began>TimeUnit.SECONDS.toNanos(timeoutSeconds)){
                    if(read.isDone()&&!process.isAlive())break;
                    // EOF may precede normal process exit. Only fail early for an actual reader error.
                    if(read.isDone())try{read.get();}catch(ExecutionException e){throw failure;}
                    if(System.nanoTime()-began>TimeUnit.SECONDS.toNanos(timeoutSeconds))throw failure;
                }
            }
            check(stop);
            if(process.exitValue()!=0)throw failure;
            try{return read.get(3,TimeUnit.SECONDS);}catch(ExecutionException|TimeoutException e){throw failure;}
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException("本地编码进程已中断");}
        finally{
            // Closing is important on Windows: the caller may immediately remove owned staging files.
            if(process.isAlive()){
                process.destroyForcibly();
                try{process.waitFor(5,TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
            }
            try{process.getInputStream().close();}catch(IOException ignored){}
            read.cancel(true);
        }
    }
    private static List<?> streams(Path ffmpeg,Path file,Stop stop)throws Exception {
        if(!Files.isRegularFile(file,NOFOLLOW_LINKS)||Files.size(file)<256)throw new IOException("未生成完整 MP4");
        String result=tool(Arrays.asList(peer(ffmpeg).toString(),"-v","error","-protocol_whitelist","file","-f","mov",
            "-enable_drefs","0","-use_absolute_path","0","-show_entries",
            "stream=codec_type,codec_name,width,height,avg_frame_rate,nb_frames,duration,time_base,start_pts,duration_ts,sample_rate,channels",
            "-of","json",file.toAbsolutePath().toString()),40,stop,new IOException("ffprobe 无法读取导出文件或超时"));
        try{return Json.list(Json.map(Json.parse(result)).get("streams"));}catch(IllegalArgumentException e){throw new IOException("ffprobe 返回的视频轨信息无效");}
    }
    static Map<String,Object> verify(Path ffmpeg,Path video,JobSpec j,int durationMs)throws Exception{
        return verify(ffmpeg,video,j,durationMs,()->false);
    }
    static Map<String,Object> verify(Path ffmpeg,Path video,JobSpec j,int durationMs,Stop stop)throws Exception{
        List<?> found=streams(ffmpeg,video,stop);
        if(found.size()!=1)throw new IOException("原始导出应当只有一条视频轨");
        return videoProof(Json.map(found.get(0)),video,j,durationMs);
    }
    private static Map<String,Object> videoProof(Map<String,Object> s,Path video,JobSpec j,int durationMs)throws IOException{
        try{
            if(!"video".equals(s.get("codec_type"))||!"h264".equals(s.get("codec_name"))||Json.integer(s.get("width"),1,9999,"width")!=j.width||Json.integer(s.get("height"),1,9999,"height")!=j.height)
                throw new IOException("导出编解码器或分辨率与任务不一致");
            String[] f=String.valueOf(s.get("avg_frame_rate")).split("/");
            int fpsNum=f.length==2?Integer.parseInt(f[0]):0, fpsDen=f.length==2?Integer.parseInt(f[1]):0;
            int frames=Integer.parseInt(String.valueOf(s.get("nb_frames")));
            double secs=Double.parseDouble(String.valueOf(s.get("duration")));
            int expected=(int)(((long)durationMs*j.fps)/1000L);
            // ReplayMod can produce ±1 frame at a duration boundary. WAV is matched to actual, NOT requested, frames.
            if(fpsDen<=0||fpsNum!=(long)j.fps*fpsDen||!Double.isFinite(secs)||frames<1||Math.abs((long)frames-expected)>1||
               Math.abs(secs-durationMs/1000.0)>1.55/j.fps||!"0".equals(String.valueOf(s.get("start_pts"))))
                throw new IOException("导出时间轴、时长或帧数与镜头计划不符，未发布");
            return Json.obj("width",j.width,"height",j.height,"fps",j.fps,"frames",frames,"durationSeconds",secs,"bytes",Files.size(video));
        }catch(IllegalArgumentException e){throw new IOException("ffprobe 未提供有效的视频轨参数");}
    }

    private static AudioError wavInvalid(){return new AudioError("audio_wav_invalid","未获得完整的 48 kHz 双声道 16 位游戏声音 WAV，未发布静音替代片。");}
    private static ByteBuffer read(FileChannel ch,int size)throws IOException{
        ByteBuffer b=ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        while(b.hasRemaining()){if(ch.read(b)<0)throw wavInvalid();}
        b.flip();return b;
    }
    private static final int RIFF=0x46464952,WAVE=0x45564157,FMT=0x20746d66,DATA=0x61746164;
    // Validate actual RIFF sizes, not WAV metadata rounded through seconds. Scan nonzero PCM
    // to distinguish a genuinely quiet scene from a missing track; silence itself is legal.
    static Map<String,Object> wav(Path path,long expected,Stop stop)throws IOException{
        check(stop);
        if(!Files.isRegularFile(path,NOFOLLOW_LINKS))throw wavInvalid();
        try(FileChannel ch=FileChannel.open(path,StandardOpenOption.READ,NOFOLLOW_LINKS)){
            long size=ch.size();
            if(size<44||size>JobSpec.MAX_TIME*(long)RATE*BLOCK/1000+1024*1024)throw wavInvalid();
            ByteBuffer head=read(ch,12);
            if(head.getInt()!=RIFF||Integer.toUnsignedLong(head.getInt())!=size-8||head.getInt()!=WAVE)throw wavInvalid();
            boolean fmt=false,nonzero=false;long data=-1;
            for(int chunks=0;ch.position()<size;chunks++){
                check(stop);if(chunks>=128||size-ch.position()<8)throw wavInvalid();
                ByteBuffer chunk=read(ch,8);int id=chunk.getInt();long n=Integer.toUnsignedLong(chunk.getInt());
                long from=ch.position(),end=from+n+(n&1);
                if(end>size)throw wavInvalid();
                if(id==FMT){
                    if(fmt||n<16)throw wavInvalid();
                    ByteBuffer f=read(ch,16);
                    if(f.getShort()!=1||f.getShort()!=CHANNELS||f.getInt()!=RATE||f.getInt()!=RATE*BLOCK||f.getShort()!=BLOCK||f.getShort()!=16)throw wavInvalid();
                    fmt=true;
                }else if(id==DATA){
                    if(!fmt||data!=-1||n%BLOCK!=0||n==0)throw wavInvalid();
                    if(n/BLOCK!=expected)throw new AudioError("audio_sample_mismatch","WAV 采样数与实际视频帧数不符；不裁切、不补静音，未发布。");
                    data=n;
                    ByteBuffer sample=ByteBuffer.allocate(64*1024);
                    for(long left=n;!nonzero&&left>0;){
                        check(stop);sample.clear();sample.limit((int)Math.min(left,sample.capacity()));
                        int count=ch.read(sample);if(count<=0)throw wavInvalid();left-=count;
                        for(int i=0;i<count;i++)if(sample.array()[i]!=0){nonzero=true;break;}
                    }
                }
                ch.position(end);
            }
            if(!fmt||data<0)throw wavInvalid();
            return Json.obj("codec","aac","sampleRate",RATE,"channels",CHANNELS,"sampleFrames",data/BLOCK,"wavBytes",size,"silent",!nonzero);
        }
    }
    static final class Result {
        final Map<String,Object> video,audio;
        Result(Map<String,Object> video,Map<String,Object> audio){this.video=video;this.audio=audio;}
    }
    // Inputs are private files in this job's workspace. Output must be a new private path.
    static Result mux(Path ffmpeg,Path source,Path pcm,Path target,JobSpec j,int durationMs,Stop stop)throws Exception{
        Map<String,Object> before=verify(ffmpeg,source,j,durationMs,stop);
        int frames=(Integer)before.get("frames");
        long samples=(long)frames*RATE/j.fps;
        Map<String,Object> audio=wav(pcm,samples,stop);
        if(Files.exists(target,NOFOLLOW_LINKS))throw new IOException("混流目标已存在，拒绝覆盖");
        // No capture devices, seek, gain, resampling, -shortest or video encoder.
        // Set MP4 movie timescale to the PCM clock, otherwise short clips round to milliseconds.
        tool(Arrays.asList(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","error","-n",
            "-protocol_whitelist","file","-f","mov","-enable_drefs","0","-use_absolute_path","0","-i",source.toAbsolutePath().toString(),
            "-protocol_whitelist","file","-f","wav","-i",pcm.toAbsolutePath().toString(),
            "-map","0:v:0","-map","1:a:0","-map_metadata","-1","-map_chapters","-1","-c:v","copy","-c:a","aac","-b:a","192k",
            "-movie_timescale","48000","-movflags","+faststart","-f","mp4",target.toAbsolutePath().toString()),
            60+durationMs/500,stop,new AudioError("audio_mux_failed","本地 FFmpeg 未完成 AAC 混流；请检查 AAC 编码器和磁盘余量。"));
        List<?> found=streams(ffmpeg,target,stop);
        AudioError invalid=new AudioError("audio_verify_failed","成片的音轨、起点、声道或采样时长未通过验收，未发布。");
        if(found.size()!=2)throw invalid;
        Map<String,Object> v=videoProof(Json.map(found.get(0)),target,j,durationMs);
        Map<String,Object> a=Json.map(found.get(1));
        if(!before.get("frames").equals(v.get("frames"))||!before.get("durationSeconds").equals(v.get("durationSeconds"))||
            !"audio".equals(a.get("codec_type"))||!"aac".equals(a.get("codec_name"))||!"48000".equals(a.get("sample_rate"))||
            !"2".equals(String.valueOf(a.get("channels")))||!"0".equals(String.valueOf(a.get("start_pts")))||
            !"1/48000".equals(a.get("time_base"))||!Long.toString(samples).equals(String.valueOf(a.get("duration_ts"))))
            throw invalid;
        check(stop);return new Result(v,audio);
    }
}
