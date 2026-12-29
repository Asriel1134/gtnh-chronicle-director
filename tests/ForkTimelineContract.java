package cn.gtnh.chronicle.director;

import com.replaymod.simplepathing.SPTimeline;
import com.replaymod.replaystudio.pathing.path.Timeline;
import com.replaymod.replaystudio.pathing.path.Path;
import com.replaymod.replaystudio.pathing.serialize.TimelineSerialization;
import com.replaymod.pathing.properties.CameraProperties;
import com.replaymod.pathing.properties.TimestampProperty;
import com.replaymod.lib.org.apache.commons.lang3.tuple.Triple;
import java.util.*;
import java.io.*;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;
import java.lang.reflect.*;
import com.replaymod.replaystudio.studio.ReplayStudio;
import com.replaymod.replaystudio.replay.ZipReplayFile;

/** Runs external, official pinned ReplayMod classes, never substitute fake interpolation. */
public final class ForkTimelineContract {
    static final String ID="00000000-0000-4000-8000-000000000001";
    static int count=0;
    static final double[][] POS={{0,64,0},{10,66,0},{14,65,8},{3,69,14}};
    static final double[][] ROT={{170,10,0},{190,0,3},{215,-15,4},{230,-5,9}};
    static final int[] TIMES={0,1000,2500,4000};
    static void check(boolean good,String why){if(!good)throw new AssertionError(why);count++;}
    static boolean near(double a,double b){return Math.abs(a-b)<0.005;}
    static boolean rotationNear(double a,double b){return Math.abs(Math.IEEEremainder(a-b,360))<0.005;}
    static List<Object> vec(double[] v){return Arrays.<Object>asList(v[0],v[1],v[2]);}
    static JobSpec job(String interpolation){
        String name="source.mcpr";
        List<Object> keys=new ArrayList<Object>();
        for(int i=0;i<TIMES.length;i++)keys.add(Json.obj("t",TIMES[i],"replayMs",12000+TIMES[i]*2,"position",vec(POS[i]),"rotation",vec(ROT[i])));
        Map<String,Object> spec=Json.obj("schema",1,"id",ID,"replay",name,"keyframes",keys,"render",Json.obj("width",1280,"height",720,"fps",30,"mbps",8));
        if(!"linear".equals(interpolation))spec.put("interpolation",interpolation);
        return JobSpec.parse(Json.write(spec),ID);
    }
    static void verify(Timeline tl,String mode)throws Exception{
        check(tl.getPaths().size()==2,"two tracks");
        for(Path path:tl.getPaths()){check(path.getKeyframes().size()==4,"4 keyframes");path.updateAll();}
        for(int i=0;i<TIMES.length;i++) {
            long t=TIMES[i];
            check(tl.getValue(TimestampProperty.PROPERTY,t).get()==12000+t*2,"exact replay time at keyframe "+t);
            Triple<Double,Double,Double> p=tl.getValue(CameraProperties.POSITION,t).get();
            check(near(p.getLeft(),POS[i][0])&&near(p.getMiddle(),POS[i][1])&&near(p.getRight(),POS[i][2]),"exact camera keyframe "+t+" / "+mode+" got "+p);
            Triple<Float,Float,Float> r=tl.getValue(CameraProperties.ROTATION,t).get();
            check(rotationNear(r.getLeft(),ROT[i][0])&&rotationNear(r.getMiddle(),ROT[i][1])&&rotationNear(r.getRight(),ROT[i][2]),"exact YPR at keyframe "+t+"/"+mode+" got "+r);
        }
        for(long t=0;t<=4000;t+=50){
            check(tl.getValue(TimestampProperty.PROPERTY,t).get()==12000+t*2,"linear replay timestamp even during spline "+t+"/"+mode);
            Triple<Double,Double,Double> p=tl.getValue(CameraProperties.POSITION,t).get();
            Triple<Float,Float,Float> r=tl.getValue(CameraProperties.ROTATION,t).get();
            check(Double.isFinite(p.getLeft())&&Double.isFinite(p.getMiddle())&&Double.isFinite(p.getRight())&&Float.isFinite(r.getLeft())&&Float.isFinite(r.getMiddle())&&Float.isFinite(r.getRight()),"finite six-axis sample t="+t+"/"+mode);
        }
        Triple<Double,Double,Double> midpoint =tl.getValue(CameraProperties.POSITION,500).get();
        Triple<Float,Float,Float> angle =tl.getValue(CameraProperties.ROTATION,500).get();
        if("linear".equals(mode)){
            check(near(midpoint.getLeft(),5)&&near(midpoint.getMiddle(),65)&&near(midpoint.getRight(),0),"linear midpoint exact");
            check(rotationNear(angle.getLeft(),180)&&rotationNear(angle.getMiddle(),5)&&rotationNear(angle.getRight(),1.5),"yaw crossing 180 is continuous");
        }else{
            check(!near(midpoint.getLeft(),5)||!near(midpoint.getMiddle(),65)||!near(midpoint.getRight(),0),"real nonlinear position interpolation differs from linear");
        }
        System.out.println(mode+" midpoint "+midpoint+" / "+angle);
    }
    static int verifyAdapter(Timeline timeline)throws Exception{
        Method validate=ReplayAdapter.class.getDeclaredMethod("validateTimeline",Class.class,Object.class,int.class,int.class,ReplayAdapter.Watch.class);
        validate.setAccessible(true);
        try{return (Integer)validate.invoke(null,Timeline.class,timeline,30000,30,new ReplayAdapter.Watch() {
            public boolean cancelled(){return false;}
            public void progress(int done,int total){}
        });}catch(InvocationTargetException error){throw new RuntimeException("actual adapter timeline validation rejected",error.getCause());}
    }
    static void rejectOvershoot(TimelineSerialization codec,boolean pitch)throws Exception{
        List<Object> data=job("cubic-spline").timeline();
        List<?> camera=Json.list(Json.map(data.get(1)).get("keyframes"));
        for(int n=0;n<4;n++){
            Map<String,Object> props=Json.map(Json.map(camera.get(n)).get("properties"));
            double peak=n==1||n==2?30000000.0:29999990.0;
            if(!pitch)props.put("camera:position",Arrays.<Object>asList(peak,64+n,0));
            else props.put("camera:rotation",Arrays.<Object>asList(0,n==1||n==2?90:70,0));
        }
        // Each original keyframe is individually legal; the sampled cubic may not be.
        check(Archive.validate(data,30000,30)==4000,"static points valid before spline overshoot");
        Timeline decoded=codec.deserialize(Json.write(Json.obj("overshoot",data))).get("overshoot");
        boolean rejected=false;
        try{verifyAdapter(decoded);}
        catch(RuntimeException ex){
            Throwable reason=ex.getCause();
            rejected=reason instanceof IOException && reason.getMessage().contains(pitch?"pitch":"coordinate");
        }
        check(rejected,pitch?"real sampled cubic pitch overshoot rejected":"real sampled cubic coordinate overshoot rejected");
    }
    static void zipPut(ZipOutputStream out,String key,String value)throws IOException{
        out.putNextEntry(new ZipEntry(key));
        out.write(value.getBytes(StandardCharsets.UTF_8));out.closeEntry();
    }
    static void stagedPreset(TimelineSerialization codec)throws Exception{
        java.nio.file.Path tmp=Files.createTempDirectory("director-stage-fork-");
        try{
            java.nio.file.Path source=tmp.resolve("source.mcpr");
            java.nio.file.Path copy=tmp.resolve("scene.mcpr");
            byte[] packetFixture=new byte[8];
            // Dummy packet payload is deliberately never decoded. This tests real archive import only.
            String timeline=Json.write(Json.obj("Valid named",job("catmull-rom-spline").timeline(),"Invalid unrelated",Json.obj("unsupported",true)));
            try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(source))){
                zipPut(out,"metaData.json","{\"duration\":30000,\"fileFormat\":\"MCPR\",\"fileFormatVersion\":14,\"protocol\":5,\"mcversion\":\"1.7.10\"}");
                out.putNextEntry(new ZipEntry("recording.tmcpr"));out.write(packetFixture);out.closeEntry();
                zipPut(out,"timelines.json",timeline);
            }
            byte[] before=Files.readAllBytes(source);
            String spec=Json.write(Json.obj("schema",1,"id",ID,"replay","source.mcpr","preset","Valid named","render",Json.obj("width",1280,"height",720,"fps",30,"mbps",8)));
            String name=Archive.prepare(source,copy,JobSpec.parse(spec,ID));
            ZipReplayFile replay=new ZipReplayFile(new ReplayStudio(),copy.toFile(),copy.toFile(),tmp.resolve("isolated.cache").toFile());
            try{
                Map<String,Timeline> imported=replay.getTimelines(new SPTimeline());
                check(imported.size()==1 && imported.containsKey(name),"official ReplayFile loads exactly intended staged named preset");
                check(replay.getMetaData().getDuration()==30000,"official ReplayFile loads source duration");
                check(verifyAdapter(imported.get(name))==120,"actual adapter accepts staged named path for all 120 output frames");
            }finally{replay.close();}
            check(Arrays.equals(before,Files.readAllBytes(source)),"official ReplayFile close leaves archive original unchanged");
            Files.deleteIfExists(copy);
            copy=tmp.resolve("explicit.mcpr");
            name=Archive.prepare(source,copy,job("cubic-spline"));
            replay=new ZipReplayFile(new ReplayStudio(),copy.toFile(),copy.toFile(),tmp.resolve("explicit.cache").toFile());
            try{
                Map<String,Timeline> imported=replay.getTimelines(new SPTimeline());
                check(imported.size()==1 && imported.containsKey(name),"actual explicit camera timeline loads");
                check(verifyAdapter(imported.get(name))==120,"actual adapter accepts explicit path for all 120 frames");
            }finally{replay.close();}
            check(Arrays.equals(before,Files.readAllBytes(source)),"explicit official close leaves archive original unchanged");
        }finally {
            java.util.List<java.nio.file.Path> files=new ArrayList<>();
            try(java.util.stream.Stream<java.nio.file.Path> stream=Files.walk(tmp)){stream.forEach(files::add);}
            files.sort(java.util.Comparator.reverseOrder());
            for(java.nio.file.Path f:files)Files.deleteIfExists(f);
        }
    }
    static void actualGuiPreset(TimelineSerialization codec)throws Exception{
        SPTimeline created=new SPTimeline();
        created.setDefaultInterpolatorType(com.replaymod.simplepathing.InterpolatorType.LINEAR);
        for(int i=0;i<TIMES.length;i++){
            created.addTimeKeyframe(TIMES[i],12000+TIMES[i]*2);
            double[] p=POS[i],r=ROT[i];
            created.addPositionKeyframe(TIMES[i],p[0],p[1],p[2],(float)r[0],(float)r[1],(float)r[2],-1);
        }
        created.setInterpolator(TIMES[1],new com.replaymod.replaystudio.pathing.interpolation.CubicSplineInterpolator());
        String actual=codec.serialize(Collections.singletonMap("GUI explicit interpolation",created.getTimeline()));
        check(actual.contains("\"interpolationFixed\": null")||actual.contains("\"interpolationFixed\":null"),"GUI generated fixed metadata");
        // Decode by bridge archive validator, then roundtrip with the exact external fork.
        Object preset=Json.map(Json.parse(actual)).get("GUI explicit interpolation");
        check(Archive.validate(preset,30000,30)==4000,"actual GUI-generated mixed interpolation accepted");
        Timeline decoded=codec.deserialize(actual).get("GUI explicit interpolation");
        for(Path p:decoded.getPaths())p.updateAll();
        check(decoded.getValue(TimestampProperty.PROPERTY,1750).get()==15500,"real GUI path time correct");
        System.out.println("GUI preset actual structure: "+actual);
    }
    public static void main(String[] args)throws Exception{
        TimelineSerialization codec=new TimelineSerialization(new SPTimeline(),null);
        for(String mode:args.length==0?new String[]{"linear","cubic-spline","catmull-rom-spline"}:args){
            Map<String,Timeline> decoded=codec.deserialize(Json.write(Json.obj("Director fixture",job(mode).timeline())));
            Timeline tl=decoded.get("Director fixture");
            check(tl!=null,"official parser accepts bridge payload "+mode);
            verify(tl,mode);
            check(verifyAdapter(tl)==120,"actual adapter validates every output sample "+mode);
            Map<String,Timeline> again=codec.deserialize(codec.serialize(decoded));
            verify(again.get("Director fixture"),mode);
        }
        actualGuiPreset(codec);
        stagedPreset(codec);
        rejectOvershoot(codec,false);
        rejectOvershoot(codec,true);
        System.out.println("official fork timeline checks: "+count);
    }
}
