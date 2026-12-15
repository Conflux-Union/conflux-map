package cn.net.rms.confluxmap.mc.ui.screen;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Check the actual output of each version's resource and source selection. */
final class ReliefDistributionTest {
    private static final String ROOT = "/cn/net/rms/confluxmap/";

    private static String resource(String path) throws IOException {
        try (var input = ReliefDistributionTest.class.getResourceAsStream(path)) {
            assertNotNull(input, path);
            byte[] bytes = input.readAllBytes();
            assertTrue(bytes.length > 0, path);
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    @Test void mapHudAndExportUseTheTileRenderer() throws IOException {
        assertTrue(resource(ROOT + "mc/ui/screen/ReliefMapView.class").contains("confluxmap/relief/ReliefViewport"));
        assertTrue(resource(ROOT + "mc/ui/hud/MinimapHudRenderer.class").contains("confluxmap/relief/ReliefSession"));
        assertTrue(resource(ROOT + "mc/ui/screen/ReliefExportScreen.class").contains("confluxmap/relief/ReliefPngExport"));
        for (String name : List.of("bake/TileBaker", "bake/GpuMesher", "bake/BlockLooks", "render/MapViewport",
                "render/gpu/GpuTileBaker", "render/gpu/GlBakeBackend", "render/SavedChunkImport", "data/TileStore")) {
            resource(ROOT + "relief/" + name + ".class");
        }
    }

    @Test void clientHooksAndShaderStagesArePresent() throws IOException {
        var config = new Gson().fromJson(resource("/confluxmap-relief.mixins.json"), JsonObject.class);
        assertTrue(config.get("required").getAsBoolean());
        for (var hook : config.getAsJsonArray("client")) {
            resource(ROOT + "relief/mixin/" + hook.getAsString() + ".class");
        }
        for (String stage : List.of("fog.vsh", "fog.fsh", "tile.fsh", "tile_night.fsh", "balanced.fsh",
                "bake.vsh", "bake.fsh", "bake_composite.vsh", "bake_composite.fsh")) {
            String shader = resource("/assets/confluxmap_relief/shaders/core/" + stage);
            assertTrue(shader.startsWith("#version "), stage);
            assertFalse(shader.contains("//?"), stage);
            assertFalse(shader.contains("//#if MC"), stage);
            assertTrue(shader.contains("void main("), stage);
        }
        String include = resource("/assets/confluxmap_relief/shaders/include/bake.glsl");
        String depthFlag = "CONFLUX_RELIEF_DEPTH_ZERO_TO_ONE";
        assertTrue(resource(ROOT + "relief/render/gpu/GlBakeBackend.class").contains(depthFlag));
        assertTrue(include.contains("defined(" + depthFlag + ")"));
        assertTrue(include.contains("defined(RENDERPEARL_DEPTH_IS_ZERO_TO_ONE)"));
    }
}
