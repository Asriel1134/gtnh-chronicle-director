package cn.gtnh.chronicle.director.asm;

import net.minecraft.launchwrapper.IClassTransformer;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Observe the result of Forge replacement and the game's ONE weighted variant choice,
 * before ReplayMod's muted category gain causes an early return. No alternate choice,
 * native mixer, Forge event order, or original method is replaced. Exact-shape or no-op.
 */
public final class DirectorAudioTransformer implements IClassTransformer, Opcodes {
    private static final String TARGET="net.minecraft.client.audio.SoundManager",
        HOOK="cn/gtnh/chronicle/director/AudioBridge", A="Lnet/minecraft/client/audio/",
        SOUND=A+"ISound;", VOLUME="("+SOUND+A+"SoundPoolEntry;"+A+"SoundCategory;)F";
    private static boolean name(String actual,String mcp,String srg){return actual.equals(mcp)||actual.equals(srg);}
    private static AbstractInsnNode prev(AbstractInsnNode n){do{n=n.getPrevious();}while(n!=null&&n.getOpcode()<0);return n;}
    private static MethodInsnNode hook(String name,String desc){return new MethodInsnNode(INVOKESTATIC,HOOK,name,desc,false);}
    @Override public byte[] transform(String original,String mapped,byte[] bytes){
        if(bytes==null)return null;
        if("com.replaymod.replay.FullReplaySender".equals(mapped))return packets(bytes);
        if(!TARGET.equals(mapped))return bytes;
        try{
            ClassNode c=new ClassNode();new ClassReader(bytes).accept(c,0);
            int plays=0,stops=0,clears=0,ticks=0,queries=0;
            for(Object o:c.methods){
                MethodNode m=(MethodNode)o;
                if(m.name.equals("chronicleDirectorSoundBridge"))return bytes;
                if(m.desc.equals("("+SOUND+")V") && name(m.name,"playSound","func_148611_c")){
                    for(AbstractInsnNode n:m.instructions.toArray()){
                        if(!(n instanceof MethodInsnNode)||!((MethodInsnNode)n).desc.equals(VOLUME)||
                            !((MethodInsnNode)n).owner.equals(c.name))continue;
                        AbstractInsnNode[] arg=new AbstractInsnNode[3];AbstractInsnNode v=n;
                        for(int i=2;i>=0;i--){v=prev(v);if(!(v instanceof VarInsnNode)||v.getOpcode()!=ALOAD)return bytes;arg[i]=v;}
                        InsnList observe=new InsnList();
                        for(AbstractInsnNode a:arg)observe.add(new VarInsnNode(ALOAD,((VarInsnNode)a).var));
                        observe.add(hook("selected","(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"));
                        m.instructions.insertBefore(n,observe);plays++;
                    }
                }else if(m.desc.equals("("+SOUND+")V")&&name(m.name,"stopSound","func_148602_b")){
                    InsnList l=new InsnList();l.add(new VarInsnNode(ALOAD,1));l.add(hook("stop","(Ljava/lang/Object;)V"));m.instructions.insert(l);stops++;
                }else if(m.desc.equals("()V")&&name(m.name,"stopAllSounds","func_148614_c")){
                    m.instructions.insert(hook("clear","()V"));clears++;
                }else if(m.desc.equals("()V")&&name(m.name,"updateAllSounds","func_148605_d")){
                    m.instructions.insert(hook("tick","()V"));ticks++;
                }else if(m.desc.equals("("+SOUND+")Z")&&name(m.name,"isSoundPlaying","func_148597_a")){
                    for(AbstractInsnNode n:m.instructions.toArray())if(n.getOpcode()==IRETURN){
                        InsnList l=new InsnList();l.add(new VarInsnNode(ALOAD,1));l.add(hook("playing","(ZLjava/lang/Object;)Z"));m.instructions.insertBefore(n,l);queries++;
                    }
                }
            }
            if(plays!=1||stops!=1||clears!=1||ticks!=1||queries<1)return bytes;
            MethodNode marker=new MethodNode(ACC_PUBLIC|ACC_STATIC|ACC_SYNTHETIC,"chronicleDirectorSoundBridge","()I",null,null);
            marker.instructions.add(new InsnNode(ICONST_1));marker.instructions.add(new InsnNode(IRETURN));c.methods.add(marker);
            ClassWriter out=new ClassWriter(ClassWriter.COMPUTE_MAXS);c.accept(out);return out.toByteArray();
        }catch(RuntimeException|LinkageError e){System.err.println("[Chronicle Director] Unsupported sound bytecode; game audio unavailable.");return bytes;}
    }

    /** Pinned sender dispatch knows its PacketData timestamp only as a local variable.
     * Do not infer timing from lastTimeStamp: it changes after the whole batch.
     */
    private byte[] packets(byte[] bytes){
        try{
            ClassNode c=new ClassNode();new ClassReader(bytes).accept(c,0);int matched=0;
            for(Object o:c.methods){MethodNode m=(MethodNode)o;if(m.name.equals("chronicleDirectorPacketBridge"))return bytes;
                if(!m.name.equals("sendPacketsTill")||!m.desc.equals("(I)V"))continue;
                int time=-1;
                for(AbstractInsnNode n:m.instructions.toArray()){
                    if(!(n instanceof MethodInsnNode))continue;MethodInsnNode i=(MethodInsnNode)n;
                    if(i.owner.equals(c.name+"$PacketData")&&i.name.equals("access$300")&&i.desc.equals("(L"+c.name+"$PacketData;)I")){
                        AbstractInsnNode store=n.getNext();while(store!=null&&store.getOpcode()<0)store=store.getNext();
                        if(time!=-1||!(store instanceof VarInsnNode)||store.getOpcode()!=ISTORE)return bytes;
                        time=((VarInsnNode)store).var;
                    }else if(i.owner.equals(c.name)&&i.name.equals("channelRead")&&i.desc.equals("(Lio/netty/channel/ChannelHandlerContext;Ljava/lang/Object;)V")){
                        if(time<0)return bytes;InsnList l=new InsnList();l.add(new VarInsnNode(ILOAD,time));l.add(hook("packetStart","(I)V"));
                        m.instructions.insertBefore(n,l);m.instructions.insert(n,hook("packetEnd","()V"));matched++;
                    }
                }
            }
            if(matched!=1)return bytes;
            MethodNode marker=new MethodNode(ACC_PUBLIC|ACC_STATIC|ACC_SYNTHETIC,"chronicleDirectorPacketBridge","()I",null,null);
            marker.instructions.add(new InsnNode(ICONST_1));marker.instructions.add(new InsnNode(IRETURN));c.methods.add(marker);
            ClassWriter out=new ClassWriter(ClassWriter.COMPUTE_MAXS);c.accept(out);return out.toByteArray();
        }catch(RuntimeException|LinkageError e){return bytes;}
    }
}
