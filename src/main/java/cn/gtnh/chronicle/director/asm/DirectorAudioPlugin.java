package cn.gtnh.chronicle.director.asm;

import java.util.Map;
import cpw.mods.fml.relauncher.IFMLLoadingPlugin;

/** After FML deobfuscation: names are MCP or SRG, descriptors use net.minecraft.*. */
@IFMLLoadingPlugin.Name("ChronicleDirectorSoundBridge")
@IFMLLoadingPlugin.MCVersion("1.7.10")
@IFMLLoadingPlugin.SortingIndex(1100)
@IFMLLoadingPlugin.TransformerExclusions({"cn.gtnh.chronicle.director.asm."})
public final class DirectorAudioPlugin implements IFMLLoadingPlugin {
    public String[] getASMTransformerClass(){return new String[]{DirectorAudioTransformer.class.getName()};}
    public String getModContainerClass(){return null;}
    public String getSetupClass(){return null;}
    public String getAccessTransformerClass(){return null;}
    public void injectData(Map<String,Object> data){}
}
