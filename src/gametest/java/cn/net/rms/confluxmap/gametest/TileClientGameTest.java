package cn.net.rms.confluxmap.gametest;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.core.config.ConfluxConfig;
//$$ import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
//$$ import cn.net.rms.confluxmap.nativepredict.GpuBackend;
//$$ import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
//#endif

/**
 * Runs {@link TileTextureEvictionGuardGameTest}, {@link TileExposureGameTest}, and
 * {@link LodZoomRoundTripGameTest} inside one fixed normal world so each version pays world
 * generation and shutdown once.
 */
//#if MC>=12104
//$$ @SuppressWarnings("UnstableApiUsage")
//$$ public final class TileClientGameTest implements FabricClientGameTest {
//$$     private static final String WORLD_SEED = "146008555";
//$$
//$$     @Override
//$$     public void runTest(final ClientGameTestContext context) {
//$$         try (
//$$             TestSingleplayerContext world = context.worldBuilder()
//$$                 .setUseConsistentSettings(false)
//$$                 .adjustSettings(creator -> {
//$$                     creator.setSeed(WORLD_SEED);
//$$                     creator.setWorldType(creator.getNormalWorldTypes().get(0));
//$$                 })
//$$                 .create()
//$$         ) {
//$$             TileGametestSupport.awaitWorldSettled(context, world);
//$$             final ConfluxMapClient client = ConfluxMapClient.get();
//$$             final ConfluxConfig config = client.config();
//$$             final int initialGuiScale = TileGametestSupport.guiScale(context);
//$$             final int initialCacheLimit = config.gpuTileCacheLimit;
//$$             final ConfluxConfig.MapQuality initialMapQuality = config.mapQuality;
//$$             final boolean initialMinimapEnabled = config.minimapEnabled;
//$$             final boolean initialPredictionEnabled = config.predictionEnabled;
//$$             final PredictionViewMode initialViewMode = config.predictionViewMode;
//$$             final PredictionBackend initialBackend = config.predictionBackend;
//$$             try {
//$$                 // Eviction guard runs first: phases A and B require the default GUI scale before phase C pins scale 1.
//$$                 TileTextureEvictionGuardGameTest.runInWorld(context);
//$$                 TileExposureGameTest.runInWorld(context);
//$$                 LodZoomRoundTripGameTest.runInWorld(context);
//$$             } finally {
//$$                 TileGametestSupport.closeMap(context);
//$$                 config.gpuTileCacheLimit = initialCacheLimit;
//$$                 config.mapQuality = initialMapQuality;
//$$                 config.minimapEnabled = initialMinimapEnabled;
//$$                 config.predictionEnabled = initialPredictionEnabled;
//$$                 config.predictionViewMode = initialViewMode;
//$$                 config.predictionBackend = initialBackend;
//$$                 GpuBackend.configure(initialBackend);
//$$                 TileGametestSupport.setGuiScale(context, initialGuiScale);
//$$             }
//$$         }
//$$     }
//$$ }
//#else
public final class TileClientGameTest {
    private TileClientGameTest() {}
}
//#endif
