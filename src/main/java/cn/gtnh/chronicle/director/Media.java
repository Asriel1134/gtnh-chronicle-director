package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class Media {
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
    static Map<String,Object> verify(Path ffmpeg,Path video,JobSpec j,int durationMs)throws Exception{
        if(!Files.isRegularFile(video,NOFOLLOW_LINKS)||Files.size(video)<256)throw new IOException("未生成完整 MP4");
        Process proc=new ProcessBuilder(peer(ffmpeg).toString(),"-v","error","-protocol_whitelist","file","-f","mov","-enable_drefs","0","-use_absolute_path","0","-select_streams","v:0",
            "-show_entries","stream=codec_name,width,height,avg_frame_rate,nb_frames,duration","-of","json",video.toAbsolutePath().toString())
            .redirectErrorStream(true).start();
        proc.getOutputStream().close();FutureTask<String> task=new FutureTask<String>(()->{try(InputStream in=proc.getInputStream()){return Archive.utf(in,65536);}});
        Thread drain=new Thread(task,"Chronicle ffprobe reader");drain.setDaemon(true);drain.start();
        try{if(!proc.waitFor(40,TimeUnit.SECONDS)||proc.exitValue()!=0)throw new IOException("ffprobe 无法读取导出文件或超时");
            String transcript=task.get(2,TimeUnit.SECONDS);List<?> streams=Json.list(Json.map(Json.parse(transcript)).get("streams"));
            if(streams.size()!=1)throw new IOException("导出文件缺少视频轨");
            Map<String,Object> s=Json.map(streams.get(0));if(!"h264".equals(s.get("codec_name"))||Json.integer(s.get("width"),1,9999,"width")!=j.width||Json.integer(s.get("height"),1,9999,"height")!=j.height)
                throw new IOException("导出编解码器或分辨率与任务不一致");
            String[] f=String.valueOf(s.get("avg_frame_rate")).split("/");double fps=(f.length==2?Double.parseDouble(f[0])/Double.parseDouble(f[1]):Double.NaN);
            int frames=Integer.parseInt(String.valueOf(s.get("nb_frames")));double secs=Double.parseDouble(String.valueOf(s.get("duration")));
            int expected=(int)(((long)durationMs*j.fps)/1000L);
            if(!Double.isFinite(fps)||!Double.isFinite(secs)||Math.abs(fps-j.fps)>.01||frames<1||Math.abs((long)frames-expected)>1||Math.abs(secs-durationMs/1000.0)>1.55/j.fps)
                throw new IOException("导出时长/帧数与镜头计划不符，未发布");
            return Json.obj("width",j.width,"height",j.height,"fps",j.fps,"frames",frames,"durationSeconds",secs,"bytes",Files.size(video));
        }finally{if(proc.isAlive())proc.destroyForcibly();task.cancel(true);}
    }
}
