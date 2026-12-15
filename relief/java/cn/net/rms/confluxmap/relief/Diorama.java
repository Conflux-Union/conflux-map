package cn.net.rms.confluxmap.relief;

//#if MC>=260102
import net.minecraft.resources.Identifier;
//#endif
//#if MC<=12111
//$$ import net.minecraft.util.Identifier;
//#endif
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Conflux Map's renderer is adapted from
 * <a href="https://github.com/SunkenInTime/diorama">Diorama</a> by Dara Adedeji (SunkenInTime).
 * Upstream revision 06f49d38c57a32531b15d2a8ca944658e3593224, MIT license.
 * See META-INF/licenses/diorama.txt for the original notice.
 */
public final class Diorama {
	public static final String UPSTREAM_URL = "https://github.com/SunkenInTime/diorama";
	public static final String MOD_ID = "confluxmap_relief";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	/** Extra logging, on with -Ddiorama.debug=true or DIORAMA_DEBUG=1. */
	public static final boolean DEBUG = Boolean.getBoolean("confluxmap.relief.debug") || "1".equals(System.getenv("CONFLUX_RELIEF_DEBUG"));

	private Diorama() {
	}

	public static Identifier id(String path) {
        //#if MC>=260102
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
        //#endif
        //#if MC>=12101 && MC<=12111
		//$$ return Identifier.of(MOD_ID, path);
        //#endif
        //#if MC<=12006
		//$$ return new net.minecraft.util.Identifier(MOD_ID, path);
        //#endif
	}
}
