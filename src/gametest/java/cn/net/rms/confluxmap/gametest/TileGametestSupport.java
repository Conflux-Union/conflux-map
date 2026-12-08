package cn.net.rms.confluxmap.gametest;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.compat.Keys;
//$$ import cn.net.rms.confluxmap.compat.MinecraftAccess;
//$$ import cn.net.rms.confluxmap.core.config.ConfluxConfig;
//$$ import cn.net.rms.confluxmap.core.model.TileKey;
//$$ import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
//$$ import cn.net.rms.confluxmap.core.predict.PredictionTileService;
//$$ import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
//$$ import cn.net.rms.confluxmap.core.util.TileMath;
//$$ import cn.net.rms.confluxmap.mc.render.TileTextureManager;
//$$ import cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen;
//$$ import java.util.HashSet;
//$$ import java.util.Set;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
//#endif

/**
 * Helpers shared by {@code TileClientGameTest} and its sub-suites: fixed world settle timing,
 * viewport and texture-cache controls, and the same-plane residency chain.
 */
//#if MC>=12104
//$$ final class TileGametestSupport {
//$$     static final int WORLD_TICKS = 600;
//$$     static final int LOAD_TICKS = 1200;
//$$     /** BALANCED slope 1.0 makes scale 2^lod pin the displayed LOD exactly. */
//$$     static final double LOD0_SCALE = 1.0;
//$$     static final double LOD2_SCALE = 4.0;
//$$
//$$     private TileGametestSupport() {}
//$$
//$$     /** Returns the running client with prediction on, BALANCED quality and the minimap off. */
//$$     static ConfluxMapClient configureClient() {
//$$         final ConfluxMapClient client = ConfluxMapClient.get();
//$$         client.config().predictionEnabled = true;
//$$         client.config().predictionViewMode = PredictionViewMode.EVERYWHERE;
//$$         client.config().minimapEnabled = false;
//$$         client.config().mapQuality = ConfluxConfig.MapQuality.BALANCED;
//$$         return client;
//$$     }
//$$
//$$     /** Waits for the test world to load and settle, then freezes random ticks. */
//$$     static void awaitWorldSettled(
//$$         final ClientGameTestContext context, final TestSingleplayerContext world
//$$     ) {
//$$         context.waitFor(waitClient -> waitClient.world != null, WORLD_TICKS);
//$$         context.waitFor(waitClient -> MinecraftAccess.screen(waitClient) == null, WORLD_TICKS);
//$$         context.waitTicks(20);
//$$         // Freeze random ticks so real-tile recompositions are never mistaken for churn.
//$$         world.getServer().runCommand("gamerule randomTickSpeed 0");
//$$     }
//$$
//$$     static int guiScale(final ClientGameTestContext context) {
//$$         return context.computeOnClient(minecraft -> minecraft.options.getGuiScale().getValue());
//$$     }
//$$
//$$     static void setGuiScale(final ClientGameTestContext context, final int scale) {
//$$         context.runOnClient(minecraft -> {
//$$             final var options = minecraft.options;
//$$             options.getGuiScale().setValue(scale);
            //#if MC>=260100
//$$             minecraft.resizeGui();
            //#else
//$$             minecraft.onResolutionChanged();
            //#endif
//$$         });
//$$     }
//$$
//$$     /** Runs the client window at GUI scale 1 and re-applies the resolution change. */
//$$     static void pinGuiScale(final ClientGameTestContext context) {
//$$         setGuiScale(context, 1);
//$$     }
//$$
//$$     /** Empties the texture cache and applies the phase's cache limit. */
//$$     static void resetCache(
//$$         final ClientGameTestContext context,
//$$         final ConfluxMapClient client,
//$$         final TileTextureManager textures,
//$$         final int limit
//$$     ) {
//$$         context.runOnClient(minecraft -> {
//$$             textures.releaseAll();
//$$             client.config().gpuTileCacheLimit = limit;
//$$         });
//$$         context.waitTicks(5);
//$$     }
//$$
//$$     /** Opens the fullscreen map with the M keybind and waits for its screen. */
//$$     static void openMap(final ClientGameTestContext context) {
//$$         context.getInput().pressKey(Keys.M);
//$$         context.waitForScreen(FullscreenMapScreen.class);
//$$     }
//$$
//$$     static void closeMap(final ClientGameTestContext context) {
//$$         context.runOnClient(minecraft -> MinecraftAccess.setScreen(minecraft, null));
//$$         context.waitFor(waitClient -> MinecraftAccess.screen(waitClient) == null, 200);
//$$         context.waitTicks(10);
//$$     }
//$$
//$$     /** Publishes the scale and waits until the prediction viewport reports the matching LOD. */
//$$     static void setScale(
//$$         final ClientGameTestContext context,
//$$         final PredictionTileService prediction,
//$$         final double scale,
//$$         final int lod
//$$     ) {
//$$         context.runOnClient(minecraft -> {
//$$             if (MinecraftAccess.screen(minecraft) instanceof FullscreenMapScreen map) {
//$$                 map.setScaleForTest(scale);
//$$             }
//$$         });
//$$         for (int waited = 0; waited < 100; waited++) {
//$$             final Set<TileKey> keys = prediction.viewportTilesForTest();
//$$             if (!keys.isEmpty() && keys.iterator().next().lod() == lod) {
//$$                 return;
//$$             }
//$$             context.waitTick();
//$$         }
//$$         throw new AssertionError("prediction viewport never reported lod " + lod);
//$$     }
//$$
//$$     /** The tiles the fullscreen map binds every frame: each drawn real tile and its predicted twin. */
//$$     static Set<TileKey> viewportKeys(final PredictionTileService prediction) {
//$$         final Set<TileKey> keys = new HashSet<>();
//$$         for (final TileKey predicted : prediction.viewportTilesForTest()) {
//$$             keys.add(predicted);
//$$             keys.add(realTwin(predicted));
//$$         }
//$$         return keys;
//$$     }
//$$
//$$     static TileKey realTwin(final TileKey predicted) {
//$$         return new TileKey(
//$$             predicted.world(), predicted.dimension(),
//$$             PredictedTileKeys.realLayerId(predicted.layerId()),
//$$             predicted.lod(), predicted.tileX(), predicted.tileZ()
//$$         );
//$$     }
//$$
//$$     /**
//$$      * Every resident texture plus the real tiles tracked as composing to zero alpha, which
//$$      * are served without a texture and never become resident.
//$$      */
//$$     static Set<TileKey> servedTextures(final TileTextureManager textures) {
//$$         final Set<TileKey> served = textures.residentTexturesForTest();
//$$         served.addAll(textures.emptyTrackedTilesForTest());
//$$         return served;
//$$     }
//$$
//$$     /** Waits until every key holds a texture or is tracked as empty. */
//$$     static boolean awaitAllServed(
//$$         final ClientGameTestContext context,
//$$         final Set<TileKey> keys,
//$$         final TileTextureManager textures
//$$     ) {
//$$         for (int waited = 0; waited < LOAD_TICKS; waited++) {
//$$             if (context.computeOnClient(minecraft -> servedTextures(textures).containsAll(keys))) {
//$$                 return true;
//$$             }
//$$             context.waitTick();
//$$         }
//$$         return false;
//$$     }
//$$
//$$     /** The key itself, any coarser ancestor, or any finer descendant of the same plane. */
//$$     static boolean coveredByChain(final TileKey key, final Set<TileKey> resident) {
//$$         if (resident.contains(key)) {
//$$             return true;
//$$         }
//$$         for (int lod = key.lod() + 1; lod <= TileMath.MAX_LOD; lod++) {
//$$             final int shift = lod - key.lod();
//$$             if (resident.contains(samePlane(key, lod, key.tileX() >> shift, key.tileZ() >> shift))) {
//$$                 return true;
//$$             }
//$$         }
//$$         for (int shift = 1; shift <= key.lod(); shift++) {
//$$             final int lod = key.lod() - shift;
//$$             final int span = 1 << shift;
//$$             for (int dx = 0; dx < span; dx++) {
//$$                 for (int dz = 0; dz < span; dz++) {
//$$                     if (resident.contains(samePlane(
//$$                         key, lod, (key.tileX() << shift) + dx, (key.tileZ() << shift) + dz
//$$                     ))) {
//$$                         return true;
//$$                     }
//$$                 }
//$$             }
//$$         }
//$$         return false;
//$$     }
//$$
//$$     static TileKey samePlane(final TileKey key, final int lod, final int tileX, final int tileZ) {
//$$         return new TileKey(key.world(), key.dimension(), key.layerId(), lod, tileX, tileZ);
//$$     }
//$$ }
//#else
final class TileGametestSupport {
    private TileGametestSupport() {}
}
//#endif
