package cn.net.rms.confluxmap.relief.mixin;

//#if MC>=260102
import net.minecraft.world.level.biome.BiomeManager;
//#endif
//#if MC<=12111
//$$ import net.minecraft.world.biome.source.BiomeAccess;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The hashed world seed a server sends with each level, which tells its worlds apart. */
//#if MC>=260102
@Mixin(BiomeManager.class)
//#endif
//#if MC<=12111
//$$ @Mixin(BiomeAccess.class)
//#endif
public interface BiomeManagerAccessor {
    //#if MC>=260102
	@Accessor("biomeZoomSeed")
    //#endif
    //#if MC<=12111
	//$$ @Accessor("seed")
    //#endif
	long confluxrelief$biomeZoomSeed();
}
