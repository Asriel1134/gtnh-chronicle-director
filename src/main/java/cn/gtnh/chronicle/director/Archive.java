package cn.gtnh.chronicle.director;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Validates a closed archive, then works only on a dedicated copy. Never passes the original to ReplayMod. */
final class Archive {
    static final long GIB=1024L*1024L*1024L;
    static final long MAX_SOURCE=8*GIB,MAX_TOTAL=64*GIB;
    static final int MAX_JSON=8*1024*1024;
    interface Stop {boolean now(); default void progress(long n,long size)throws IOException{}}
    static String utf(InputStream in,int limit)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];for(int n;(n=in.read(b))!=-1;){if(out.size()+n>limit)throw new IOException("JSON 超过大小上限");out.write(b,0,n);}
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out.toByteArray())).toString();
    }
    static String prepare(Path input,Path copy,JobSpec job)throws Exception{return prepare(input,copy,job,()->false);}
    static String prepare(Path input,Path copy,JobSpec job,Stop stop)throws Exception{
        if(!Files.isRegularFile(input,NOFOLLOW_LINKS)||Files.isSymbolicLink(input)||!JobSpec.replayOk(input.getFileName().toString()))throw new IOException("找不到已封档的回放，或它不是普通文件");
        for(String suffix:Arrays.asList(".tmp",".raw",".recording"))if(Files.exists(input.resolveSibling(input.getFileName().toString()+suffix),NOFOLLOW_LINKS))throw new IOException("检测到回放写入或恢复副本，请等待封档");
        BasicFileAttributes a=Files.readAttributes(input,BasicFileAttributes.class,NOFOLLOW_LINKS);
        if(a.size()<=0||a.size()>MAX_SOURCE)throw new IOException("单个回放须小于等于 8 GiB，且不能为空");
        if(Files.exists(copy,NOFOLLOW_LINKS))throw new IOException("工作副本已存在，不覆盖");
        long needed=(2*a.size())+64L*1024*1024;
        if(Files.getFileStore(copy.getParent()).getUsableSpace()<needed)throw new IOException("空间不足：需容纳回放副本及写时间轴的临时空间");
        try(InputStream in=Files.newInputStream(input,NOFOLLOW_LINKS);OutputStream out=Files.newOutputStream(copy,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            byte[] buf=new byte[256*1024];long count=0;for(int n;(n=in.read(buf))!=-1;){if(stop.now())throw new InterruptedIOException("准备副本已取消");count+=n;if(count>a.size())throw new IOException("回放仍在写入，请等待封档");out.write(buf,0,n);stop.progress(count,a.size());}
            if(count!=a.size())throw new IOException("回放长度已变，请重新提交");
        }
        BasicFileAttributes b=Files.readAttributes(input,BasicFileAttributes.class,NOFOLLOW_LINKS);
        if(b.size()!=a.size()||!a.lastModifiedTime().equals(b.lastModifiedTime())||!Objects.equals(a.fileKey(),b.fileKey()))throw new IOException("回放复制期间发生变化，未打开原件");
        String name=(job.preset==null?"ChronicleDirector-"+job.id:job.preset);Object selected;
        try(ZipFile zip=new ZipFile(copy.toFile())){
            if(zip.size()>12000)throw new IOException("回放条目过多");
            Set<String> seen=new HashSet<String>();long total=0;
            for(Enumeration<? extends ZipEntry> entries=zip.entries();entries.hasMoreElements();){ZipEntry e=entries.nextElement();String s=e.getName();
                if(s.length()>512||s.startsWith("/")||s.contains("\\")||s.indexOf(':')>=0||Arrays.asList(s.split("/",-1)).contains("..")||!seen.add(s))throw new IOException("回放含不安全或重复的条目");
                long len=e.getSize();if(len<0||len>MAX_TOTAL-total)throw new IOException("回放数据超过安全上限");total+=len;
            }
            ZipEntry packets=zip.getEntry("recording.tmcpr");if(packets==null||packets.isDirectory()||packets.getSize()<8)throw new IOException("缺少完整的 recording.tmcpr 包记录");
            Map<String,Object> meta=Json.map(read(zip,"metaData.json",1024*1024));int dur=Json.integer(meta.get("duration"),1,Integer.MAX_VALUE,"回放 duration");
            if(job.preset!=null){
                Map<String,Object> timelines=Json.map(read(zip,"timelines.json",MAX_JSON));selected=timelines.get(name);if(selected==null)throw new IOException("回放没有该命名预设，请用目录命令检查");
            }else selected=job.timeline();
            validate(selected,dur,job.fps);
        }
        if(stop.now())throw new InterruptedIOException("已取消");
        {
            // Replace the timelines in the COPY, not the archive path selected by the user.
            URI uri=URI.create("jar:"+copy.toUri().toASCIIString());
            try(FileSystem fs=FileSystems.newFileSystem(uri,Collections.<String,Object>emptyMap())){
                Files.write(fs.getPath("/timelines.json"), Json.write(Json.obj(name,selected)).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
            }
            try(ZipFile z=new ZipFile(copy.toFile())){if(!Json.map(read(z,"timelines.json",MAX_JSON)).containsKey(name))throw new IOException("写入的镜头时间轴未能复读");}
        }
        return name;
    }
    static int duration(Path copy,String name,int fps)throws IOException{
        try(ZipFile z=new ZipFile(copy.toFile())){int max=Json.integer(Json.map(read(z,"metaData.json",1024*1024)).get("duration"),1,Integer.MAX_VALUE,"duration");return validate(Json.map(read(z,"timelines.json",MAX_JSON)).get(name),max,fps);}
    }
    private static Object read(ZipFile z,String name,int limit)throws IOException{
        ZipEntry e=z.getEntry(name);if(e==null||e.isDirectory()||e.getSize()<1||e.getSize()>limit)throw new IOException("缺少或无法读取 "+name);
        try(InputStream in=z.getInputStream(e)){return Json.parse(utf(in,limit));}
    }
    static int validate(Object selected,int dur,int fps){
        List<?> paths=Json.list(selected);if(paths.size()!=2)throw new IllegalArgumentException("预设须包含回放时间轨与自由摄像机位置轨");
        int end=-1;
        for(int track=0;track<2;track++){Map<String,Object> p=Json.map(paths.get(track));
            List<?> fs=Json.list(p.get("keyframes")),segments=Json.list(p.get("segments")),inter=Json.list(p.get("interpolators"));
            if(fs.size()<2||fs.size()>JobSpec.MAX_FRAMES||segments.size()!=fs.size()-1||inter.isEmpty()||inter.size()>fs.size())throw new IllegalArgumentException("预设缺少关键帧或有效的连续插值段");
            Set<String> expected=new HashSet<String>(track==0?Arrays.asList("timestamp"):Arrays.asList("camera:position","camera:rotation"));
            for(Object i:inter){Map<String,Object> conf=Json.map(i);Json.fields(conf,"type","properties");List<?> props=Json.list(conf.get("properties"));
                Set<Object> iprops=new HashSet<Object>(props);boolean unique=iprops.size()==props.size();if(track==1)iprops.remove("interpolationFixed");
                if(!unique||!expected.equals(iprops))throw new IllegalArgumentException("预设包含未支持的插值属性");
                Object type=conf.get("type");boolean valid="linear".equals(type)||(track==1&&"cubic-spline".equals(type));
                if(track==1&&type instanceof Map){Map<String,Object> typ=Json.map(type);Json.fields(typ,"type","alpha");Object a=typ.get("alpha");double alpha=a instanceof Number?((Number)a).doubleValue():Double.NaN;
                    valid="catmull-rom-spline".equals(typ.get("type"))&&Double.isFinite(alpha)&&alpha>=0&&alpha<=1;}
                if(!valid)throw new IllegalArgumentException("不支持该预设插值，时间轨须使用线性插值");
            }
            for(Object seg:segments)Json.integer(seg,0,inter.size()-1,"segments 插值索引");
            int last=-1,rt=-1;
            for(Object val:fs){Map<String,Object> k=Json.map(val),pr=Json.map(k.get("properties"));
                Set<String> kp=new HashSet<String>(pr.keySet());if(track==1&&pr.containsKey("interpolationFixed")&&pr.get("interpolationFixed")==null)kp.remove("interpolationFixed");
                if(!expected.equals(kp))throw new IllegalArgumentException("预设含缺失或未知关键帧属性");
                int t=Json.integer(k.get("time"),0,JobSpec.MAX_TIME,"预设时间");
                if((last<0&&t!=0)||t<=last)throw new IllegalArgumentException("预设的两个轨道均需从 0 严格递增");
                if(track==0){int ts=Json.integer(pr.get("timestamp"),0,dur,"回放时间超出文件时长");if(ts<rt)throw new IllegalArgumentException("不支持倒放");rt=ts;}
                else{if(pr.containsKey("spectate")||pr.containsKey("camera:spectate"))throw new IllegalArgumentException("目前只接受自由摄像机轨迹");
                    JobSpec.checkVec(pr.get("camera:position"),false);JobSpec.checkVec(pr.get("camera:rotation"),true);}
                last=t;
            }
            if(end>=0&&end!=last)throw new IllegalArgumentException("回放时间轨与摄像机轨时长不同"); end=last;
        }
        if((long)end*fps<1000)throw new IllegalArgumentException("不足一帧的预设");return end;
    }
}
