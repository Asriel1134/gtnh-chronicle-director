#!/usr/bin/env python3
"""Render real Ogg test SFX through production frame proxy, decoder and WAV writer.
The fixture is an ABI double, not an end-to-end Forge/GTNH client or real replay."""
import argparse, os, shutil, struct, subprocess, tempfile, wave
from pathlib import Path
R=Path(__file__).resolve().parents[1]
S=R/"src/main/java/cn/gtnh/chronicle/director"
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--release-jar",type=Path)
    a=ap.parse_args()
    with tempfile.TemporaryDirectory(prefix="director-actual-ogg-") as folder:
        w=Path(folder);classes=w/"classes";classes.mkdir()
        def source(pkg,name,body):
            path=w/(".".join([pkg,name]).replace(".","/")+".java");path.parent.mkdir(parents=True,exist_ok=True)
            path.write_text("package "+pkg+";\n"+body,encoding="utf-8")
            return path
        aup="net.minecraft.client.audio";capp="com.replaymod.render.capturer"
        files=[
         source("com.replaymod.replay","FullReplaySender","public class FullReplaySender{public static int chronicleDirectorPacketBridge(){return 1;}}"),
         source("net.minecraft.util","Timer","public class Timer{public int field_74280_b=1;public float field_74281_c=0;}"),
         source("net.minecraft.util","ResourceLocation",'public class ResourceLocation{public final String key;public ResourceLocation(String n){key=n;}public String toString(){return key;}}'),
         source(aup,"SoundCategory",'public enum SoundCategory{MASTER, MUSIC, RECORDS, BLOCKS, WEATHER, MOBS, ANIMALS, PLAYERS, AMBIENT}'),
         source(aup,"ISound", """import net.minecraft.util.ResourceLocation; public interface ISound{
           enum Att {LINEAR;public int func_148586_a(){return 2;}}
           ResourceLocation func_147650_b();float func_147653_e();float func_147655_f();float func_147649_g();float func_147654_h();float func_147651_i();boolean func_147657_c();int func_147652_d();Att func_147656_j();}"""),
         source(aup,"ITickableSound","public interface ITickableSound extends ISound {void func_73660_a();boolean func_147667_k();}"),
         source(aup,"SoundPoolEntry", """import net.minecraft.util.ResourceLocation; public class SoundPoolEntry{
         public final ResourceLocation r;public SoundPoolEntry(String s){r=new ResourceLocation(s);}
         public double func_148650_b(){return 1;}public double func_148649_c(){return 1;}
         public ResourceLocation func_148652_a(){return r;}public boolean func_148648_d(){return false;}}"""),
         source(aup,"SoundManager", """import net.minecraft.util.*;import java.net.*;import java.io.*;import java.nio.file.*;
         public class SoundManager{public boolean field_148617_f=true;public static int repeats;public void func_148611_c(ISound s){repeats++;cn.gtnh.chronicle.director.AudioBridge.selected(s,new SoundPoolEntry("local:sounds/machine.ogg"),SoundCategory.BLOCKS);}
         public static int chronicleDirectorSoundBridge(){return 1;}public static int opens;
         private static URL func_148612_a(ResourceLocation r)throws Exception{
            return new URL(null,"mcsounddomain:"+r.key,new URLStreamHandler(){protected URLConnection openConnection(URL u){
              return new URLConnection(u){public void connect(){}public InputStream getInputStream()throws IOException{opens++;
                if(!r.key.equals("local:sounds/machine.ogg"))throw new IOException("test resource refused");
                return Files.newInputStream(Paths.get(System.getProperty("fixture.ogg")));}};}});}
         }"""),
         source(aup,"SoundHandler","public class SoundHandler{private final SoundManager field_147694_f = new SoundManager();}"),
         source("com.replaymod.replay.camera","CameraEntity","public class CameraEntity{public double field_70165_t,field_70163_u,field_70161_v;public float field_70177_z,field_70125_A,roll;}"),
         source(capp,"RenderInfo","public interface RenderInfo{float updateForNextFrame();int getFramesDone();}"),
         source(capp,"OpenGlFrameCapturer","public class OpenGlFrameCapturer{protected final RenderInfo renderInfo;public OpenGlFrameCapturer(RenderInfo i){renderInfo=i;}public void step(){renderInfo.updateForNextFrame();}public RenderInfo access(){return renderInfo;}}")
        ]
        ff=shutil.which("ffmpeg");assert ff
        with wave.open(str(w/"src.wav"),"wb") as f:
            f.setparams((1,2,48000,0,"NONE",""));f.writeframes(b"".join(struct.pack("<h",10000 if (i%997)<48 else 0) for i in range(14400)))
        subprocess.run([ff,"-hide_banner","-nostdin","-loglevel","error","-i",str(w/"src.wav"),"-c:a","libvorbis",str(w/"a.ogg")],check=True)
        home=Path(os.environ.get("JAVA_HOME", "/__absent__"))/"bin"
        javac=str(home/"javac") if (home/"javac").is_file() else shutil.which("javac")
        java=str(home/"java") if (home/"java").is_file() else shutil.which("java")
        compiler=[javac] if javac else [java,"--module","jdk.compiler/com.sun.tools.javac.Main"]
        cp=[] if not a.release_jar else [str(a.release_jar.resolve(strict=True))]
        if not cp:
            files += [S/(n+".java") for n in ["AudioBridge","AudioDecode","OfflineSoundMix","GameSoundCapture"]]
        subprocess.run([*compiler,"-source","8","-target","8","-encoding","UTF-8","-d",str(classes),*(["-cp",os.pathsep.join(cp)] if cp else []),
            *map(str,files),str(R/"tests/GameSoundCaptureContract.java")],check=True)
        subprocess.run([java,"-ea","-Dfixture.ogg="+str(w/"a.ogg"),"-cp",os.pathsep.join([str(classes),*cp]),"cn.gtnh.chronicle.director.GameSoundCaptureContract",str(w),ff],check=True)
if __name__=="__main__":main()
