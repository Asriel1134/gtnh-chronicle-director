import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.util.zip.*;
import cpw.mods.fml.relauncher.IFMLLoadingPlugin;
import cpw.mods.fml.repackage.com.nothome.delta.GDiffPatcher;
import net.minecraft.launchwrapper.IClassTransformer;
import org.glavo.pack200.Pack200;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.RemappingClassAdapter;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

/** Patches the original MC client with the real Forge/FML binary patch and SRG maps;
 * loads the production IClassTransformer without launching a display, joining a world,
 * registering speculative fakes, retrieving game sound assets or using private data. */
public final class AudioAbiContract implements Opcodes {
    static final String MC = "net.minecraft.client.audio.SoundManager", AUDIO = MC.replace('.','/');
    static final String HOOK = "cn/gtnh/chronicle/director/AudioBridge";
    static void expect(boolean value,String msg){if(!value)throw new AssertionError(msg);}
    static byte[] read(InputStream in) throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();byte[] a=new byte[8192];
        for(int n;(n=in.read(a))!=-1;)b.write(a,0,n);
        return b.toByteArray();
    }
    static byte[] entry(String jar,String name)throws Exception{
        try(ZipFile z=new ZipFile(jar)){
            ZipEntry e=z.getEntry(name);expect(e!=null,"Missing "+name);
            try(InputStream in=z.getInputStream(e)){return read(in);}
        }
    }
    static byte[] patchForge(byte[] raw,String packed) throws Exception{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(JarOutputStream out=new JarOutputStream(bytes)){Pack200.newUnpacker().unpack(new File(packed),out);}
        try(JarInputStream in=new JarInputStream(new ByteArrayInputStream(bytes.toByteArray()))){
            for(JarEntry e;(e=in.getNextJarEntry())!=null;){
                if(!e.getName().startsWith("binpatch/client/")||!e.getName().endsWith(".binpatch"))continue;
                DataInputStream d=new DataInputStream(in);
                d.readUTF();String from=d.readUTF(),to=d.readUTF();
                if(!to.replace('/','.').equals(MC))continue;
                expect(from.equals("btj") && d.readBoolean(),"Wrong Forge target");
                Adler32 checksum=new Adler32();checksum.update(raw);
                expect((int)checksum.getValue()==d.readInt(),"Forge input checksum");
                int len=d.readInt();expect(len>0 && len<2_000_000,"Patch size");
                byte[] diff=new byte[len];d.readFully(diff);
                return new GDiffPatcher().patch(raw,diff);
            }
        }
        throw new AssertionError("Missing exact Forge client SoundManager patch");
    }
    static String end(String value){return value.substring(value.lastIndexOf('/')+1);}
    static byte[] remap(byte[] raw,String srg)throws Exception{
        final Map<String,String> types=new HashMap<>(),methods=new HashMap<>(),fields=new HashMap<>();
        for(String ln:Files.readAllLines(Paths.get(srg),StandardCharsets.UTF_8)){
            String[] p=ln.trim().split(" +");
            if(p[0].equals("CL:"))types.put(p[1],p[2]);
            if(p[0].equals("FD:"))fields.put(p[1],end(p[2]));
            if(p[0].equals("MD:"))methods.put(p[1]+p[2],end(p[3]));
        }
        ClassWriter wr=new ClassWriter(0);
        new ClassReader(raw).accept(new RemappingClassAdapter(wr,new Remapper(){
            public String map(String n){return types.getOrDefault(n,n);}
            public String mapMethodName(String o,String n,String d){return methods.getOrDefault(o+"/"+n+d,n);}
            public String mapFieldName(String o,String n,String d){return fields.getOrDefault(o+"/"+n,n);}
        }),ClassReader.EXPAND_FRAMES);
        return wr.toByteArray();
    }
    static ClassNode node(byte[] b){ClassNode c=new ClassNode();new ClassReader(b).accept(c,0);return c;}
    static MethodNode method(ClassNode c,String name){for(Object v:c.methods){MethodNode m=(MethodNode)v;if(m.name.equals(name))return m;}throw new AssertionError("Missing "+name);}
    static List<String> calls(MethodNode m){List<String> a=new ArrayList<>();for(AbstractInsnNode n:m.instructions.toArray())if(n instanceof MethodInsnNode){MethodInsnNode v=(MethodInsnNode)n;a.add(v.owner+"#"+v.name);}return a;}
    static int index(List<String> l,String suffix){for(int i=0;i<l.size();i++)if(l.get(i).endsWith(suffix))return i;throw new AssertionError("Missing call "+suffix);}
    static void order(List<String> l,String... names){int last=-1;for(String n:names){int ix=index(l,n);expect(ix>last,"Incorrect call order: "+n);last=ix;}}
    static int count(List<String> l,String key){return Collections.frequency(l,key);}
    static void verifyHooks(IClassTransformer t,byte[] input,boolean forge)throws Exception{
        byte[] out=t.transform("btj",MC,input);
        expect(out!=input,"Post-FML SRG target did not transform");
        expect(Arrays.equals(t.transform("btj",MC,out),out),"Hook not idempotent");
        expect(t.transform("other","elsewhere",input)==input,"Other classes must remain unchanged");
        expect(t.transform("btj",MC,null)==null,"Null class");
        ClassNode c=node(out);MethodNode play=method(c,"func_148611_c");
        List<String> use=calls(play);
        expect(count(use,HOOK+"#selected")==1,"Expected exactly one play hook");
        if(forge)order(use,"ForgeHooksClient#playSound","#func_148720_g",HOOK+"#selected","#func_148594_a","#newStreamingSource","#newSource","#play");
        else order(use,"#func_148720_g",HOOK+"#selected","#func_148594_a","#play");
        expect(count(calls(method(c,"func_148614_c")),HOOK+"#clear")==1,"Stop all");
        expect(count(calls(method(c,"func_148602_b")),HOOK+"#stop")==1,"Stop");
        expect(count(calls(method(c,"func_148605_d")),HOOK+"#tick")==1,"Tick");
        expect(count(calls(method(c,"func_148597_a")),HOOK+"#playing")>=1,"isSoundPlaying");
        expect((method(c,"chronicleDirectorSoundBridge").access & ACC_STATIC)!=0,"Missing static hook marker");
        for(Object o:c.methods){MethodNode m=(MethodNode)o;new Analyzer(new BasicVerifier()).analyze(c.name,m);}
        ClassNode wrong=node(input);method(wrong,"func_148605_d").name="unrecognizedTick";
        ClassWriter w=new ClassWriter(0);wrong.accept(w);byte[] unknown=w.toByteArray();
        expect(t.transform("btj",MC,unknown)==unknown,"Unknown sound ABI must remain unmodified");
    }
    static void field(ClassNode c,String name,String desc){for(Object o:c.fields){FieldNode f=(FieldNode)o;if(f.name.equals(name)&&f.desc.equals(desc))return;}throw new AssertionError("Missing "+c.name+"."+name+":"+desc);}
    static ClassNode cls(String jar,String name)throws Exception{return node(entry(jar,name+".class"));}
    /** Validate the packet timestamp used by the actual fork (not sender.lastTimeStamp,
     * which is the end of the whole sendPacketsTill batch). */
    static void verifyPacketHook(IClassTransformer t,String replay)throws Exception{
        String target="com.replaymod.replay.FullReplaySender";
        byte[] raw=entry(replay,target.replace('.','/')+".class"),out=t.transform(target,target,raw);
        expect(out!=raw,"Pinned replay packet sender was not instrumented");
        expect(Arrays.equals(t.transform(target,target,out),out),"Packet hook not idempotent");
        ClassNode original=node(raw),changed=node(out);
        MethodNode before=method(original,"sendPacketsTill"),after=method(changed,"sendPacketsTill");
        List<String> calls=calls(after);
        expect(count(calls,HOOK+"#packetStart")==1&&count(calls,HOOK+"#packetEnd")==1,"Each actual dispatched packet needs one start/end");
        order(calls,"$PacketData#access$300",HOOK+"#packetStart","#channelRead",HOOK+"#packetEnd");
        calls.remove(HOOK+"#packetStart");calls.remove(HOOK+"#packetEnd");
        expect(calls.equals(calls(before)),"The sender must preserve the original dispatch sequence");
        for(Object obj:original.methods){
            MethodNode m=(MethodNode)obj;
            if(!m.name.equals("sendPacketsTill")){
                for(Object candidate:changed.methods){
                    MethodNode c=(MethodNode)candidate;
                    if(c.name.equals(m.name)&&c.desc.equals(m.desc))expect(calls(m).equals(calls(c)),"Unrelated method changed: "+m.name);
                }
            }
        }
        int timestamp=-1;
        for(AbstractInsnNode n:after.instructions.toArray()){
            if(!(n instanceof MethodInsnNode))continue;
            MethodInsnNode m=(MethodInsnNode)n;
            if(m.owner.equals(changed.name+"$PacketData")&&m.name.equals("access$300")){
                AbstractInsnNode q=n.getNext();while(q.getOpcode()<0)q=q.getNext();
                expect(q.getOpcode()==ISTORE,"Packet timestamp must be stored in a local");
                timestamp=((VarInsnNode)q).var;
            }else if(m.owner.equals(HOOK)&&m.name.equals("packetStart")){
                AbstractInsnNode q=n.getPrevious();while(q.getOpcode()<0)q=q.getPrevious();
                expect(timestamp>=0&&q.getOpcode()==ILOAD&&((VarInsnNode)q).var==timestamp,"Wrong packet timestamp local");
                q=n.getNext();while(q.getOpcode()<0)q=q.getNext();
                expect(q instanceof MethodInsnNode&&((MethodInsnNode)q).owner.equals(changed.name)&&((MethodInsnNode)q).name.equals("channelRead"),"Packet start not immediately before dispatch");
                q=q.getNext();while(q.getOpcode()<0)q=q.getNext();
                expect(q instanceof MethodInsnNode&&((MethodInsnNode)q).owner.equals(HOOK)&&((MethodInsnNode)q).name.equals("packetEnd"),"Packet end not immediately after dispatch");
            }
        }
        MethodNode marker=method(changed,"chronicleDirectorPacketBridge");
        expect(marker.desc.equals("()I")&&(marker.access & ACC_STATIC)!=0,"Packet marker signature");
        expect(marker.instructions.getFirst().getOpcode()==ICONST_1&&marker.instructions.getLast().getOpcode()==IRETURN,"Packet marker value");
        new Analyzer(new BasicVerifier()).analyze(changed.name,after);
        ClassNode wrong=node(raw);
        for(AbstractInsnNode n:method(wrong,"sendPacketsTill").instructions.toArray())if(n instanceof MethodInsnNode){
            MethodInsnNode m=(MethodInsnNode)n;if(m.owner.equals(wrong.name+"$PacketData")&&m.name.equals("access$300"))m.name="unknown";
        }
        ClassWriter wr=new ClassWriter(0);wrong.accept(wr);byte[] unknown=wr.toByteArray();
        expect(t.transform(target,target,unknown)==unknown,"Unknown packet timestamp source must remain unmodified");
    }
    static void verifyReplay(String jar)throws Exception{
        String cc="com/replaymod/render/capturer/", rr="com/replaymod/render/rendering/", rp="com/replaymod/replay/";
        field(cls(jar,rr+"Pipeline"),"capturer","L"+rr+"FrameCapturer;");
        field(cls(jar,cc+"OpenGlFrameCapturer"),"renderInfo","L"+cc+"RenderInfo;");
        field(cls(jar,rp+"camera/CameraEntity"),"roll","F");
        expect(method(cls(jar,rp+"ReplayHandler"),"getCameraEntity").desc.equals("()L"+rp+"camera/CameraEntity;"),"Camera getter");
        ClassNode simple=cls(jar,cc+"SimpleOpenGlFrameCapturer"),pbo=cls(jar,cc+"PboOpenGlFrameCapturer"),simplePbo=cls(jar,cc+"SimplePboOpenGlFrameCapturer");
        expect(simple.superName.equals(cc+"OpenGlFrameCapturer")&&pbo.superName.equals(simple.superName)&&simplePbo.superName.equals(pbo.name),"Unexpected frame capturer inheritance");
        String update=cc+"RenderInfo#updateForNextFrame";
        expect(count(calls(method(simple,"process")),update)==1,"Software readback frame count");
        List<String> pboCalls=calls(method(pbo,"process"));
        expect(count(pboCalls,update)==1,"PBO frame count");order(pboCalls,"#getTotalFrames",update);

        ClassNode r=node(entry(jar,"com/replaymod/render/rendering/VideoRenderer.class"));
        field(r,"renderingPipeline","L"+rr+"Pipeline;");
        List<String> frame=calls(method(r,"updateForNextFrame"));
        order(frame,"#func_74275_a","#executeTaskQueue","#tick","#recordFrame");
        List<String> run=calls(method(r,"renderVideo"));
        order(run,"#beforeRendering","#setup","#sendPacketsTill","#tick","Pipeline#run","#finish","#afterRendering");
        expect(calls(method(r,"setup")).contains("net/minecraft/client/settings/GameSettings#func_151439_a"),"No expected per-category renderer mute");
        expect(calls(method(r,"finish")).contains("net/minecraft/client/settings/GameSettings#func_151439_a"),"No expected volume restoration");
    }
    public static void main(String[] a)throws Exception{
        String pluginName="cn.gtnh.chronicle.director.asm.DirectorAudioPlugin";
        if(!a[4].isEmpty())try(JarFile jar=new JarFile(a[4])){
            expect(pluginName.equals(jar.getManifest().getMainAttributes().getValue("FMLCorePlugin")),"Release does not register its FML plugin");
            expect("true".equalsIgnoreCase(jar.getManifest().getMainAttributes().getValue("FMLCorePluginContainsFMLMod")),"Mod container not registered");
        }
        IFMLLoadingPlugin plugin=(IFMLLoadingPlugin)Class.forName(pluginName).newInstance();
        expect(plugin.getClass().getAnnotation(IFMLLoadingPlugin.SortingIndex.class).value()>1000,"Plugin must load after runtime deobfuscation");
        IClassTransformer t=(IClassTransformer)Class.forName(plugin.getASMTransformerClass()[0]).newInstance();
        byte[] raw=entry(a[0],"btj.class"),patched=patchForge(raw,a[1]);
        expect(!Arrays.equals(raw,patched),"Forge patch not effective");
        verifyHooks(t,remap(raw,a[2]),false);
        verifyHooks(t,remap(patched,a[2]),true);
        verifyReplay(a[3]);
        verifyPacketHook(t,a[3]);
        System.out.println("AUDIO_ABI_OK: Mojang client + real Forge binpatch + SRG + LaunchWrapper transformer, idempotence, shape guard, verifier and pinned ReplayMod V2.0 render/packet clocks; no live game claimed");
    }
}
