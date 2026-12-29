package cn.gtnh.chronicle.director;

import java.lang.reflect.Method;

/**
 * Optional, read-only Angelica 2.2.53 / Celeritas queue probe. No renderer internals
 * are modified. If unavailable, a bounded natural-render-frame lead-in remains.
 */
final class TerrainProbe {
    static final class Sample {
        final boolean known,idle; final int visible,busy;
        Sample(boolean known,int visible,boolean idle,int busy){this.known=known;this.visible=visible;this.idle=idle;this.busy=busy;}
    }
    private final Method getInstance,getWorld,getManager,visible,complete,shadow, getBuilder, busy;
    private boolean failed;
    private TerrainProbe()throws ReflectiveOperationException{
        ClassLoader loader=TerrainProbe.class.getClassLoader();
        Class<?> renderer=Class.forName("com.gtnewhorizons.angelica.rendering.celeritas.CeleritasWorldRenderer",false,loader);
        Class<?> manager=Class.forName("org.embeddedt.embeddium.impl.render.chunk.RenderSectionManager",false,loader);
        Class<?> builder=Class.forName("org.embeddedt.embeddium.impl.render.chunk.compile.executor.ChunkBuilder",false,loader);
        getInstance=renderer.getMethod("getInstanceOrNull");
        getWorld=renderer.getMethod("getWorld");
        getManager=renderer.getMethod("getRenderSectionManager");
        visible=renderer.getMethod("getVisibleChunkCount");
        complete=renderer.getMethod("isTerrainRenderComplete");
        shadow=renderer.getMethod("isInShadowPass");
        getBuilder=manager.getMethod("getBuilder");
        busy=builder.getMethod("getBusyThreadCount");
    }
    static TerrainProbe create(){
        try{return new TerrainProbe();}catch(ReflectiveOperationException|LinkageError|RuntimeException unavailable){return null;}
    }
    Sample sample(Object world){
        if(failed)return new Sample(false,-1,false,-1);
        try{
            Object renderer=getInstance.invoke(null);
            if(renderer==null||getWorld.invoke(renderer)!=world)return new Sample(true,0,false,-1);
            Object manager=getManager.invoke(renderer);
            if(manager==null||Boolean.TRUE.equals(shadow.invoke(renderer)))return new Sample(true,0,false,-1);
            Object builder=getBuilder.invoke(manager);
            if(builder==null)return new Sample(true,0,false,-1);
            int jobs=((Number)busy.invoke(builder)).intValue();
            int sections=((Number)visible.invoke(renderer)).intValue();
            boolean empty=Boolean.TRUE.equals(complete.invoke(renderer));
            return new Sample(true,sections,empty&&jobs==0,jobs);
        }catch(ReflectiveOperationException|LinkageError|RuntimeException unavailable){
            failed=true;return new Sample(false,-1,false,-1);
        }
    }
}
