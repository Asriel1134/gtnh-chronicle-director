package cn.gtnh.chronicle.director;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import com.replaymod.render.RenderSettings;
import com.replaymod.lib.org.apache.commons.exec.CommandLine;

/** Contract test against the external V2.0 binary's real settings and argv parser.
 * This pipes synthetic test frames to FFmpeg; it is NOT a Minecraft rendering test. */
public final class RenderSettingsContract {
    private static void check(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
    }
    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args[0]).toAbsolutePath();
        Path ffmpeg = Paths.get(args[1]).toAbsolutePath();
        Path output = dir.resolve("fixture.mp4");
        Method create = ReplayAdapter.class.getDeclaredMethod("createSettings", Class.class, Path.class, Path.class,
                int.class,int.class,int.class,int.class);
        create.setAccessible(true);
        RenderSettings settings = (RenderSettings)create.invoke(null, RenderSettings.class, output, ffmpeg, 320,180,24,4);
        check(settings.getRenderMethod() == RenderSettings.RenderMethod.DEFAULT, "actual Minecraft render method");
        check(settings.getEncodingPreset() == RenderSettings.EncodingPreset.MP4_CUSTOM, "deterministic preset");
        check(settings.getVideoWidth()==320 && settings.getVideoHeight()==180 && settings.getFramesPerSecond()==24, "dimensions/fps");
        check(settings.getTargetVideoWidth()==320 && settings.getTargetVideoHeight()==180, "no supersampling mismatch");
        check(settings.getBitRate()==4_000_000, "bitrate in bits/sec");
        check(!settings.isRenderNameTags() && !settings.isStabilizeRoll() && !settings.isStabilizePitch() && !settings.isStabilizeYaw(), "camera not stabilized/names hidden");
        check(settings.getExportCommandOrDefault().equals(ffmpeg.toString()), "explicit local FFmpeg");
        check(settings.getOutputFile().toPath().equals(output), "exact requested staged output");
        String exportArgs=settings.getExportArguments()
                .replace("%WIDTH%",String.valueOf(settings.getVideoWidth())).replace("%HEIGHT%",String.valueOf(settings.getVideoHeight()))
                .replace("%FPS%",String.valueOf(settings.getFramesPerSecond())).replace("%FILENAME%",output.getFileName().toString())
                .replace("%BITRATE%",String.valueOf(settings.getBitRate())).replace("%FILTERS%",settings.getVideoFilters());
        String[] command=new CommandLine(settings.getExportCommandOrDefault()).addArguments(exportArgs,false).toStrings();
        check(command[0].equals(ffmpeg.toString()) && command[command.length-1].equals("fixture.mp4"), "real FFmpegWriter argv semantics");
        check(Arrays.asList(command).contains("-n") && Arrays.asList(command).contains("file,pipe"), "no overwrite/local protocols");
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("ffmpeg.log").toFile()).start();
        try(OutputStream in=p.getOutputStream()){
            byte[] frame=new byte[320*180*4];
            for(int n=0;n<24;n++){
                for(int i=0;i<frame.length;i+=4){frame[i]=(byte)(n*8);frame[i+1]=(byte)(i%251);frame[i+2]=(byte)120;frame[i+3]=(byte)255;}
                in.write(frame);
            }
        }
        check(p.waitFor(30,TimeUnit.SECONDS), "encode process finished");
        check(p.exitValue()==0 && Files.size(output)>1024, "valid local synthetic fixture encoded");
        System.out.println("Exact fork RenderSettings + CommandLine: synthetic 24-frame H.264 encoding contract PASS");
    }
}
