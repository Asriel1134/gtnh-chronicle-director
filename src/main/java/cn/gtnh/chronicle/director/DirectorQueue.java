package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** All bulk I/O belongs to the single disk worker, never the client render loop. */
final class DirectorQueue implements Closeable {
    final Path instance,root,pending,running,status,cancel,work,history,out;
    final FileChannel lockFile;final FileLock lock;
    static final class MissingMediaTools extends IOException {private static final long serialVersionUID=1L;MissingMediaTools(IOException e){super(e.getMessage(),e);}}
    static final class Ticket {
        final JobSpec spec;final Path copy,film,media,folder;final String preset;final int duration;volatile String stage="打开回放";volatile String warning="";
        Ticket(JobSpec s,Path folder,Path media,String preset,int duration){spec=s;this.folder=folder;this.media=media;this.preset=preset;this.duration=duration;copy=folder.resolve("scene.mcpr");film=folder.resolve("clip.mp4");}
    }
    DirectorQueue(Path instance)throws IOException{
        this.instance=instance.toRealPath();root=dirs(this.instance,"gtnh-chronicle/director");
        pending=dirs(root,"pending");running=dirs(root,"running");status=dirs(root,"status");cancel=dirs(root,"cancel");work=dirs(root,"work");history=dirs(root,"history");out=dirs(this.instance,"replay_videos/chronicle");
        lockFile=FileChannel.open(root.resolve("client.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE,NOFOLLOW_LINKS);
        try{lock=lockFile.tryLock();if(lock==null)throw new IOException("另一实例已接管此导演队列");}catch(IOException|RuntimeException x){lockFile.close();throw x;}
        try{recover();}catch(IOException|RuntimeException e){close();throw e;}
    }
    static Path dirs(Path base,String suffix)throws IOException{
        Path cur=base;for(Path part:Paths.get(suffix)){
            cur=cur.resolve(part);try{Files.createDirectory(cur);}catch(FileAlreadyExistsException exists){}
            if(!Files.isDirectory(cur,NOFOLLOW_LINKS)||!cur.equals(cur.toRealPath()))throw new IOException("工作路径不可用或包含符号链接");
        }return cur;
    }
    static String read(Path p,int max)throws IOException{if(!Files.isRegularFile(p,NOFOLLOW_LINKS)||Files.size(p)>max)throw new IOException("不是普通文件，或内容超限");try(InputStream in=Files.newInputStream(p,NOFOLLOW_LINKS)){return Archive.utf(in,max);}}
    interface IoAction {void run() throws IOException;}
    static boolean sharing(IOException err) {
        if(err instanceof AccessDeniedException)return true;
        if(!(err instanceof FileSystemException))return false;
        String reason=((FileSystemException)err).getReason();
        if(reason==null)return false;
        String r=reason.toLowerCase(Locale.ROOT);
        return r.contains("used by another process") || r.contains("sharing violation") ||
               r.contains("另一个程序正在使用") || r.contains("另一进程正在使用");
    }
    // Retry only repeatable single operations, never a render or a whole publication.
    static void onSharing(IoAction fn) throws IOException {
        for(int n=0;;n++)try{fn.run();return;}catch(IOException e){
            if(n>=5 || !sharing(e))throw e;
            try{Thread.sleep(10L<<n);}catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();throw new InterruptedIOException("本地文件操作已中断");}
        }
    }
    static void write(Path to,Object data)throws IOException{
        Path tmp=Files.createTempFile(to.getParent(),".director-",".tmp");
        try{byte[] bytes=Json.write(data).getBytes(StandardCharsets.UTF_8);try(FileChannel ch=FileChannel.open(tmp,StandardOpenOption.WRITE)){ByteBuffer b=ByteBuffer.wrap(bytes);while(b.hasRemaining())ch.write(b);ch.force(true);}
            onSharing(()->{try{Files.move(tmp,to,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException e){Files.move(tmp,to,StandardCopyOption.REPLACE_EXISTING);}});
        }finally{Files.deleteIfExists(tmp);}
    }
    void info(String id,String state,String msg,Map<String,Object> extras)throws IOException{
        Map<String,Object> report=Json.obj("id",id,"state",state,"message",msg,"updatedMs",System.currentTimeMillis());
        if(extras!=null)report.putAll(extras);write(status.resolve(id+".json"),report);
    }
    boolean armed(){return Files.isRegularFile(root.resolve("enabled"),NOFOLLOW_LINKS);}
    boolean cancelled(String id){return Files.isRegularFile(cancel.resolve(id+".cancel"),NOFOLLOW_LINKS);}
    void recover()throws IOException{
        try(DirectoryStream<Path> files=Files.newDirectoryStream(running,"*.json")){
            for(Path p:files){String id=id(p);if(id==null)continue;
                Path result=status.resolve(id+".json");boolean terminal=false;
                try{String state=String.valueOf(Json.map(Json.parse(read(result,65536))).get("state"));terminal=Arrays.asList("succeeded","failed","cancelled","interrupted").contains(state);}catch(Exception ignored){}
                if(!terminal)info(id,"interrupted","客户端上次未正常结束。为避免重复导出，不会自动重跑；可检查结果后重试。",null);
                retire(id);
            }
        }
    }
    static String id(Path file){String fn=file.getFileName().toString();if(fn.length()!=41||!fn.endsWith(".json"))return null;String id=fn.substring(0,36);return JobSpec.idOk(id)?id:null;}
    private static long stamp(Path p){try{return Files.getLastModifiedTime(p,NOFOLLOW_LINKS).toMillis();}catch(IOException e){return Long.MAX_VALUE;}}
    private void delayedCancel(Path request,String id)throws IOException{
        Files.move(request,running.resolve(id+".json"));info(id,"cancelled","排队时已取消。",null);retire(id);
    }
    Ticket prepareNext()throws IOException{
        List<Path> candidates=new ArrayList<Path>();
        try(DirectoryStream<Path> files=Files.newDirectoryStream(pending,"*.json")){for(Path p:files){if(id(p)!=null){
            if(candidates.size()>=8192)throw new IOException("队列超过 8192 项，请清理排队任务");candidates.add(p);}}}
        candidates.sort(Comparator.comparingLong(DirectorQueue::stamp).thenComparing(Path::toString));
        for(Path p:candidates){String id=id(p);
            if(Files.exists(history.resolve(id+".json"),NOFOLLOW_LINKS)||Files.exists(status.resolve(id+".json"),NOFOLLOW_LINKS)||Files.exists(running.resolve(id+".json"),NOFOLLOW_LINKS)){
                Path rejected=dirs(root,"rejected");Files.move(p,rejected.resolve(id+"-"+UUID.randomUUID()+".json"));continue;
            }
            if(cancelled(id)){delayedCancel(p,id);continue;}
            if(!armed())continue;
            Path ff;try{ff=Media.ffmpeg(instance);}catch(IOException missing){throw new MissingMediaTools(missing);}
            Path claimed=running.resolve(id+".json");
            try{onSharing(()->Files.move(p,claimed));}catch(NoSuchFileException race){continue;}
            String stage="读取任务";
            try{
                JobSpec j=JobSpec.parse(read(claimed,2*1024*1024),id);
                info(id,"preparing","正在核验回放并制作独立副本。",null);
                Path replayRoot=instance.resolve("replay_recordings");if(!Files.isDirectory(replayRoot,NOFOLLOW_LINKS)||!replayRoot.equals(replayRoot.toRealPath()))throw new IOException("找不到安全的 replay_recordings 目录");
                stage="校验原录像";
                Path input=replayRoot.resolve(j.replay);if(!input.normalize().getParent().equals(replayRoot)||!input.equals(input.toRealPath()))throw new IOException("回放不存在或不是直接的普通文件");
                Path film=out.resolve(id+".mp4");if(Files.exists(film,NOFOLLOW_LINKS))throw new IOException("该任务的成片已存在，不覆盖原文件");
                stage="准备回放工作副本";
                Path folder=work.resolve(id);Files.createDirectory(folder);Files.write(folder.resolve(".director-owner"),id.getBytes(StandardCharsets.US_ASCII),StandardOpenOption.CREATE_NEW);
                Path copy=folder.resolve("scene.mcpr");String name=Archive.prepare(input,copy,j,new Archive.Stop(){
                    long lastMs;public boolean now(){return cancelled(id);}
                    public void progress(long n,long size)throws IOException{long now=System.currentTimeMillis();if(now-lastMs>=1750){lastMs=now;
                        info(id,"preparing","正在复制已封档录像。",Json.obj("copiedBytes",n,"sourceBytes",size));}}
                });
                int duration=Archive.duration(copy,name,j.fps);
                long estimate=128L*1024*1024+(long)(j.mbps*125000.0*(duration/1000.0)*1.25);
                if(Files.getFileStore(folder).getUsableSpace()<estimate)throw new IOException("剩余空间低于本镜头预计编码用量");
                if(cancelled(id))throw new InterruptedIOException("准备期间已取消");
                info(id,"preparing","镜头已就绪，等待已启用的游戏主菜单。",Json.obj("durationMs",duration));
                return new Ticket(j,folder,ff,name,duration);
            }catch(Exception e){terminal(id,e,stage);}
        }
        return null;
    }
    boolean start(Ticket t)throws IOException{
        String id=t.spec.id;if(cancelled(id)){terminal(id,new InterruptedIOException("已取消"));return false;}
        if(!armed())return false;info(id,"preparing","正在打开回放，等待游戏正常载入世界与摄像机。",Json.obj("durationMs",t.duration));return true;
    }
    void success(Ticket t)throws Exception{
        String id=t.spec.id;if(cancelled(id)){terminal(id,new InterruptedIOException("已取消，未发布该镜头"));return;}
        t.stage="校验成片";Map<String,Object> proof=Media.verify(t.media,t.film,t.spec,t.duration);
        if(cancelled(id)){terminal(id,new InterruptedIOException("验收期间已取消，未发布"));return;}
        Path target=out.resolve(id+".mp4");if(Files.exists(target,NOFOLLOW_LINKS))throw new IOException("输出已存在，拒绝覆盖");
        t.stage="发布成片";onSharing(()->Files.move(t.film,target));t.stage="写入任务状态";
        Map<String,Object> details=Json.obj("output","replay_videos/chronicle/"+id+".mp4","video",proof);
        String msg="已核对 MP4 的 H.264 视频轨、尺寸、时长和帧数。";
        if(!t.warning.isEmpty()){
            details.put("visualWarning",t.warning);
            msg+="terrain_probe_unavailable".equals(t.warning)?" 未能检测区块网格队列；请查看首、中、末帧。":
                 "terrain_no_visible_geometry".equals(t.warning)?" 预热时无可见区块几何；请先查看首帧是否为空画面。":
                 " 区块网格预热未完全稳定；请先查看首、中、末帧。";
        }
        info(id,"succeeded",msg,details);
        // Proof and terminal status have committed. A cleanup error must never turn a verified success into failure.
        try{retire(id);}catch(IOException cleanup){System.err.println("[Chronicle Director] Completed export; cleanup will be retried on restart.");}
    }
    void abandon(Ticket t,Exception e)throws IOException{terminal(t.spec.id,e,t.stage);}
    private void terminal(String id,Exception e)throws IOException{terminal(id,e,"处理任务");}
    private String location(IOException err){
        if(!(err instanceof FileSystemException))return "文件";
        String file=((FileSystemException)err).getFile();
        if(file==null)return "文件";
        try{Path p=Paths.get(file).toAbsolutePath().normalize();
            if(p.startsWith(status)||p.equals(root.resolve("client.json")))return "状态文件";
            if(p.startsWith(work))return "作业工作副本";
            if(p.startsWith(out))return "成片输出目录";
            if(p.startsWith(instance.resolve("replay_recordings")))return "原录像";
            if(p.startsWith(root))return "队列目录";
        }catch(InvalidPathException ignored){}
        return "本地文件";
    }
    private void terminal(String id,Exception e,String stage)throws IOException{
        boolean c=e instanceof InterruptedIOException||cancelled(id);String m=e.getMessage();
        String code="job_failed";
        IOException denied=null;
        for(Throwable cause=e;cause!=null;cause=cause.getCause())if(cause instanceof IOException && sharing((IOException)cause)){denied=(IOException)cause;break;}
        if(denied!=null){code="file_access_denied";m=stage+"："+location(denied)+"被拒绝访问。请关闭占用该文件的程序，确认实例目录可读写后再试。";}
        else if(e instanceof StartupGate.Failure){code=((StartupGate.Failure)e).code;}
        else if(e instanceof NoSuchFileException){code="missing_local_file";m="指定回放或其本地工作文件不存在。请刷新录像列表后重新提交。";}
        else if(m!=null){
            if(m.startsWith("Recording/client mod mismatch")){code="mod_mismatch";m="回放录制时的模组缺失或版本不同。请使用录制时的 GTNH 实例与模组组合。";}
            else if(m.contains("restart the client")||m.contains("client restart")){code="restart_required";m="ReplayMod 原生渲染器未能完整恢复。请先重启游戏，再重试此镜头。";}
            else if(m.contains("interrupted by another screen")||m.contains("closed or changed during startup")){code="startup_interrupted";m="回放启动期间已关闭或切换界面，未开始渲染。请返回主菜单后重新提交。";}
            else if(m.startsWith("早于回放世界就绪时间")){code="shot_before_world_ready";}
            else if(m.contains("startup window")){code="world_not_loaded";m="回放在可用启动时间内没有载入世界和玩家。请先手动确认该回放能在本实例打开。";}
            else if(m.contains("incompatible render settings")){code="render_incompatible";m="ReplayMod 报告当前渲染设置不兼容。请在游戏中验证同一光影与最低画质预设能否导出。";}
            else if(m.contains("FFmpeg did not finish")||m.contains("usable MP4")){code="encoder_failed";m="FFmpeg 未正常完成编码。请检查可用空间与配套本地编码器。";}
            else if(m.contains("already open")||m.contains("idle main menu")||m.contains("Exit the current world")){code="client_not_idle";m="游戏不是空闲主菜单。请关闭手动回放或退出世界，再重试。";}
            else if(m.contains("not initialized")){code="replay_not_ready";m="ReplayMod 尚未初始化。请等待游戏进入主菜单后重试。";}
            else if(m.contains("sample")||m.contains("interpolated")){code="trajectory_invalid";m="轨迹的实际插值在某帧无效或超出范围。请调低旋转或修改相邻关键帧后预览。";}
        }
        // Never echo arbitrary game/replay packet data, FFmpeg command lines or connection details.
        boolean own=!"job_failed".equals(code)||e.getClass()==IOException.class||e instanceof IllegalArgumentException||e instanceof InterruptedIOException;
        if(!own||m==null||m.isEmpty()||m.length()>180||m.contains("://")||m.indexOf('\\')>=0||m.indexOf('/')>=0||m.contains("\n"))m="请检查回放、镜头预设、FFmpeg 和可用空间（"+e.getClass().getSimpleName()+"）";
        Map<String,Object> details=Json.obj("code",c?"cancelled":code);
        if(!c&&e instanceof StartupGate.Failure)details.put("startup",((StartupGate.Failure)e).diagnostic);
        info(id,c?"cancelled":"failed",c?"任务已取消；未发布不完整的视频。":m,details);retire(id);
    }
    void retire(String id)throws IOException{
        Path req=running.resolve(id+".json"),past=history.resolve(id+".json");
        // Keep the running receipt until private cleanup is complete, so recovery can try again.
        Files.deleteIfExists(cancel.resolve(id+".cancel"));
        Path f=work.resolve(id);
        if(Files.isDirectory(f,NOFOLLOW_LINKS)&&f.equals(f.toRealPath())){
        Path mark=f.resolve(".director-owner");if(Files.isRegularFile(mark,NOFOLLOW_LINKS)&&read(mark,64).equals(id)){
        Files.walkFileTree(f,new SimpleFileVisitor<Path>(){
            @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{if(!p.equals(mark))onSharing(()->Files.deleteIfExists(p));return FileVisitResult.CONTINUE;}
            @Override public FileVisitResult preVisitDirectory(Path p,BasicFileAttributes a)throws IOException{if(!p.toRealPath().startsWith(f))throw new IOException("拒绝跨越工作的副本目录");return FileVisitResult.CONTINUE;}
            @Override public FileVisitResult postVisitDirectory(Path p,IOException e)throws IOException{if(e!=null)throw e;if(!p.equals(f))onSharing(()->Files.deleteIfExists(p));return FileVisitResult.CONTINUE;}
        });
        onSharing(()->Files.deleteIfExists(mark));onSharing(()->Files.deleteIfExists(f));}}
        if(Files.exists(req,NOFOLLOW_LINKS)&&!Files.exists(past,NOFOLLOW_LINKS))onSharing(()->Files.move(req,past));
    }
    @Override public void close()throws IOException{try{if(lock.isValid())lock.release();}finally{lockFile.close();}}
}
