package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/**
 * Contract fixtures only: these archives contain dummy packet bytes and must
 * never be used to claim that Minecraft playback or GPU rendering succeeded.
 */
public final class BridgeContract {
    static final String ID = "00000000-0000-4000-8000-000000000001";
    static final String OTHER_ID = "00000000-0000-4000-8000-000000000002";
    static final int DURATION = 20000;
    private static int passed;
    interface Action { void run() throws Exception; }
    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        passed++;
    }
    static void reject(String what, Action action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IOException expected) {
            passed++;
            return;
        } catch (Exception ex) {
            throw new AssertionError(what + " wrong exception: " + ex, ex);
        }
        throw new AssertionError("unexpected acceptance: " + what);
    }
    static String spec(String payload) {
        return "{\"schema\":1,\"id\":\""+ID+"\",\"replay\":\"example.mcpr\","
              +payload+",\"render\":{\"width\":1280,\"height\":720,\"fps\":30,\"mbps\":8}}";
    }
    static String preset() { return spec("\"preset\":\"Travel\""); }
    static String keys() { return spec("\"keyframes\":["
              +"{\"t\":0,\"replayMs\":1000,\"position\":[1,65,1],\"rotation\":[170,0,0]},"
              +"{\"t\":3000,\"replayMs\":4000,\"position\":[2,65,1],\"rotation\":[190,-2,1]}]"); }
    static JobSpec parse(String s) { return JobSpec.parse(s, ID); }
    static void specTests() {
        JobSpec j = parse(keys());
        check(j.id.equals(ID) && j.replay.equals("example.mcpr"), "job identity");
        check(j.frames.size() == 2 && j.preset == null && j.width==1280 && j.height==720 && j.fps==30, "explicit fields");
        check(parse(preset()).preset.equals("Travel"),"named preset");
        check(parse(keys().replace("example.mcpr", "\\u6811\\u6797 01.mcpr")).replay.equals("树林 01.mcpr"), "Unicode Windows paths");
        check(parse(keys().replace("\"replayMs\":4000", "\"replayMs\":1000")).frames.size()==2, "freeze frame is legal");
        List<?> timeline = j.timeline();
        check(timeline.size()==2, "two timeline pathways");
        Map<String,Object> time = Json.map(timeline.get(0));
        Map<String,Object> camera = Json.map(timeline.get(1));
        check(Json.list(time.get("segments")).size()==1 && Json.list(camera.get("segments")).size()==1, "segment counts match frames");
        check(Json.write(camera).contains("\"camera:position\":[2,65,1]") && Json.write(camera).contains("\"camera:rotation\":[190,-2,1]"), "unwrapped yaw order");
        check(Json.write(time).contains("\"timestamp\":1000"), "timeline uses recorded milliseconds");
        reject("wrong UUID", ()->JobSpec.parse(keys(), OTHER_ID));
        reject("bad UUID", ()->JobSpec.parse(keys().replace(ID, ID.replace("-4000-", "-1000-")), ID.replace("-4000-", "-1000-")));
        reject("schema", ()->parse(keys().replace("\"schema\":1", "\"schema\":2")));
        reject("duplicate keys", ()->parse(keys().replace("\"schema\":1", "\"schema\":1,\"schema\":1")));
        reject("unknown key", ()->parse(keys().replace("\"schema\":1", "\"schema\":1,\"command\":\"anything\"")));
        reject("trailing content", ()->parse(keys()+"true"));
        reject("width odd", ()->parse(keys().replace("1280","1279")));
        reject("fps", ()->parse(keys().replace("\"fps\":30", "\"fps\":29")));
        reject("height large", ()->parse(keys().replace("\"height\":720", "\"height\":7200")));
        reject("bitrate negative", ()->parse(keys().replace("\"mbps\":8", "\"mbps\":-1")));
        reject("unknown interpolation",()->parse(keys().replace("\"schema\":1","\"schema\":1,\"interpolation\":\"unknown\"")));
        reject("named preset cannot override interpolation",()->parse(preset().replace("\"schema\":1","\"schema\":1,\"interpolation\":\"linear\"")));
        reject("smooth interpolation requires four points",()->parse(keys().replace("\"schema\":1","\"schema\":1,\"interpolation\":\"cubic-spline\"")));
        reject("both preset and explicit", ()->parse(keys().replace("\"keyframes\"", "\"preset\":\"Travel\",\"keyframes\"")));
        reject("empty preset", ()->parse(preset().replace("Travel"," ")));
        reject("starts nonzero", ()->parse(keys().replace("\"t\":0", "\"t\":1")));
        reject("duplicate time", ()->parse(keys().replace("\"t\":3000", "\"t\":0")));
        reject("time beyond 10 minutes", ()->parse(keys().replace("\"t\":3000", "\"t\":600001")));
        reject("time shorter than a video frame", ()->parse(keys().replace("\"t\":3000", "\"t\":1")));
        reject("negative replay position", ()->parse(keys().replace("\"replayMs\":1000", "\"replayMs\":-1")));
        reject("rewinding time", ()->parse(keys().replace("\"replayMs\":4000", "\"replayMs\":999")));
        reject("overflowed replay time", ()->parse(keys().replace("\"replayMs\":4000", "\"replayMs\":2147483648")));
        reject("fractional ms", ()->parse(keys().replace("\"replayMs\":4000", "\"replayMs\":1000.5")));
        reject("nan", ()->parse(keys().replace("\"position\":[2", "\"position\":[NaN")));
        reject("infinite position", ()->parse(keys().replace("\"position\":[2", "\"position\":[1e9999")));
        reject("coordinate array length", ()->parse(keys().replace("[2,65,1]", "[2,65]")));
        reject("invalid pitch", ()->parse(keys().replace("[190,-2,1]", "[190,-91,1]")));
        reject("coordinate out of range", ()->parse(keys().replace("[2,65,1]", "[30000001,65,1]")));
        reject("quoted coordinate", ()->parse(keys().replace("[2,65,1]", "[\"2\",65,1]")));
        for(String value: Arrays.asList("../example.mcpr", "recording/example.mcpr", "/root/a.mcpr", "C:\\\\games\\\\example.mcpr", "example.mcpr:stream.mcpr", "CON.mcpr", "CONIN$.mcpr", "LPT¹.mcpr", ".mcpr", "~test.mcpr", "example.mcpr.mcpr", "raw.tmp", "example.mcpr\\u0000")){
            reject("unsafe path "+value, ()->parse(keys().replace("example.mcpr", value)));
        }
    }
    static byte[] hash(Path path) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
    }
    static void zip(Path path, String timeline, String duration, boolean recording) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
            put(out, "metaData.json", "{\"singleplayer\":true,\"serverName\":\"fixture\",\"duration\":"+duration
                 +",\"date\":0,\"mcversion\":\"1.7.10\",\"fileFormat\":\"MCPR\",\"fileFormatVersion\":14,\"protocol\":5,\"generator\":\"fixture\"}");
            if (recording) put(out, "recording.tmcpr", "dummy-packet");
            if(timeline != null)put(out,"timelines.json",timeline);
        }
    }
    static void put(ZipOutputStream out,String key,String val) throws IOException {
        out.putNextEntry(new ZipEntry(key));
        out.write(val.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }
    static String read(ZipFile zip, String key) throws IOException {
        ZipEntry entry = zip.getEntry(key);
        if (entry==null)throw new FileNotFoundException(key);
        try(InputStream stream=zip.getInputStream(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buf=new byte[1024];
            int read;
            while((read=stream.read(buf))!=-1)out.write(buf,0,read);
            return out.toString("UTF-8");
        }
    }
    static void archiveTests(Path directory) throws Exception {
        // Named and explicit paths are staged in a separate tree.
        Path src=directory.resolve("example.mcpr");
        Path copy=directory.resolve("staged.mcpr");
        String timeline=Json.write(Json.obj("Travel",parse(keys()).timeline(),"Corrupt-unselected",Json.obj("invalid",true)));
        zip(src,timeline,Integer.toString(DURATION),true);
        byte[] before=hash(src);
        String returned=Archive.prepare(src,copy,parse(preset()));
        check(Arrays.equals(before,hash(src)), "named preset did not modify original archive");
        check("Travel".equals(returned), "named preset exists");
        try(ZipFile staged=new ZipFile(copy.toFile())) {
            Map<String,Object> isolated=Json.map(Json.parse(read(staged,"timelines.json")));
            check(isolated.containsKey(returned), "staged preset exists in staged archive");
            check(isolated.size()==1&&!isolated.containsKey("Corrupt-unselected"),"only selected timeline staged");
            check("dummy-packet".equals(read(staged,"recording.tmcpr")), "recorded packet bytes preserved");
        }
        Files.delete(copy);
        returned=Archive.prepare(src,copy,parse(keys()));
        check(Arrays.equals(before,hash(src)), "explicit preparation did not modify original archive");
        try(ZipFile staged=new ZipFile(copy.toFile())) {
            Map<String,Object> names=Json.map(Json.parse(read(staged,"timelines.json")));
            check(names.containsKey(returned), "explicit path preset in staged archive");
            check(Json.write(names.get(returned)).equals(Json.write(parse(keys()).timeline())), "explicit timeline exact");
            check("dummy-packet".equals(read(staged,"recording.tmcpr")),"explicit preserves packet bytes");
        }
        Files.delete(copy);
        reject("missing named preset", ()->Archive.prepare(src,copy,parse(preset().replace("Travel","Missing"))));
        Files.deleteIfExists(copy);
        reject("timestamp beyond replay duration", ()->Archive.prepare(src,copy,parse(keys().replace("\"replayMs\":4000","\"replayMs\":20001"))));
        Files.deleteIfExists(copy);
        Path invalid=directory.resolve("invalid.mcpr");
        zip(invalid,null,Integer.toString(DURATION),false);
        reject("no recording payload", ()->Archive.prepare(invalid,copy,parse(keys())));
        Files.deleteIfExists(copy);
        zip(invalid,"",Integer.toString(DURATION),true);
        reject("broken named preset metadata", ()->Archive.prepare(invalid,copy,parse(preset())));
        Files.deleteIfExists(copy);
        zip(invalid,Json.write(Json.obj("Travel", Json.obj("invalid",true))),Integer.toString(DURATION),true);
        reject("broken path structure", ()->Archive.prepare(invalid,copy,parse(preset())));
        Files.deleteIfExists(copy);
        // Recognized GUI metadata; the exact fork emits it only when user selects a segment interpolator.
        String valid=Json.write(parse(keys()).timeline());
        String gui=valid.replace("\"camera:rotation\":[170,0,0]","\"camera:rotation\":[170,0,0],\"interpolationFixed\":null");
        check(Archive.validate(Json.parse(gui),DURATION,30)==3000,"recognized GUI metadata accepted");
        reject("GUI metadata cannot carry arbitrary value",()->Archive.validate(Json.parse(gui.replace("\"interpolationFixed\":null","\"interpolationFixed\":true")),DURATION,30));
        reject("unknown keyframe data",()->Archive.validate(Json.parse(gui.replace("interpolationFixed","unrecognized")),DURATION,30));
        reject("timestamp track cannot use spline",()->Archive.validate(Json.parse(valid.replaceFirst("linear","cubic-spline")),DURATION,30));
        reject("unknown camera interpolation",()->Archive.validate(Json.parse(valid.replace("\"type\":\"linear\",\"properties\":[\"camera","\"type\":\"wrong\",\"properties\":[\"camera")),DURATION,30));
        String cat=valid.replace("\"type\":\"linear\",\"properties\":[\"camera","\"type\":{\"type\":\"catmull-rom-spline\",\"alpha\":0.5},\"properties\":[\"camera");
        check(Archive.validate(Json.parse(cat),DURATION,30)==3000,"named catmull supports actual nested type");
        reject("catmull alpha outside range",()->Archive.validate(Json.parse(cat.replace("0.5","2.5")),DURATION,30));
        reject("bad segment index",()->Archive.validate(Json.parse(valid.replace("\"segments\":[0]","\"segments\":[1]")),DURATION,30));
        reject("mixed incomplete interpolation property set",()->Archive.validate(Json.parse(valid.replace("\"camera:position\",\"camera:rotation\"","\"camera:position\"")),DURATION,30));
        Path openMarker=directory.resolve("example.mcpr.tmp");
        Files.write(openMarker,new byte[0]);
        reject("replay has active write/recovery marker",()->Archive.prepare(src,copy,parse(keys())));
        Files.delete(openMarker);
        zip(invalid,timeline,Integer.toString(DURATION),true);
        // Build an archive with an attempted escape path, never extract it.
        Path escaped=directory.resolve("unsafe.mcpr");
        try(ZipOutputStream z=new ZipOutputStream(Files.newOutputStream(escaped))){
            put(z,"metaData.json","{\"duration\":20000}");
            put(z,"recording.tmcpr","dummy-packet");
            put(z,"../escape.txt","do not extract");
        }
        reject("zip path traversal",()->Archive.prepare(escaped,copy,parse(keys())));
        check(!Files.exists(directory.getParent().resolve("escape.txt")),"no zip extraction outside staging");
        Files.deleteIfExists(copy);
        reject("staging file must never be overwritten",()->Archive.prepare(invalid,src,parse(keys())));
        check(Arrays.equals(before,hash(src)),"existing staged output protected");
        check(Arrays.equals(before,hash(src)), "original immutable after rejected paths");
    }
    static void mediaTests(Path directory) throws Exception {
        // This is only a generated media-validation fixture. Not game output.
        Path path=directory.resolve("ffmpeg-fixture.mp4");
        Path ffmpeg=Media.ffmpeg(directory);
        Process proc=new ProcessBuilder(ffmpeg.toString(),"-v","error","-nostdin","-f","lavfi","-i",
            "color=c=black:s=320x180:r=30:d=1","-c:v","libx264","-pix_fmt","yuv420p","-an",path.toString())
            .redirectErrorStream(true).start();
        if(proc.waitFor()!=0)throw new IOException("failed test fixture generation "+new String(readAll(proc.getInputStream()),StandardCharsets.UTF_8));
        JobSpec j=parse(keys().replace("1280","320").replace("720","180"));
        Map<String,Object> info=Media.verify(ffmpeg,path,j,1000);
        check(Json.integer(info.get("frames"),30,30,"frames")==30,"ffprobe verifies generated fixture real H264");
        reject("incorrect dimensions",()->Media.verify(ffmpeg,path,parse(keys()),1000));
        reject("short output",()->Media.verify(ffmpeg,path,j,10000));
        reject("wrong fps",()->Media.verify(ffmpeg,path,parse(keys().replace("1280","320").replace("720","180").replace("\"fps\":30","\"fps\":60")),1000));
        Path broken=directory.resolve("corrupt.mp4");
        Files.write(broken,new byte[1024]);
        reject("invalid MP4",()->Media.verify(ffmpeg,broken,j,1000));
    }
    static byte[] readAll(InputStream input) throws IOException {
        try(InputStream in=input;ByteArrayOutputStream os=new ByteArrayOutputStream()){
            byte[] buf=new byte[4096];int n;while((n=in.read(buf))!=-1)os.write(buf,0,n);
            return os.toByteArray();
        }
    }
    static Path request(DirectorQueue q,String id,String text)throws IOException{
        return Files.write(q.pending.resolve(id+".json"),text.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
    }
    static String state(DirectorQueue q,String id)throws IOException{
        return String.valueOf(Json.map(Json.parse(DirectorQueue.read(q.status.resolve(id+".json"),65536))).get("state"));
    }
    static String uuid(int n){return String.format(Locale.ROOT,"00000000-0000-4000-8000-%012d",n);}
    static void startupTests() throws Exception {
        StartupGate gate=new StartupGate();FrameDriver driver=new FrameDriver();
        Object[] world={null},camera={null},screen={new Object()};
        Object input=new Object(),unrelated=new Object();
        boolean[] position={false},deferred={true},loading={true};
        long[] now={0},tick={0};int[] rendered={0},finished={0};
        gate.opened(now[0]);
        driver.open(new FrameDriver.Job(){
            public boolean ready()throws Exception{return gate.ready(now[0],tick[0],world[0],camera[0],position[0],
                    deferred[0],StartupGate.screen(screen[0],input,loading[0]),"fixture");}
            public void render(){driver.step();rendered[0]++;}
            public void finish(Exception failure){if(failure!=null)throw new AssertionError(failure);finished[0]++;}
        });
        for(int i=0;i<200;i++){now[0]+=50_000_000;tick[0]++;driver.step();}
        check(rendered[0]==0&&finished[0]==0,"waiting across real frames cannot invoke renderer");
        world[0]=new Object();driver.step();camera[0]=new Object();driver.step();
        check(rendered[0]==0,"world/camera during GUI login are not sufficient");
        // The fork can transition through a temporary different GUI wrapper; no immediate failure.
        loading[0]=false;screen[0]=unrelated;tick[0]++;driver.step();
        check(rendered[0]==0&&finished[0]==0&&gate.phase.equals("screen"),"foreign screen waits without rendering/dismissing");
        screen[0]=input;driver.step();
        check(rendered[0]==0&&gate.phase.equals("world"),"owned overlay is recognized but initial position packet still needed");
        position[0]=true;driver.step();
        check(rendered[0]==0&&gate.phase.equals("packets"),"deferred handshake packets block handoff");
        deferred[0]=false;driver.step();driver.step();
        check(rendered[0]==0&&gate.phase.equals("settling"),"render frames alone cannot satisfy normal client tick barrier");
        // If a deferred packet temporarily returns, reset the barrier and wait an additional tick.
        tick[0]++;deferred[0]=true;driver.step();deferred[0]=false;driver.step();driver.step();
        check(rendered[0]==0,"packet deferral reset the stabilization window");
        tick[0]++;camera[0]=new Object();driver.step();driver.step();
        check(rendered[0]==0,"camera replacement reset the stabilization window");
        tick[0]++;driver.step();driver.step();
        check(gate.started()&&rendered[0]==1&&finished[0]==1,"exactly one hand-off with owned overlay including reentrant frames");
        check(StartupGate.screen(unrelated,input,false)==StartupGate.ScreenKind.OTHER,"class equality does not grant overlay ownership");
        check(StartupGate.screen(null,input,false)==StartupGate.ScreenKind.CLEAR,"no GUI is native viewer state");
        StartupGate timeout=new StartupGate();timeout.opened(1);
        try{timeout.ready(1+StartupGate.TIMEOUT_NS,0,null,null,false,false,StartupGate.ScreenKind.CLEAR,"fixture");throw new AssertionError();}
        catch(StartupGate.Failure e){check("world_not_loaded".equals(e.code),"actual monotonic world timeout distinct");}
        StartupGate other=new StartupGate();other.opened(1);
        try{other.ready(1+StartupGate.TIMEOUT_NS,0,world[0],camera[0],true,false,StartupGate.ScreenKind.OTHER,"screen=fixture");throw new AssertionError();}
        catch(StartupGate.Failure e){check("startup_screen_wait".equals(e.code)&&"screen=fixture".equals(e.diagnostic),"GUI timeout includes specific safe diagnostic");}
        StartupGate packets=new StartupGate();packets.opened(1);
        try{packets.ready(1+StartupGate.TIMEOUT_NS,0,world[0],camera[0],true,true,StartupGate.ScreenKind.OWNED_INPUT,"fixture");throw new AssertionError();}
        catch(StartupGate.Failure e){check("startup_packets_wait".equals(e.code),"pending packets time out distinctly");}
        StartupGate still=new StartupGate();still.opened(1);
        try{still.ready(1+StartupGate.TIMEOUT_NS,0,world[0],camera[0],true,false,StartupGate.ScreenKind.CLEAR,"fixture");throw new AssertionError();}
        catch(StartupGate.Failure e){check("startup_tick_wait".equals(e.code),"normal tick stall times out distinctly");}
        FrameDriver cancelled=new FrameDriver();int[] ended={0};
        cancelled.open(new FrameDriver.Job(){
            public boolean ready() throws IOException{throw new InterruptedIOException("cancelled");}
            public void render(){throw new AssertionError("rendered cancelled opening");}
            public void finish(Exception failure){if(!(failure instanceof InterruptedIOException))throw new AssertionError();ended[0]++;}
        });cancelled.step();cancelled.step();check(ended[0]==1,"startup cancellation finishes once");
        // Late source times must be approached in bounded steps and cannot alter the native timeline.
        WarmupGate warmup=new WarmupGate(3933,616000,0);
        check(warmup.target==615000,"late seek stops before native first dispatch");
        int steps=0,cursor=3933;
        while(!warmup.reached()){
            int next=warmup.next();
            check(next>cursor&&next-cursor<=WarmupGate.STEP_MS&&next<=warmup.target,"monotonic bounded preseek");
            warmup.advanced(next);cursor=next;steps++;
        }
        check(steps>1&&cursor==615000,"long seek reached target exactly");
        StartupGate.checkPreroll(cursor,616000);
        reject("non-complete native preseek rejected",()->new WarmupGate(3933,616000,0).advanced(3934));
        reject("seek deadline",()->new WarmupGate(3933,616000,0).checkDeadline(WarmupGate.SEEK_LIMIT_NS));
        warmup.posed(0);
        check(!warmup.meshReady(100_000_000,true,60,true),"queue idle requires stable duration");
        check(!warmup.meshReady(500_000_000,true,80,false),"busy renderer resets readiness");
        check(!warmup.meshReady(800_000_000,true,104,true),"new quiet window");
        check(warmup.meshReady(1_550_000_000L,true,104,true)&&warmup.warning().isEmpty(),"known stable visible meshes");
        WarmupGate empty=new WarmupGate(4000,5000,0);empty.posed(0);
        check(!empty.meshReady(2_000_000_000L,true,0,true),"empty visibility is not readiness");
        check(empty.meshReady(WarmupGate.MESH_LIMIT_NS,true,0,true)&&empty.warning().equals("terrain_no_visible_geometry"),"bounded zero-geometry warning");
        WarmupGate missing=new WarmupGate(4000,5000,0);missing.posed(0);
        check(!missing.meshReady(2_999_999_999L,false,-1,false),"optional probe uses bounded fallback delay");
        check(missing.meshReady(3_000_000_000L,false,-1,false)&&missing.warning().equals("terrain_probe_unavailable"),"unavailable probe warns rather than guessing");
        class Options{public boolean pauseOnLostFocus=true;}
        Options options=new Options();SessionFlag focus=new SessionFlag(options,Options.class.getField("pauseOnLostFocus"));
        focus.acquire();focus.acquire();check(!options.pauseOnLostFocus,"owned job only overrides memory flag");
        focus.release();focus.release();check(options.pauseOnLostFocus,"scope restores original true exactly once");
        options.pauseOnLostFocus=false;focus.acquire();focus.release();check(!options.pauseOnLostFocus,"scope preserves originally disabled focus pause");
        StartupGate.checkPreroll(4050,5000);
        reject("renderer preroll may not rewind into login",()->StartupGate.checkPreroll(4051,5000));
        StartupGate.checkPreroll(0,0);
        int[] attempts={0};
        DirectorQueue.onSharing(()->{if(++attempts[0]<3)throw new AccessDeniedException("status.json");});
        check(attempts[0]==3,"short Windows status sharing race retries and recovers");
        reject("bounded permanent access denial",()->DirectorQueue.onSharing(()->{throw new AccessDeniedException("denied");}));
        int[] ordinary={0};
        reject("no retry on unrelated I/O",()->DirectorQueue.onSharing(()->{ordinary[0]++;throw new NoSuchFileException("removed");}));
        check(ordinary[0]==1,"unrelated failure not retried");
    }
    static String queueSpec(String id){
        return keys().replace(ID,id).replace("1280","320").replace("720","180").replace("\"t\":3000","\"t\":1000");
    }
    static void queueTests(Path instance,Path source)throws Exception{
        Files.createDirectory(instance);
        Path replay=Files.createDirectory(instance.resolve("replay_recordings")).resolve("example.mcpr");
        Files.copy(source,replay);
        byte[] original=hash(replay);
        String first=uuid(3),second=uuid(4),third=uuid(5),bad=uuid(6),orphan=uuid(7),good=uuid(8),missing=uuid(9),noOverwrite=uuid(10),linkId=uuid(11), cancelDuringRender=uuid(12), badVideo=uuid(13);
        try(DirectorQueue q=new DirectorQueue(instance)){
            try(DirectorQueue competing=new DirectorQueue(instance)){
                throw new AssertionError("same client queue concurrently opened");
            }catch(IOException | java.nio.channels.OverlappingFileLockException expected){passed++;}
            // Simulate only Media.win() platform branch, not a real Windows OS or game.
            // Deliberately no FFmpeg portable installation in this synthetic instance.
            String waitMedia=uuid(14);
            request(q,waitMedia,queueSpec(waitMedia));
            Files.write(q.root.resolve("enabled"),new byte[0]);
            String oldOs=System.getProperty("os.name");
            System.setProperty("os.name","Windows 11");
            try{
                boolean mediaMissing=false;
                try{q.prepareNext();}catch(DirectorQueue.MissingMediaTools expected){mediaMissing=true;}
                check(mediaMissing && Files.exists(q.pending.resolve(waitMedia+".json")) && !Files.exists(q.status.resolve(waitMedia+".json")),"global missing media blocks without consuming any job");
                Files.write(q.cancel.resolve(waitMedia+".cancel"),new byte[0]);
                check(q.prepareNext()==null && state(q,waitMedia).equals("cancelled"),"can cancel pending with missing media globally");
            }finally{
                System.setProperty("os.name",oldOs);
                Files.delete(q.root.resolve("enabled"));
            }
            // Pause preserves pending jobs. Pending cancellation works while paused.
            request(q,first,queueSpec(first));
            check(q.prepareNext()==null && Files.exists(q.pending.resolve(first+".json")), "never process queue until armed");
            Files.write(q.cancel.resolve(first+".cancel"),new byte[0]);
            check(q.prepareNext()==null && state(q,first).equals("cancelled"),"pending cancellation while disarmed");
            check(Files.exists(q.history.resolve(first+".json")),"cancelled request retained for deliberate retry");
            check(!Files.exists(q.cancel.resolve(first+".cancel")),"cancel marker retired");
            // Explicit arming processes oldest jobs and cancellation during preparation start.
            Files.write(q.root.resolve("enabled"),new byte[0]);
            Path p2=request(q,second,queueSpec(second));
            Path p3=request(q,third,queueSpec(third));
            Files.setLastModifiedTime(p2,java.nio.file.attribute.FileTime.fromMillis(200));
            Files.setLastModifiedTime(p3,java.nio.file.attribute.FileTime.fromMillis(300));
            DirectorQueue.Ticket t=q.prepareNext();
            check(t!=null && t.spec.id.equals(second),"ordered queue");
            check(!Files.exists(p2) && Files.exists(q.running.resolve(second+".json")) && Files.exists(t.copy),"claimed complete request with staged archive");
            check(state(q,second).equals("preparing"),"real stage preparing");
            Files.delete(q.root.resolve("enabled"));
            check(!q.start(t) && state(q,second).equals("preparing"),"pause blocks prepared job before start");
            Files.write(q.cancel.resolve(second+".cancel"),new byte[0]);
            check(!q.start(t) && state(q,second).equals("cancelled"),"prepared-job cancellation");
            check(!Files.exists(t.folder) && Arrays.equals(original,hash(replay)),"only job workspace cleaned");
            Files.write(q.root.resolve("enabled"),new byte[0]);
            t=q.prepareNext();
            check(t!=null && t.spec.id.equals(third) && q.start(t),"next job after cancel");
            check(state(q,third).equals("preparing"),"launch handoff stays in preparation until world is ready");
            q.abandon(t,new IOException("test renderer error"));
            check(state(q,third).equals("failed") && !Files.exists(t.folder),"failed renderer retires copy");
            request(q,bad,queueSpec(bad).replace(bad,OTHER_ID));
            check(q.prepareNext()==null && state(q,bad).equals("failed"),"claimed invalid UUID fails safely");
            request(q,missing,queueSpec(missing).replace("example.mcpr","not_found.mcpr"));
            check(q.prepareNext()==null && state(q,missing).equals("failed"),"missing replay fails safely");
            // Original recording and already published output can never be replaced.
            Path untouched=q.out.resolve(noOverwrite+".mp4");
            Files.write(untouched,new byte[]{1,2,3,4});
            String deniedId=UUID.randomUUID().toString();request(q,deniedId,queueSpec(deniedId));
            DirectorQueue.Ticket deniedTicket=q.prepareNext();
            q.abandon(deniedTicket,new AccessDeniedException(deniedTicket.folder.resolve("private-file-name").toString()));
            String error=DirectorQueue.read(q.status.resolve(deniedId+".json"),65536);
            check(error.contains("file_access_denied")&&error.contains("工作副本")&&!error.contains("private-file-name")&&!error.contains(instance.toString()),"access denial names location class, never private path");
            request(q,noOverwrite,queueSpec(noOverwrite));
            check(q.prepareNext()==null && state(q,noOverwrite).equals("failed") && Arrays.equals(Files.readAllBytes(untouched),new byte[]{1,2,3,4}),"refuse output overwrite");
            request(q,good,queueSpec(good));
            t=q.prepareNext();
            check(t!=null && q.start(t),"media check starts");
            Process ff=new ProcessBuilder(t.media.toString(),"-v","error","-nostdin","-f","lavfi","-i","color=c=blue:s=320x180:r=30:d=1","-c:v","libx264","-pix_fmt","yuv420p","-an",t.film.toString()).redirectErrorStream(true).start();
            if(ff.waitFor()!=0)throw new IOException("test fixture failed "+new String(readAll(ff.getInputStream()),StandardCharsets.UTF_8));
            q.success(t);
            check(state(q,good).equals("succeeded") && Files.size(q.out.resolve(good+".mp4"))>1000,"verified H.264 fixture published to expected path");
            check(!Files.exists(t.folder) && Files.exists(q.history.resolve(good+".json")),"successful retirement");
            // Cancellation after rendering starts must prevent publication even if bytes were produced.
            request(q,cancelDuringRender,queueSpec(cancelDuringRender));
            t=q.prepareNext();
            check(t!=null && q.start(t),"cancel during render setup");
            Files.copy(q.out.resolve(good+".mp4"),t.film);
            Files.write(q.cancel.resolve(cancelDuringRender+".cancel"),new byte[0]);
            q.success(t);
            check(state(q,cancelDuringRender).equals("cancelled") && !Files.exists(q.out.resolve(cancelDuringRender+".mp4")),"completed but cancelled does not publish");
            request(q,badVideo,queueSpec(badVideo));
            t=q.prepareNext();
            check(t!=null && q.start(t),"corrupt video fixture setup");
            Files.write(t.film,new byte[1024]);
            try{q.success(t);throw new AssertionError("corrupt video accepted");}
            catch(IOException expected){q.abandon(t,expected);}
            check(state(q,badVideo).equals("failed") && !Files.exists(q.out.resolve(badVideo+".mp4")),"corrupt video not published");
            // Duplicate UUID from another submit cannot change an earlier result.
            request(q,good,queueSpec(good));
            check(q.prepareNext()==null && state(q,good).equals("succeeded") && Files.exists(q.out.resolve(good+".mp4")),"duplicate UUID preserves earlier result");
            // A symbolic link to an archive must not be used.
            try{
                Files.createSymbolicLink(instance.resolve("replay_recordings/link.mcpr"),replay.toAbsolutePath());
            }catch(UnsupportedOperationException | IOException ex){
                throw new AssertionError("Linux fixture needs symlink support",ex);
            }
            request(q,linkId,queueSpec(linkId).replace("example.mcpr","link.mcpr"));
            check(q.prepareNext()==null&&state(q,linkId).equals("failed"),"reject symlinked replay");
            request(q,orphan,queueSpec(orphan));
            t=q.prepareNext();
            check(t!=null&&q.start(t),"crash scenario prepared");
            // Closing test process while state says rendering models restart, never rendering.
        }
        try(DirectorQueue recovered=new DirectorQueue(instance)){
            check(state(recovered,orphan).equals("interrupted"),"startup does not rerender orphaned running jobs");
            check(Files.exists(recovered.history.resolve(orphan+".json"))&&!Files.exists(recovered.work.resolve(orphan)),"orphan request retired");
            check(recovered.prepareNext()==null,"queue remains empty after restart");
        }
        check(Arrays.equals(original,hash(replay)),"replay SHA unchanged throughout all queue tests");
    }
    static void interopCancel(Path instance)throws Exception{
        try(DirectorQueue q=new DirectorQueue(instance)){
            DirectorQueue.Ticket t=q.prepareNext();
            check(t!=null,"actual Python CLI submitted valid Java ticket");
            check(q.start(t),"actual CLI arm recognized by Java");
            q.abandon(t,new InterruptedIOException("interop fixture ends without starting a real ReplayMod render"));
            check(state(q,t.spec.id).equals("cancelled"),"cancel state written by actual Java bridge");
            System.out.println("interop lifecycle checks: "+passed);
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length==2&&"interop".equals(args[0])){interopCancel(Paths.get(args[1]));return;}
        specTests();
        if(args.length>0 && "spec-only".equals(args[0])){
            System.out.println("spec checks: "+passed);
            return;
        }
        archiveTests(Paths.get(args[0]));
        mediaTests(Paths.get(args[0]));
        AudioExportContract.run(Paths.get(args[0]));
        startupTests();
        queueTests(Paths.get(args[0]).resolve("instance"),Paths.get(args[0]).resolve("example.mcpr"));
        System.out.println("bridge data checks: "+passed);
    }
}
