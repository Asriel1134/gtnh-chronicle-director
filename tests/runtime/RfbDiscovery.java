package audit;
import com.gtnewhorizons.retrofuturabootstrap.Main;
import com.gtnewhorizons.retrofuturabootstrap.RfbSystemClassLoader;
import java.lang.reflect.Method;

/** Actual GTNH lwjgl3ify 3.1.0 bundled RFB classloader. No client GL boot. */
public final class RfbDiscovery {
    public static void main(String[] args) throws Exception {
        Main.compatLoader = (RfbSystemClassLoader) ClassLoader.getSystemClassLoader();
        Main.launchLoader = Main.compatLoader.getChildLoader();
        ClassLoader child = (ClassLoader) Main.launchLoader;
        Thread.currentThread().setContextClassLoader(child);
        Class<?> fixture = Class.forName("audit.ForgeDiscovery", true, child);
        if (fixture.getClassLoader() != child) throw new AssertionError("Not actual RFB child");
        Method method = fixture.getMethod("main", String[].class);
        method.invoke(null, (Object) args);
        Class<?> director = Class.forName("cn.gtnh.chronicle.director.DirectorMod", false, child);
        if (director.getClassLoader() != child || director.getModule().isNamed()) {
            throw new AssertionError("Unexpected RFB classloader");
        }
        System.out.println("REAL_RFB_DISCOVERY_PASS RFB=" + Main.rfbVersion() + " Java=" + System.getProperty("java.version"));
    }
}
