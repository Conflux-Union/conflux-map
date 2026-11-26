package cn.net.rms.confluxmap.gametest;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.ConfluxMapMod;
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
//$$ import cn.net.rms.confluxmap.nativepredict.GpuBackend;
//$$ import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
//$$ import java.util.HashSet;
//$$ import java.util.Set;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
//#endif

/**
 * Regression guard for the zoom round trip, running ungated in the standard gametest lane:
 * a zoom must never show the bare map background. Every viewport tile - the predicted key
 * and its real twin separately - must be covered in every frame by its own plane's chain:
 * the key itself, any coarser ancestor, or any finer descendant. A frame counts as exposed
 * while any tile's chain is empty. Scenario A pins LOD 1, fires {@code refreshLiveCoverage},
 * zooms to LOD 2 under a cache limit below the LOD 1 working set, then zooms back; scenario
 * B pins LOD 0 from a cold cache at the default limit and zooms straight to LOD 2. Both
 * counts land in one log line.
 *
 * <p>Scenario A keeps its {@code == 0} assertion as the explicit guard of the round-trip
 * path, and the count is timing-sensitive: it read 0 in four of the five Step 0 baseline
 * runs and 1 in the fifth, 0 at {@code bea2f5d3}, and 0 in the fix wave's gated run
 * ({@code A=0 B=2}). A nonzero A in a standard-lane run may therefore be a flake rather
 * than a regression - re-run before bisecting. Scenario B carries no assertion: its
 * exposedFrames value is a recorded trend number only, because on this residency metric it
 * cannot reach zero. It read 2, 2, 1, 3, 1 in the five baseline runs, 1 at {@code bea2f5d3},
 * and 2 in the fix wave's gated run: the first frame after the two-level jump counts
 * positions whose only resident coverage is a LOD 0 grandchild (the screen stitches from
 * one level down) and positions with nothing resident at all until their LOD 2 tile uploads
 * on a worker after the switch frame.
 *
 * <p>These counts are not evidence of visible background exposure: the metric never consults
 * {@code PredictionTileService#compositionCurrent}, so it does not see a stale predicted
 * stand-in being planned below the real plane, and it is looser than the screen, counting
 * any resident ancestor or descendant at any level as coverage where the screen draws only
 * the one-level parent or the one-level children. A zero is not evidence of safety either:
 * a resident key draws on some plane regardless of staleness, which the count does not see.
 * {@code -Dconfluxmap.e2e.backend=cpu|gpu} pins the prediction backend for baseline runs;
 * unset keeps the configured value.
 */
//#if MC>=12104
//$$ @SuppressWarnings("UnstableApiUsage")
//$$ public final class LodZoomRoundTripGameTest implements FabricClientGameTest {
//$$     private static final int WORLD_TICKS = 600;
//$$     private static final int LOAD_TICKS = 1200;
//$$     /** Cap on one scenario's counting window; the count stops early once residency returns. */
//$$     private static final int SETTLE_TICKS = 1200;
//$$     /** BALANCED slope 1.0 makes scale 2^lod pin the displayed LOD exactly. */
//$$     private static final double LOD0_SCALE = 1.0;
//$$     private static final double LOD1_SCALE = 2.0;
//$$     private static final double LOD2_SCALE = 4.0;
//$$
//$$     @Override
//$$     public void runTest(final ClientGameTestContext context) {
//$$         try (
//$$             TestSingleplayerContext world = context.worldBuilder()
//$$                 .setUseConsistentSettings(false)
//$$                 .adjustSettings(creator -> {
//$$                     creator.setSeed("146008555");
//$$                     creator.setWorldType(creator.getNormalWorldTypes().get(0));
//$$                 })
//$$                 .create()
//$$         ) {
//$$             runScenarios(context, world);
//$$         }
//$$     }
//$$
//$$     private static void runScenarios(
//$$         final ClientGameTestContext context, final TestSingleplayerContext world
//$$     ) {
//$$         final ConfluxMapClient client = ConfluxMapClient.get();
//$$         client.config().predictionEnabled = true;
//$$         client.config().predictionViewMode = PredictionViewMode.EVERYWHERE;
//$$         client.config().minimapEnabled = false;
//$$         client.config().mapQuality = ConfluxConfig.MapQuality.BALANCED;
//$$         applyBackendOverride(client);
//$$         final PredictionTileService prediction = client.predictionTileService();
//$$         final TileTextureManager textures = client.tileTextureManager();
//$$         context.waitFor(waitClient -> waitClient.world != null, WORLD_TICKS);
//$$         context.waitFor(waitClient -> MinecraftAccess.screen(waitClient) == null, WORLD_TICKS);
//$$         context.waitTicks(20);
//$$         logBackend();
//$$         // Freeze random ticks so real-tile recompositions are never mistaken for churn.
//$$         world.getServer().runCommand("gamerule randomTickSpeed 0");
//$$         // The small test window at GUI scale 1 makes each scenario's viewport wide enough
//$$         // for its working set to matter against the cache limits below.
//$$         context.runOnClient(minecraft -> {
//$$             final var options = minecraft.options;
//$$             options.getGuiScale().setValue(1);
            //#if MC>=260100
//$$             minecraft.resizeGui();
            //#else
//$$             minecraft.onResolutionChanged();
            //#endif
//$$         });
//$$         openMap(context, prediction);
//$$         final int defaultLimit = client.config().gpuTileCacheLimit;
//$$
//$$         // A: coarse -> fine -> coarse. The fine pass runs with a cache sized below the
//$$         // LOD 1 working set, so the trip back must rebuild LOD 1 while nothing finer is
//$$         // left on the GPU to cover for it.
//$$         final Set<TileKey> lod1Keys = viewportKeys(prediction);
//$$         final int fineLimit = Math.max(16, prediction.viewportTilesForTest().size());
//$$         resetCache(context, client, textures, fineLimit);
//$$         if (!awaitFullResidency(context, lod1Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "scenario A: LOD1 working set never became fully resident (tiles="
//$$                     + lod1Keys.size() + " limit=" + fineLimit + ")"
//$$             );
//$$         }
//$$         prediction.refreshLiveCoverage();
//$$         setScale(context, prediction, LOD2_SCALE, 2);
//$$         final boolean lod2Loaded = awaitFullResidency(context, viewportKeys(prediction), textures);
//$$         setScale(context, prediction, LOD1_SCALE, 1);
//$$         final int exposedA = countExposedFrames(context, prediction, textures);
//$$         ConfluxMapMod.LOGGER.info(
//$$             "[lod-zoom-round-trip] scenario A: lod2Loaded={} cacheLimit={}", lod2Loaded, fineLimit
//$$         );
//$$
//$$         // B: fine -> coarse from a cold cache at the default limit; the coarse viewport's
//$$         // outer positions have nothing finer on the GPU while their regions still load.
//$$         resetCache(context, client, textures, defaultLimit);
//$$         setScale(context, prediction, LOD0_SCALE, 0);
//$$         final Set<TileKey> lod0Keys = viewportKeys(prediction);
//$$         if (!awaitFullResidency(context, lod0Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "scenario B: LOD0 working set never became fully resident (tiles="
//$$                     + lod0Keys.size() + ")"
//$$             );
//$$         }
//$$         setScale(context, prediction, LOD2_SCALE, 2);
//$$         final int exposedB = countExposedFrames(context, prediction, textures);
//$$
//$$         ConfluxMapMod.LOGGER.info("LodZoomRoundTrip exposedFrames A={} B={}", exposedA, exposedB);
//$$         if (exposedA != 0) {
//$$             throw new AssertionError(
//$$                 "scenario A (LOD1 -> refresh -> LOD2 -> LOD1): a zoom round trip must never"
//$$                     + " expose the background, exposedFrames=" + exposedA
//$$             );
//$$         }
//$$     }
//$$
//$$     /** Applies {@code -Pe2eBackend=cpu|gpu} (pinned-backend baseline runs; default keeps the config value). */
//$$     private static void applyBackendOverride(final ConfluxMapClient client) {
//$$         final String raw = System.getProperty("confluxmap.e2e.backend");
//$$         if (raw == null || raw.isBlank()) {
//$$             return;
//$$         }
//$$         final PredictionBackend backend = "cpu".equalsIgnoreCase(raw.trim())
//$$             ? PredictionBackend.CPU : PredictionBackend.GPU;
//$$         client.config().predictionBackend = backend;
//$$         GpuBackend.configure(backend);
//$$     }
//$$
//$$     /** The engine actually serving the run, so a pinned run proves its pin in the log. */
//$$     private static void logBackend() {
//$$         final GpuBackend.GpuStats stats = GpuBackend.stats();
//$$         if (stats == null) {
//$$             ConfluxMapMod.LOGGER.info("[lod-zoom-round-trip] backend=unavailable");
//$$             return;
//$$         }
//$$         ConfluxMapMod.LOGGER.info(
//$$             "[lod-zoom-round-trip] backend={} device='{}'",
//$$             GpuBackend.engineModeLabel(stats.engineMode()), stats.device()
//$$         );
//$$     }
//$$
//$$     /** Empties the texture cache and applies the phase's cache limit. */
//$$     private static void resetCache(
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
//$$     private static void openMap(
//$$         final ClientGameTestContext context, final PredictionTileService prediction
//$$     ) {
//$$         context.getInput().pressKey(Keys.M);
//$$         context.waitForScreen(FullscreenMapScreen.class);
//$$         setScale(context, prediction, LOD1_SCALE, 1);
//$$     }
//$$
//$$     /** Publishes the scale and waits until the prediction viewport reports the matching LOD. */
//$$     private static void setScale(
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
//$$     private static Set<TileKey> viewportKeys(final PredictionTileService prediction) {
//$$         final Set<TileKey> keys = new HashSet<>();
//$$         for (final TileKey predicted : prediction.viewportTilesForTest()) {
//$$             keys.add(predicted);
//$$             keys.add(realTwin(predicted));
//$$         }
//$$         return keys;
//$$     }
//$$
//$$     private static TileKey realTwin(final TileKey predicted) {
//$$         return new TileKey(
//$$             predicted.world(), predicted.dimension(),
//$$             PredictedTileKeys.realLayerId(predicted.layerId()),
//$$             predicted.lod(), predicted.tileX(), predicted.tileZ()
//$$         );
//$$     }
//$$
//$$     private static boolean awaitFullResidency(
//$$         final ClientGameTestContext context,
//$$         final Set<TileKey> keys,
//$$         final TileTextureManager textures
//$$     ) {
//$$         for (int waited = 0; waited < LOAD_TICKS; waited++) {
//$$             if (context.computeOnClient(minecraft -> textures.residentTexturesForTest().containsAll(keys))) {
//$$                 return true;
//$$             }
//$$             context.waitTick();
//$$         }
//$$         return false;
//$$     }
//$$
//$$     /** Counts ticks where some viewport tile's own-plane chain has no resident texture. */
//$$     private static int countExposedFrames(
//$$         final ClientGameTestContext context,
//$$         final PredictionTileService prediction,
//$$         final TileTextureManager textures
//$$     ) {
//$$         final int[] exposed = {0};
//$$         final int[] ticks = {0};
//$$         context.waitFor(waitClient -> {
//$$             final Set<TileKey> viewport = prediction.viewportTilesForTest();
//$$             if (viewport.isEmpty()) {
//$$                 return ++ticks[0] >= SETTLE_TICKS;
//$$             }
//$$             final Set<TileKey> resident = textures.residentTexturesForTest();
//$$             boolean allCovered = true;
//$$             boolean anyExposed = false;
//$$             for (final TileKey predicted : viewport) {
//$$                 if (!coveredByChain(predicted, resident)
//$$                     || !coveredByChain(realTwin(predicted), resident)) {
//$$                     allCovered = false;
//$$                     anyExposed = true;
//$$                 }
//$$             }
//$$             if (anyExposed) {
//$$                 exposed[0]++;
//$$             }
//$$             return allCovered || ++ticks[0] >= SETTLE_TICKS;
//$$         }, SETTLE_TICKS + 40);
//$$         return exposed[0];
//$$     }
//$$
//$$     /** The key itself, any coarser ancestor, or any finer descendant of the same plane. */
//$$     private static boolean coveredByChain(final TileKey key, final Set<TileKey> resident) {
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
//$$     private static TileKey samePlane(final TileKey key, final int lod, final int tileX, final int tileZ) {
//$$         return new TileKey(key.world(), key.dimension(), key.layerId(), lod, tileX, tileZ);
//$$     }
//$$ }
//#else
public final class LodZoomRoundTripGameTest {
    private LodZoomRoundTripGameTest() {}
}
//#endif
