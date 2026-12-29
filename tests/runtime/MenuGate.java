package audit;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Construct actual Custom-Main-Menu 1.14.1 and MC 1.7.10 SRG menu objects.
 * The client/world reference container is a test fixture only, not a game.
 */
public final class MenuGate {
    public static final class ClientFields {
        public Object world;
        public Object display;
    }

    public static void main(String[] args) throws Exception {
        Class<?> adapter = Class.forName("cn.gtnh.chronicle.director.ReplayAdapter");
        Method gate = adapter.getDeclaredMethod("isMainMenu", Object.class);
        gate.setAccessible(true);
        Class<?> config = Class.forName("lumien.custommainmenu.configuration.GuiConfig");
        Class<?> custom = Class.forName("lumien.custommainmenu.gui.GuiCustom");
        Object cfg = config.getConstructor().newInstance();
        Object gui = custom.getConstructor(config).newInstance(cfg);
        Field name = config.getField("name");
        Class<?> mainClass = Class.forName("cn.gtnh.chronicle.director.DirectorMod");
        Object main = mainClass.getConstructor().newInstance();
        ClientFields fields = new ClientFields();
        for (String n : new String[] {"mc", "world", "screen"}) {
            Field field = mainClass.getDeclaredField(n);
            field.setAccessible(true);
            field.set(main, "mc".equals(n) ? fields : ClientFields.class.getField("world".equals(n) ? "world" : "display"));
        }
        Method ownGate = mainClass.getDeclaredMethod("atMenu"); ownGate.setAccessible(true);
        fields.display = gui;
        for (String n : new String[] {"mainmenu", "options", "multiplayer", "pause", null}) {
            name.set(cfg, n);
            Boolean expected = Boolean.valueOf("mainmenu".equals(n));
            if (!expected.equals(gate.invoke(null, gui)) || !expected.equals(ownGate.invoke(main))) {
                throw new AssertionError("Incorrect CMM menu gate: " + n);
            }
        }
        fields.display = Class.forName("net.minecraft.client.gui.GuiScreen").getConstructor().newInstance();
        if (Boolean.TRUE.equals(gate.invoke(null, fields.display)) || Boolean.TRUE.equals(ownGate.invoke(main))) {
            throw new AssertionError("Ordinary GUI accepted");
        }
        fields.display = null;
        if (Boolean.TRUE.equals(gate.invoke(null, (Object) null)) || Boolean.TRUE.equals(ownGate.invoke(main))) {
            throw new AssertionError("No GUI accepted");
        }
        fields.display = gui;
        name.set(cfg, "mainmenu");
        fields.world = new Object();
        if (Boolean.TRUE.equals(ownGate.invoke(main))) throw new AssertionError("Open world accepted");
        System.out.println("ACTUAL_MC_CMM_MENU_GATE_PASS");
    }
}
