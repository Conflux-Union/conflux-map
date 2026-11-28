package cn.net.rms.confluxmap.gametest;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.ConfluxMapMod;
//$$ import cn.net.rms.confluxmap.core.model.TileKey;
//$$ import cn.net.rms.confluxmap.core.predict.PredictionTileService;
//$$ import cn.net.rms.confluxmap.nativepredict.GpuBackend;
//$$ import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
//$$ import cn.net.rms.confluxmap.mc.render.TileTextureManager;
//$$ import java.util.Set;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
//#endif

/**
 * Regression guard for the zoom round trip, running ungated in the standard gametest lane:
 * a zoom must never show the bare map background. The metric: for every viewport tile - the
 * predicted key and its real twin separately - a frame is exposed when the tile's own plane
 * has nothing served for it: not its own key, not any coarser ancestor, not any finer
 * descendant. A real tile that composed to zero alpha is served without a texture, so it
 * covers its cell the way its transparent texture used to.
 *
 * <p>Scenario A pins LOD 1, fires {@code refreshLiveCoverage}, zooms to LOD 2 under a cache
 * limit below the LOD 1 working set, then zooms back, and keeps its {@code == 0} assertion.
 * The count is timing-sensitive: a nonzero value can be a timing flake, so re-run before
 * bisecting. Scenario B pins LOD 0 from a cold cache and zooms straight to LOD 2; it carries
 * no assertion and its count is a recorded trend number only, because on this metric it
 * cannot reach zero: the first frame after the jump counts positions whose only resident
 * coverage is a LOD 0 grandchild and positions with nothing resident until their LOD 2 tile
 * uploads.
 *
 * <p>The metric has limits: it never consults {@code PredictionTileService#compositionCurrent},
 * so it does not see a stale predicted stand-in being planned below the real plane; it is
 * looser than the screen, which draws one stretched ancestor or the resident descendants
 * level by level, and a resident key draws on some plane regardless of staleness - so a zero
 * is not proof of safety either. {@code -Pe2eBackend=cpu|gpu} pins the prediction backend;
 * unset keeps the configured value.
 */
//#if MC>=12104
//$$ @SuppressWarnings("UnstableApiUsage")
//$$ public final class LodZoomRoundTripGameTest implements FabricClientGameTest {
//$$     /** Cap on one scenario's counting window; the count stops early once residency returns. */
//$$     private static final int SETTLE_TICKS = 1200;
//$$     private static final double LOD1_SCALE = 2.0;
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
//$$         final ConfluxMapClient client = TileGametestSupport.configureClient();
//$$         applyBackendOverride(client);
//$$         final PredictionTileService prediction = client.predictionTileService();
//$$         final TileTextureManager textures = client.tileTextureManager();
//$$         TileGametestSupport.awaitWorldSettled(context, world);
//$$         logBackend();
//$$         // The small test window at GUI scale 1 makes each scenario's viewport wide enough
//$$         // for its working set to matter against the cache limits below.
//$$         TileGametestSupport.pinGuiScale(context);
//$$         TileGametestSupport.openMap(context);
//$$         TileGametestSupport.setScale(context, prediction, LOD1_SCALE, 1);
//$$         final int defaultLimit = client.config().gpuTileCacheLimit;
//$$
//$$         // A: coarse -> fine -> coarse. The fine pass runs with a cache sized below the
//$$         // LOD 1 working set, so the trip back must rebuild LOD 1 while nothing finer is
//$$         // left on the GPU to cover for it.
//$$         final Set<TileKey> lod1Keys = TileGametestSupport.viewportKeys(prediction);
//$$         final int fineLimit = Math.max(16, prediction.viewportTilesForTest().size());
//$$         TileGametestSupport.resetCache(context, client, textures, fineLimit);
//$$         if (!TileGametestSupport.awaitAllServed(context, lod1Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "scenario A: LOD1 working set was never fully served (tiles="
//$$                     + lod1Keys.size() + " limit=" + fineLimit + ")"
//$$             );
//$$         }
//$$         prediction.refreshLiveCoverage();
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD2_SCALE, 2);
//$$         final boolean lod2Loaded = TileGametestSupport.awaitAllServed(
//$$             context, TileGametestSupport.viewportKeys(prediction), textures
//$$         );
//$$         TileGametestSupport.setScale(context, prediction, LOD1_SCALE, 1);
//$$         final int exposedA = countExposedFrames(context, prediction, textures);
//$$         ConfluxMapMod.LOGGER.info(
//$$             "[lod-zoom-round-trip] scenario A: lod2Loaded={} cacheLimit={}", lod2Loaded, fineLimit
//$$         );
//$$
//$$         // B: fine -> coarse from a cold cache at the default limit; the coarse viewport's
//$$         // outer positions have nothing finer on the GPU while their regions still load.
//$$         TileGametestSupport.resetCache(context, client, textures, defaultLimit);
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD0_SCALE, 0);
//$$         final Set<TileKey> lod0Keys = TileGametestSupport.viewportKeys(prediction);
//$$         if (!TileGametestSupport.awaitAllServed(context, lod0Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "scenario B: LOD0 working set was never fully served (tiles="
//$$                     + lod0Keys.size() + ")"
//$$             );
//$$         }
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD2_SCALE, 2);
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
//$$     /** Counts ticks where some viewport tile's own plane holds nothing served for it. */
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
//$$             final Set<TileKey> served = TileGametestSupport.servedTextures(textures);
//$$             boolean allCovered = true;
//$$             boolean anyExposed = false;
//$$             for (final TileKey predicted : viewport) {
//$$                 if (!TileGametestSupport.coveredByChain(predicted, served)
//$$                     || !TileGametestSupport.coveredByChain(
//$$                         TileGametestSupport.realTwin(predicted), served)) {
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
//$$ }
//#else
public final class LodZoomRoundTripGameTest {
    private LodZoomRoundTripGameTest() {}
}
//#endif
