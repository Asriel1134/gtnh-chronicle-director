package audit;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.discovery.asm.ASMModParser;
import cpw.mods.fml.common.eventhandler.ASMEventHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Runs real Forge 1614 discovery and generated subscription dispatch.
 *  The disabled guard is intentional; this does not open a replay or render.
 */
public final class ForgeDiscovery {
    public static void main(String[] args) throws Exception {
        String entry = "cn.gtnh.chronicle.director.DirectorMod";
        int n = 0;
        boolean found = false;
        try (ZipFile file = new ZipFile(args[0])) {
            for (Enumeration<? extends ZipEntry> it = file.entries(); it.hasMoreElements(); ) {
                ZipEntry z = it.nextElement();
                if (!z.getName().endsWith(".class")) continue;
                try (InputStream in = file.getInputStream(z)) {
                    ASMModParser p = new ASMModParser(in);
                    p.validate();
                    n++;
                    if (entry.equals(p.getASMType().getClassName())) {
                        if (!p.getAnnotations().toString().contains("chronicle_director")) {
                            throw new AssertionError("Forge parser did not discover Director");
                        }
                        found = true;
                    }
                }
            }
        }
        if (!found || n < 1) throw new AssertionError("No FML entry");
        Class<?> modType = Class.forName(entry);
        Mod metadata = modType.getAnnotation(Mod.class);
        if (metadata == null || !"chronicle_director".equals(metadata.modid())
            || !"1.0.3".equals(metadata.version()) || !"*".equals(metadata.acceptableRemoteVersions())
            || !"[1.7.10]".equals(metadata.acceptedMinecraftVersions())) {
            throw new AssertionError("Bad remote or version metadata");
        }
        Object mod = modType.getConstructor().newInstance();
        Field failed = modType.getDeclaredField("failedInit");
        failed.setAccessible(true);
        failed.setBoolean(mod, true);
        Method tick = modType.getMethod("tick", TickEvent.ClientTickEvent.class);
        if (!tick.isAnnotationPresent(SubscribeEvent.class)) throw new AssertionError("Missing tick subscription");
        ASMEventHandler wrapper = new ASMEventHandler(mod, tick, null);
        wrapper.invoke(new TickEvent.ClientTickEvent(TickEvent.Phase.START));
        wrapper.invoke(new TickEvent.ClientTickEvent(TickEvent.Phase.END));
        Method frame=modType.getMethod("frame",TickEvent.RenderTickEvent.class);
        if(!frame.isAnnotationPresent(SubscribeEvent.class))throw new AssertionError("Missing frame subscription");
        ASMEventHandler renderEnd=new ASMEventHandler(mod,frame,null);
        renderEnd.invoke(new TickEvent.RenderTickEvent(TickEvent.Phase.END,0f));
        System.out.println("REAL_FORGE_1614_DISCOVERY_AND_DISABLED_DISPATCH_PASS classes=" + n);
    }
}
