package cn.net.rms.confluxmap.mc.ui.screen;

//#if MC==260300
//$$ import cn.net.rms.confluxmap.compat.Ids;
//$$ import cn.net.rms.confluxmap.compat.NativeImages;
//$$ import cn.net.rms.confluxmap.core.tile.ReliefGeometry;
//$$ import cn.net.rms.confluxmap.core.tile.ReliefGeometry.*;
//$$ import cn.net.rms.confluxmap.core.tile.ReliefMap;
//$$ import cn.net.rms.confluxmap.core.tile.ReliefCoverage;
//$$ import cn.net.rms.confluxmap.mc.color.BiomeTintResolver;
//$$ import java.util.*;
//$$ import java.util.concurrent.ConcurrentHashMap;
//$$ import java.util.concurrent.ConcurrentLinkedQueue;
//$$ import net.minecraft.client.Minecraft;
//$$ import net.minecraft.client.model.geom.builders.UVPair;
//$$ import net.minecraft.client.multiplayer.ClientLevel;
//$$ import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
//$$ import net.minecraft.data.AtlasIds;
//$$ import net.minecraft.tags.BlockTags;
//$$ import net.minecraft.client.renderer.texture.TextureAtlasSprite;
//$$ import net.minecraft.client.resources.model.geometry.BakedQuad;
//$$ import net.minecraft.core.BlockPos;
//$$ import net.minecraft.core.Direction;
//$$ import net.minecraft.util.RandomSource;
//$$ import net.minecraft.world.level.block.Blocks;
//$$ import net.minecraft.world.level.block.state.BlockState;
//$$ import net.minecraft.world.level.chunk.LevelChunk;
//$$ import net.minecraft.world.level.chunk.status.ChunkStatus;
//$$ import net.minecraft.world.level.levelgen.Heightmap;
//$$
//$$ /** Reads only client-loaded chunks. Publish whole immutable tiles to the background painter. */
//$$ public final class ReliefChunkCapture implements AutoCloseable {
//$$
//$$     private static final long BUDGET_NANOS = 3_000_000L;
//$$     private static volatile ReliefChunkCapture active;
//$$     private final Minecraft client = Minecraft.getInstance();
//$$     private final BiomeTintResolver tint = new BiomeTintResolver(client);
//$$     private final Map<Long, Tile> tiles = new HashMap<>();
//$$     private final Map<Long, Boolean> watched = new ConcurrentHashMap<>();
//$$     private final Queue<Long> changes = new ConcurrentLinkedQueue<>();
//$$     private final Map<BlockState, Model> models = new IdentityHashMap<>();
//$$     private final Map<TextureAtlasSprite, Texture> textures = new IdentityHashMap<>();
//$$     private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
//$$     private ClientLevel level;
//$$     private Object modelSet;
//$$     private long revision;
//$$     private int cx, cz;
//$$     private LevelChunk chunk, south;
//$$     private final ArrayList<Column> columns = new ArrayList<>(256);
//$$     private ReliefCoverage bounds;
//$$     private ReliefCoverage.Scan scan;
//$$     private long retryAt;
//$$
//$$     ReliefChunkCapture() { active = this; }
//$$     long revision() { return revision; }
//$$     Map<Long, Tile> snapshot() { return Map.copyOf(tiles); }
//$$
//$$     public static void dirty(int x, int z) {
//$$         var capture = active;
//$$         if (capture != null) {
//$$             capture.markChanged(ReliefGeometry.key(x, z));
//$$             capture.markChanged(ReliefGeometry.key(x, z - 1));
//$$         }
//$$     }
//$$
//$$     private void markChanged(long key) {
//$$         if (watched.replace(key, false, true)) changes.add(key);
//$$     }
//$$
//$$     void update(ReliefMap.Camera camera, boolean autoRange, int radius) {
//$$         var nowLevel = client.level;
//$$         var nowModels = client.getModelManager().getBlockStateModelSet();
//$$         if (level != nowLevel || modelSet != nowModels) {
//$$             level = nowLevel;
//$$             modelSet = nowModels;
//$$             tiles.clear();
//$$             watched.clear();
//$$             changes.clear();
//$$             models.clear();
//$$             textures.clear();
//$$             chunk = null;
//$$             bounds = null;
//$$             revision++;
//$$         }
//$$         if (level == null) return;
//$$         var wanted = ReliefCoverage.forView(camera, level.getMinY(), level.getMaxY(), autoRange, radius);
//$$         if (!wanted.equals(bounds)) {
//$$             bounds = wanted;
//$$             watched.keySet().removeIf(k -> !wanted.contains(k));
//$$             if (tiles.keySet().removeIf(k -> !wanted.contains(k))) revision++;
//$$             if (!wanted.contains(ReliefGeometry.key(cx, cz))) chunk = null;
//$$             scan = new ReliefCoverage.Scan(wanted);
//$$             retryAt = 0;
//$$         }
//$$         long now = System.nanoTime();
//$$         long deadline = now + BUDGET_NANOS;
//$$         do {
//$$             if (chunk == null) {
//$$                 // Apply live edits before continuing exploration of a large viewport.
//$$                 Long changed = changes.poll();
//$$                 if (changed == null) {
//$$                     if (now < retryAt) return;
//$$                     if (scan.done()) {
//$$                         scan = new ReliefCoverage.Scan(bounds);
//$$                         retryAt = now + 150_000_000L;
//$$                         return;
//$$                     }
//$$                 }
//$$                 long key = changed == null ? scan.next() : changed;
//$$                 if (!bounds.contains(key)) continue;
//$$                 cx = (int)(key >> 32);
//$$                 cz = (int) key;
//$$                 LevelChunk available = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
//$$                 if (available == null) {
//$$                     if (tiles.remove(key) != null) revision++;
//$$                     watched.remove(key);
//$$                     continue;
//$$                 }
//$$                 watched.putIfAbsent(key, false);
//$$                 if (!watched.replace(key, true, false) && tiles.containsKey(key)) continue;
//$$                 chunk = available;
//$$                 south = level.getChunkSource().getChunk(cx, cz + 1, ChunkStatus.FULL, false);
//$$                 columns.clear();
//$$             }
//$$             int i = columns.size();
//$$             columns.add(capture((cx << 4) + (i & 15), (cz << 4) + (i >> 4)));
//$$             if (columns.size() == 256) {
//$$                 tiles.put(ReliefGeometry.key(cx, cz), new Tile(List.copyOf(columns)));
//$$                 revision++;
//$$                 chunk = null;
//$$             }
//$$         } while (System.nanoTime() < deadline);
//$$     }
//$$
//$$     private Column capture(int x, int z) {
//$$         int highest = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
//$$         List<Block> blocks = new ArrayList<>();
//$$         var sections = chunk.getSections();
//$$         var front = (z & 15) == 15 ? south : chunk;
//$$         var frontSections = front == null ? null : front.getSections();
//$$         var above = Blocks.AIR.defaultBlockState();
//$$         int minY = level.getMinY();
//$$         BitSet opaque = new BitSet();
//$$         for (int y = Math.min(highest, level.getMaxY()); y >= level.getMinY(); y--) {
//$$             int section = chunk.getSectionIndex(y);
//$$             if (sections[section].hasOnlyAir()) {
//$$                 y &= ~15;
//$$                 above = Blocks.AIR.defaultBlockState();
//$$                 continue;
//$$             }
//$$             var state = sections[section].getBlockState(x & 15, y & 15, z & 15);
//$$             if (!state.isAir()) {
//$$                 if (state.isSolidRender() || state.is(BlockTags.LEAVES)) opaque.set(y - minY);
//$$                 boolean up = !above.isSolidRender() && !state.skipRendering(above, Direction.UP);
//$$                 var neighbor = frontSections == null ? null : frontSections[section].getBlockState(x & 15, y & 15, (z + 1) & 15);
//$$                 boolean side = neighbor != null && !neighbor.isSolidRender() && !state.skipRendering(neighbor, Direction.SOUTH);
//$$                 if (up || side) {
//$$                     var model = models.computeIfAbsent(state, this::model);
//$$                     var faces = up && side ? model.both : up ? model.up : model.south;
//$$                     if (!faces.isEmpty()) {
//$$                         pos.set(x, y, z);
//$$                         int color = model.tinted ? tint.resolve(state, level, pos) : 0xffffffff;
//$$                         blocks.add(new Block(y, color, faces, state.getLightEmission()));
//$$                     }
//$$                 }
//$$             }
//$$             above = state;
//$$         }
//$$         Collections.reverse(blocks);
//$$         return new Column(highest, List.copyOf(blocks), minY, opaque.toLongArray());
//$$     }
//$$
//$$     private record Model(List<Face> up, List<Face> south, List<Face> both, boolean tinted) {}
//$$     private Model model(BlockState state) {
//$$         List<Face> up = new ArrayList<>(), side = new ArrayList<>(), free = new ArrayList<>();
//$$         boolean tinted = false;
//$$         var parts = new ArrayList<BlockStateModelPart>();
//$$         client.getModelManager().getBlockStateModelSet().get(state).collectParts(RandomSource.create(42L), parts);
//$$         for (var part : parts) {
//$$             for (var dir : new Direction[]{Direction.UP, Direction.SOUTH, null}) {
//$$                 for (var quad : part.getQuads(dir)) {
//$$                     var facing = quad.direction();
//$$                     if (facing == Direction.DOWN || facing == Direction.NORTH) continue;
//$$                     var info = quad.materialInfo();
//$$                     var sprite = info.sprite();
//$$                     var pixels = textures.computeIfAbsent(sprite, this::texture);
//$$                     tinted |= info.isTinted();
//$$                     var face = new Face(vertex(quad, 0, sprite), vertex(quad, 1, sprite), vertex(quad, 3, sprite),
//$$                         pixels, info.isTinted(), facing != Direction.UP);
//$$                     (dir == null ? free : dir == Direction.UP ? up : side).add(face);
//$$                 }
//$$             }
//$$         }
//$$         if (state.is(Blocks.WATER) || state.is(Blocks.LAVA)) {
//$$             var atlas = client.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
//$$             var sprite = atlas.getSprite(Ids.of(state.is(Blocks.WATER) ? "block/water_still" : "block/lava_still"));
//$$             var pixels = textures.computeIfAbsent(sprite, this::texture);
//$$             tinted = state.is(Blocks.WATER);
//$$             double h = state.getFluidState().getOwnHeight();
//$$             up.add(new Face(new Vertex(0,h,0,0,0),new Vertex(1,h,0,1,0),new Vertex(0,h,1,0,1),pixels,tinted,false,state.is(Blocks.WATER)));
//$$             side.add(new Face(new Vertex(0,h,1,0,0),new Vertex(1,h,1,1,0),new Vertex(0,0,1,0,1),pixels,tinted,true,state.is(Blocks.WATER)));
//$$         }
//$$         var both = new ArrayList<>(side);
//$$         both.addAll(up);
//$$         both.addAll(free);
//$$         side.addAll(free);
//$$         up.addAll(free);
//$$         return new Model(List.copyOf(up), List.copyOf(side), List.copyOf(both), tinted);
//$$     }
//$$
//$$     private static Vertex vertex(BakedQuad quad, int i, TextureAtlasSprite sprite) {
//$$         var p = quad.position(i);
//$$         long uv = quad.packedUV(i);
//$$         return new Vertex(p.x(), p.y(), p.z(),
//$$             (UVPair.unpackU(uv) - sprite.getU0()) / (sprite.getU1() - sprite.getU0()),
//$$             (UVPair.unpackV(uv) - sprite.getV0()) / (sprite.getV1() - sprite.getV0()));
//$$     }
//$$
//$$     private Texture texture(TextureAtlasSprite sprite) {
//$$         var contents = sprite.contents();
//$$         var image = contents.byMipLevel[0];
//$$         int size = Integer.highestOneBit(Math.min(32, Math.min(contents.width(), contents.height())));
//$$         int[] pixels = new int[size * size];
//$$         for (int y = 0; y < size; y++) for (int x = 0; x < size; x++)
//$$             pixels[y * size + x] = NativeImages.getArgb(image, x * contents.width() / size, y * contents.height() / size);
//$$         return new Texture(pixels, size);
//$$     }
//$$
//$$     @Override public void close() {
//$$         if (active == this) active = null;
//$$     }
//$$ }
//#endif
