package cn.gtnh.chronicle.director;

import java.util.*;

final class JobSpec {
    static final int MAX_TIME=600000, MAX_FRAMES=2048;
    final String id,replay,preset,label,interpolation;
    final int width,height,fps,mbps;
    final boolean gameAudio;
    final List<?> frames;
    private JobSpec(String id,String replay,String preset,String label,int w,int h,int fps,int mbps,List<?> f,String interpolation,boolean gameAudio){
        this.id=id;this.replay=replay;this.preset=preset;this.label=label;this.width=w;this.height=h;this.fps=fps;this.mbps=mbps;frames=f;this.interpolation=interpolation;this.gameAudio=gameAudio;
    }
    static boolean idOk(String id){return id!=null&&id.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");}
    static boolean replayOk(String name){
        String s=name.toLowerCase(Locale.ROOT);
        return s.endsWith(".mcpr")&&!s.endsWith(".mcpr.mcpr")&&!s.startsWith(".")&&!s.startsWith("~")
            &&s.indexOf('/')<0&&s.indexOf('\\')<0&&!s.matches(".*[:*?\"<>|].*")
            &&!s.matches("^(?:con|prn|aux|nul|conin\\$|conout\\$|com[1-9¹²³]|lpt[1-9¹²³])(?:\\..*)?$");
    }
    static JobSpec parse(String json,String expectedId){
        Map<String,Object> o=Json.map(Json.parse(json));
        Json.fields(o,"schema","id","replay","preset","keyframes","label","render","interpolation");
        Json.integer(o.get("schema"),1,1,"schema");
        String id=Json.string(o.get("id"),"id",36);if(!id.equals(expectedId)||!idOk(id))throw new IllegalArgumentException("作业 ID 与文件名不一致或不是 UUIDv4");
        String replay=Json.string(o.get("replay"),"replay",240);if(!replayOk(replay))throw new IllegalArgumentException("仅接受 replay_recordings 根目录下的已封档 .mcpr 文件名");
        if(o.containsKey("keyframes")==o.containsKey("preset"))throw new IllegalArgumentException("预设和显式关键帧必须二选一");
        String preset=o.containsKey("preset")?Json.string(o.get("preset"),"preset",128):null;
        String label=o.containsKey("label")?Json.string(o.get("label"),"label",128):"";
        Map<String,Object> r=Json.map(o.get("render"));Json.fields(r,"width","height","fps","mbps","audio");
        String audio=r.containsKey("audio")?Json.string(r.get("audio"),"audio",8):"off";
        if(!audio.equals("off")&&!audio.equals("game"))throw new IllegalArgumentException("声音模式只能是 off 或 game");
        int w=Json.integer(r.get("width"),320,3840,"width"),h=Json.integer(r.get("height"),180,2160,"height"),
            fps=Json.integer(r.get("fps"),24,60,"fps"),mbps=Json.integer(r.get("mbps"),1,100,"mbps");
        if(w%2!=0||h%2!=0||!Arrays.asList(24,25,30,48,50,60).contains(fps))throw new IllegalArgumentException("编码尺寸须为偶数，帧率须为 24/25/30/48/50/60");
        String ip=o.containsKey("interpolation")?Json.string(o.get("interpolation"),"interpolation",32):"linear";
        if((preset!=null&&o.containsKey("interpolation"))||!Arrays.asList("linear","cubic-spline","catmull-rom-spline").contains(ip))throw new IllegalArgumentException("插值只能用于显式关键帧，支持 linear、cubic-spline、catmull-rom-spline");
        List<?> f=null;if(preset==null){
            f=Json.list(o.get("keyframes"));if(f.size()<2||f.size()>MAX_FRAMES)throw new IllegalArgumentException("每个镜头须有 2–2048 个关键帧");
            boolean smooth=!"linear".equals(ip);if(smooth&&f.size()<4)throw new IllegalArgumentException("曲线插值至少需要四个不同机位");
            List<?> lastPos=null;int previous=-1, lastReplay=-1;
            for(Object item:f){Map<String,Object> k=Json.map(item);Json.fields(k,"t","replayMs","position","rotation");
                int t=Json.integer(k.get("t"),0,MAX_TIME,"t"),rt=Json.integer(k.get("replayMs"),0,Integer.MAX_VALUE,"replayMs");
                if((previous<0&&t!=0)||t<=previous||rt<lastReplay)throw new IllegalArgumentException("镜头时间须从 0 递增，回放时间不能倒退");
                checkVec(k.get("position"),false);checkVec(k.get("rotation"),true);
                List<?> pp=Json.list(k.get("position"));if(smooth&&lastPos!=null){boolean same=true;for(int n=0;n<3;n++)same &= ((Number)pp.get(n)).doubleValue()==((Number)lastPos.get(n)).doubleValue();if(same)throw new IllegalArgumentException("相邻曲线机位不能重合");}lastPos=pp;previous=t;lastReplay=rt;
            }
            if((long)previous*fps<1000)throw new IllegalArgumentException("镜头短于一帧");
        }
        return new JobSpec(id,replay,preset,label,w,h,fps,mbps,f,ip,"game".equals(audio));
    }
    static void checkVec(Object value,boolean rot){
        List<?> a=Json.list(value);if(a.size()!=3)throw new IllegalArgumentException("坐标或旋转必须有三个分量");
        for(int i=0;i<3;i++){Object n=a.get(i);if(!(n instanceof Number))throw new IllegalArgumentException("坐标/旋转不是数字");double d=((Number)n).doubleValue();
            double max=rot?(i==1?90:36000):(i==1?4096:30000000);
            if(!Double.isFinite(d)||Math.abs(d)>max)throw new IllegalArgumentException("坐标或旋转超出允许区间");}
    }
    List<Object> timeline(){
        List<Object> ts=new ArrayList<Object>(),cs=new ArrayList<Object>(),segments=new ArrayList<Object>();
        for(Object k:frames){Map<String,Object> f=Json.map(k);ts.add(Json.obj("time",f.get("t"),"properties",Json.obj("timestamp",f.get("replayMs"))));
            cs.add(Json.obj("time",f.get("t"),"properties",Json.obj("camera:position",f.get("position"),"camera:rotation",f.get("rotation"))));if(ts.size()>1)segments.add(0);}
        return Arrays.<Object>asList(path(ts,segments,Arrays.asList("timestamp"),"linear"),path(cs,segments,Arrays.asList("camera:position","camera:rotation"),"catmull-rom-spline".equals(interpolation)?Json.obj("type",interpolation,"alpha",0.5):interpolation));
    }
    private static Map<String,Object> path(List<Object> f,List<Object> seg,List<String> p,Object interpolation){
        return Json.obj("keyframes",f,"segments",seg,"interpolators",Collections.singletonList(Json.obj("type",interpolation,"properties",p)));
    }
}
