package cn.net.rms.confluxmap.gametest;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.ConfluxMapMod;
//$$ import cn.net.rms.confluxmap.compat.MinecraftAccess;
//$$ import cn.net.rms.confluxmap.core.model.TileKey;
//$$ import cn.net.rms.confluxmap.core.predict.PredictionTileService;
//$$ import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
//$$ import cn.net.rms.confluxmap.core.util.TileMath;
//$$ import cn.net.rms.confluxmap.mc.render.TileTextureManager;
//$$ import cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen;
//$$ import java.util.ArrayList;
//$$ import java.util.LinkedHashSet;
//$$ import java.util.List;
//$$ import java.util.Set;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
//#endif

/**
 * Exposure sentinel for the fullscreen map, running ungated in the standard gametest lane.
 * Per sampled frame it reads the {@link FramePlanner.FramePlan}
 * the screen actually drew from ({@code FullscreenMapScreen#lastPlanForTest}) and counts, per
 * viewport slot, every finest-level cell (a LOD 0 tile) of the slot's rectangle that no op of
 * that plan covers - the draw rule, not pixels, so it measures what the planner decided to draw.
 * Two scenarios on one round trip: the jump (a cold texture cache, the LOD 0 working set
 * resident, then the straight switch to LOD 2) and the return (back to LOD 0). Each scenario
 * prints one line,
 * {@code [tile-exposure] <scenario>: frames=<n> cells=<n> exposedCells=<n> violations=<n>}.
 *
 * <p>Each scenario asserts zero violations. A violation is an exposed cell whose own chain - its
 * LOD 0 tile, its parent, any coarser ancestor of the same plane - holds a resident texture at any
 * level: that cell has something that could draw it and must never be left uncovered. A resident
 * texture elsewhere in the slot does not count for the cell; a cell with nothing resident anywhere
 * in its chain is counted in {@code exposedCells} only. A real tile that composed to zero alpha is
 * served without a texture: it counts as exact and never as a violation, since it has nothing
 * that could draw. The jump scenario also forces its window:
 * with the LOD 0 working set resident it drops every coarser texture
 * ({@code TileTextureManager#releaseAboveLod0ForTest} - coarser levels such as the blur backdrop's
 * LOD 1 or the prediction plane's mip parents otherwise cover the same cells a one-level stitch
 * would) and holds the uploads ({@code TileTextureManager#holdUploadsForTest}) across the first
 * {@code HOLD_FRAMES} sampled frames, so the composed LOD 2 tiles stay queued and those frames see
 * non-EXACT LOD 2 slots whose deepest resident level is LOD 0 - a state only the descendant
 * stitching can cover. At least one such frame must be sampled, so a run that missed the window
 * fails instead of passing on nothing. With the planner's level-by-level descendant stitching in
 * place both scenarios hold; reverting the stitching fails the jump scenario's assertion again -
 * the red that shows the metric discriminates.
 */
//#if MC>=12104
//$$ @SuppressWarnings("UnstableApiUsage")
//$$ public final class TileExposureGameTest implements FabricClientGameTest {
//$$     /** Cap on one scenario's sampling window; the jump exposure is structural, not a race. */
//$$     private static final int SAMPLE_TICKS = 400;
//$$     /** Stop sampling once every sampled frame has been fully exact and unexposed this long. */
//$$     private static final int QUIET_TICKS = 40;
//$$     /**
//$$      * Sampled frames the jump scenario holds uploads for, so the LOD0-to-LOD2 window spans
//$$      * ticks instead of racing inside one.
//$$      */
//$$     private static final int HOLD_FRAMES = 5;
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
//$$         final PredictionTileService prediction = client.predictionTileService();
//$$         final TileTextureManager textures = client.tileTextureManager();
//$$         TileGametestSupport.awaitWorldSettled(context, world);
//$$         // The small test window at GUI scale 1 keeps the viewport a known, fixed slot grid.
//$$         TileGametestSupport.pinGuiScale(context);
//$$         TileGametestSupport.openMap(context);
//$$         final int defaultLimit = client.config().gpuTileCacheLimit;
//$$
//$$         // Jump: a cold texture cache, the LOD 0 working set resident, then the straight
//$$         // switch to LOD 2. A LOD 2 slot whose LOD 0 grandchildren are resident must draw
//$$         // from them, not sit exposed.
//$$         TileGametestSupport.resetCache(context, client, textures, defaultLimit);
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD0_SCALE, 0);
//$$         final Set<TileKey> lod0Keys = TileGametestSupport.viewportKeys(prediction);
//$$         if (!TileGametestSupport.awaitAllServed(context, lod0Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "jump: LOD0 working set was never fully served (tiles="
//$$                     + lod0Keys.size() + " limit=" + defaultLimit + ")"
//$$             );
//$$         }
//$$         // Force the window: while LOD0 composes, coarser tiles
//$$         // (the blur backdrop's LOD1, the prediction plane's mip parents) become resident
//$$         // and a one-level stitch would cover the same cells the level-by-level stitch does.
//$$         // Drop everything above LOD0 and hold the uploads atomically, so a non-EXACT slot
//$$         // whose deepest resident level is LOD0 is covered only by the stitching.
//$$         context.runOnClient(minecraft -> {
//$$             textures.releaseAboveLod0ForTest();
//$$             textures.holdUploadsForTest(true);
//$$         });
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD2_SCALE, 2);
//$$         final Sample jump = sampleScenario(context, prediction, textures, 2, HOLD_FRAMES);
//$$
//$$         // Return: back to LOD 0, whose textures the release kept; wait for the working
//$$         // set as a guard, then expect fully exact.
//$$         TileGametestSupport.setScale(context, prediction, TileGametestSupport.LOD0_SCALE, 0);
//$$         if (!TileGametestSupport.awaitAllServed(context, lod0Keys, textures)) {
//$$             throw new AssertionError(
//$$                 "return: LOD0 working set was never served again (tiles=" + lod0Keys.size() + ")"
//$$             );
//$$         }
//$$         final Sample returnSample = sampleScenario(context, prediction, textures, 0, 0);
//$$
//$$         ConfluxMapMod.LOGGER.info(
//$$             "[tile-exposure] jump: frames={} cells={} exposedCells={} violations={}",
//$$             jump.frames, jump.cells, jump.exposedCells, jump.violations
//$$         );
//$$         ConfluxMapMod.LOGGER.info(
//$$             "[tile-exposure] return: frames={} cells={} exposedCells={} violations={}",
//$$             returnSample.frames, returnSample.cells, returnSample.exposedCells, returnSample.violations
//$$         );
//$$
//$$         if (!jump.sawNonExact || jump.stitchedSlot == null) {
//$$             throw new AssertionError(
//$$                 "jump: no sampled frame showed a non-EXACT slot with a resident LOD0 cell"
//$$                     + " under it; the run missed the held LOD0-to-LOD2 window (sawNonExact="
//$$                     + jump.sawNonExact + ", stitchedSlot=" + jump.stitchedSlot + ")"
//$$             );
//$$         }
//$$         assertNoExposedResidentCells(jump, "jump");
//$$         assertNoExposedResidentCells(returnSample, "return");
//$$     }
//$$
//$$     private static FullscreenMapScreen fullscreenScreen(final ClientGameTestContext context) {
//$$         return context.computeOnClient(minecraft ->
//$$             MinecraftAccess.screen(minecraft) instanceof FullscreenMapScreen map ? map : null);
//$$     }
//$$
//$$     /**
//$$      * Samples frames until the plan has been fully exact and unexposed for {@link #QUIET_TICKS}
//$$      * consecutive ticks or {@link #SAMPLE_TICKS} frames have been counted. When
//$$      * {@code releaseHoldAfterFrames} is positive, the upload hold is released once that many
//$$      * frames have been sampled (the jump scenario samples its first frames under the hold);
//$$      * releasing again past that point is harmless, so the hold can never leak into the next
//$$      * scenario.
//$$      */
//$$     private static Sample sampleScenario(
//$$         final ClientGameTestContext context,
//$$         final PredictionTileService prediction,
//$$         final TileTextureManager textures,
//$$         final int lod,
//$$         final int releaseHoldAfterFrames
//$$     ) {
//$$         final FullscreenMapScreen screen = fullscreenScreen(context);
//$$         if (screen == null) {
//$$             throw new AssertionError("fullscreen map screen closed before sampling lod " + lod);
//$$         }
//$$         final Sample sample = new Sample();
//$$         final int[] quiet = {0};
//$$         context.waitFor(waitClient -> {
//$$             if (releaseHoldAfterFrames > 0 && sample.frames >= releaseHoldAfterFrames) {
//$$                 textures.holdUploadsForTest(false);
//$$             }
//$$             final FramePlanner.FramePlan plan = screen.lastPlanForTest();
//$$             if (plan == null || !planIsForLod(plan, lod)) {
//$$                 return false;
//$$             }
//$$             sampleFrame(plan, prediction, textures, sample);
//$$             if (sample.exposedCellsThisFrame == 0 && sample.allExactThisFrame) {
//$$                 quiet[0]++;
//$$             } else {
//$$                 quiet[0] = 0;
//$$             }
//$$             return quiet[0] >= QUIET_TICKS || sample.frames >= SAMPLE_TICKS;
//$$         }, SAMPLE_TICKS + QUIET_TICKS + 40);
//$$         textures.holdUploadsForTest(false);
//$$         return sample;
//$$     }
//$$
//$$     /** Samples one frame: every viewport slot, the predicted plane and its real twin alike. */
//$$     private static void sampleFrame(
//$$         final FramePlanner.FramePlan plan,
//$$         final PredictionTileService prediction,
//$$         final TileTextureManager textures,
//$$         final Sample sample
//$$     ) {
//$$         sample.exposedCellsThisFrame = 0;
//$$         sample.allExactThisFrame = true;
//$$         sample.frames++;
//$$         final Set<TileKey> resident = textures.residentTexturesForTest();
//$$         final Set<TileKey> empty = textures.emptyTrackedTilesForTest();
//$$         for (final TileKey predicted : prediction.viewportTilesForTest()) {
//$$             countSlot(plan, predicted, resident, empty, sample);
//$$             countSlot(plan, TileGametestSupport.realTwin(predicted), resident, empty, sample);
//$$         }
//$$     }
//$$
//$$     /**
//$$      * Samples one slot: a cell is covered when an op rectangle covers it, exposed otherwise,
//$$      * and a violation when its own chain also holds a resident texture. A slot tracked as
//$$      * empty composed to zero alpha: nothing is left for an op to draw, so it counts as exact.
//$$      */
//$$     private static void countSlot(
//$$         final FramePlanner.FramePlan plan,
//$$         final TileKey slot,
//$$         final Set<TileKey> resident,
//$$         final Set<TileKey> empty,
//$$         final Sample sample
//$$     ) {
//$$         final boolean exact = hasExactOp(plan, slot) || empty.contains(slot);
//$$         if (!exact) {
//$$             sample.sawNonExact = true;
//$$             sample.allExactThisFrame = false;
//$$             if (sample.stitchedSlot == null) {
//$$                 sample.stitchedSlot = residentLod0CellUnder(slot, resident);
//$$             }
//$$         }
//$$         final int cell = TileMath.TILE_SIZE;
//$$         final int cellsPerEdge = TileMath.blocksPerTile(slot.lod()) / cell;
//$$         final long x = slotRectX(slot);
//$$         final long z = slotRectZ(slot);
//$$         final int baseTileX = slot.tileX() << slot.lod();
//$$         final int baseTileZ = slot.tileZ() << slot.lod();
//$$         for (int cz = 0; cz < cellsPerEdge; cz++) {
//$$             for (int cx = 0; cx < cellsPerEdge; cx++) {
//$$                 sample.cells++;
//$$                 final long cellX = x + (long) cx * cell;
//$$                 final long cellZ = z + (long) cz * cell;
//$$                 if (cellCovered(plan, cellX, cellZ, cell)) {
//$$                     continue;
//$$                 }
//$$                 sample.exposedCells++;
//$$                 sample.exposedCellsThisFrame++;
//$$                 final TileKey cellKey = TileGametestSupport.samePlane(slot, 0, baseTileX + cx, baseTileZ + cz);
//$$                 if (TileGametestSupport.coveredByChain(cellKey, resident)) {
//$$                     sample.violations++;
//$$                     sample.exposedResidentCells.add(cellKey);
//$$                 }
//$$             }
//$$         }
//$$     }
//$$
//$$     /** Aggregated per-scenario readings of the draw-rule metric. */
//$$     private static final class Sample {
//$$         int frames;
//$$         int cells;
//$$         int exposedCells;
//$$         int violations;
//$$         boolean sawNonExact;
//$$         /** First sampled slot that is not exact yet has a resident LOD0 cell under it. */
//$$         TileKey stitchedSlot;
//$$         int exposedCellsThisFrame;
//$$         boolean allExactThisFrame = true;
//$$         final LinkedHashSet<TileKey> exposedResidentCells = new LinkedHashSet<>();
//$$     }
//$$
//$$     private static void assertNoExposedResidentCells(final Sample sample, final String scenario) {
//$$         if (!sample.exposedResidentCells.isEmpty()) {
//$$             throw new AssertionError(
//$$                 scenario + ": " + sample.exposedResidentCells.size()
//$$                     + " exposed cell(s) held a resident texture of their own chain; a cell whose"
//$$                     + " chain holds a resident texture at any level has something that could"
//$$                     + " draw it and must never be exposed (first: "
//$$                     + sample.exposedResidentCells.iterator().next() + ")"
//$$             );
//$$         }
//$$     }
//$$
//$$     /** True when some op draws {@code slot}'s own texture across the slot's whole rectangle. */
//$$     private static boolean hasExactOp(final FramePlanner.FramePlan plan, final TileKey slot) {
//$$         final long x = slotRectX(slot);
//$$         final long z = slotRectZ(slot);
//$$         final int size = TileMath.blocksPerTile(slot.lod());
//$$         for (final FramePlanner.DrawOp op : ops(plan)) {
//$$             if (op.source().equals(slot) && covers(op, x, z, size)) {
//$$                 return true;
//$$             }
//$$         }
//$$         return false;
//$$     }
//$$
//$$     /** True when some op's rectangle fully covers the cell rectangle at {@code (cellX, cellZ)}. */
//$$     private static boolean cellCovered(
//$$         final FramePlanner.FramePlan plan, final long cellX, final long cellZ, final int cell
//$$     ) {
//$$         for (final FramePlanner.DrawOp op : ops(plan)) {
//$$             if (covers(op, cellX, cellZ, cell)) {
//$$                 return true;
//$$             }
//$$         }
//$$         return false;
//$$     }
//$$
//$$     private static boolean covers(
//$$         final FramePlanner.DrawOp op, final long x, final long z, final int size
//$$     ) {
//$$         return op.blockX() <= x && op.blockZ() <= z
//$$             && op.blockX() + op.sizeBlocks() >= x + size
//$$             && op.blockZ() + op.sizeBlocks() >= z + size;
//$$     }
//$$
//$$     /** True when the plan was drawn for a viewport of {@code lod}: some op or request carries it. */
//$$     private static boolean planIsForLod(final FramePlanner.FramePlan plan, final int lod) {
//$$         for (final FramePlanner.DrawOp op : ops(plan)) {
//$$             if (op.source().lod() == lod) {
//$$                 return true;
//$$             }
//$$         }
//$$         for (final TileKey key : plan.requests()) {
//$$             if (key.lod() == lod) {
//$$                 return true;
//$$             }
//$$         }
//$$         return false;
//$$     }
//$$
//$$     private static List<FramePlanner.DrawOp> ops(final FramePlanner.FramePlan plan) {
//$$         final List<FramePlanner.DrawOp> all = new ArrayList<>(
//$$             plan.below().size() + plan.real().size() + plan.above().size()
//$$         );
//$$         all.addAll(plan.below());
//$$         all.addAll(plan.real());
//$$         all.addAll(plan.above());
//$$         return all;
//$$     }
//$$
//$$     private static long slotRectX(final TileKey slot) {
//$$         return (long) slot.tileX() * TileMath.blocksPerTile(slot.lod());
//$$     }
//$$
//$$     private static long slotRectZ(final TileKey slot) {
//$$         return (long) slot.tileZ() * TileMath.blocksPerTile(slot.lod());
//$$     }
//$$
//$$     /** Any LOD0 tile of {@code slot}'s rectangle that holds a resident texture, or null. */
//$$     private static TileKey residentLod0CellUnder(final TileKey slot, final Set<TileKey> resident) {
//$$         final int shift = slot.lod();
//$$         final int baseX = slot.tileX() << shift;
//$$         final int baseZ = slot.tileZ() << shift;
//$$         for (int dx = 0; dx < 1 << shift; dx++) {
//$$             for (int dz = 0; dz < 1 << shift; dz++) {
//$$                 final TileKey cell = TileGametestSupport.samePlane(slot, 0, baseX + dx, baseZ + dz);
//$$                 if (resident.contains(cell)) {
//$$                     return cell;
//$$                 }
//$$             }
//$$         }
//$$         return null;
//$$     }
//$$ }
//#else
public final class TileExposureGameTest {
    private TileExposureGameTest() {}
}
//#endif
