package cn.net.rms.confluxmap.mc.snapshot;

import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.core.backfill.McaColumnBaker;
import cn.net.rms.confluxmap.core.color.MaterialDetailProfile;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.predict.BiomeTable;
import cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.color.BiomeTintResolver;
import cn.net.rms.confluxmap.mc.color.SpriteColorSampler;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

/**
 * Bakes scanned Anvil summary columns with the same color machinery the
 * synchronized map uses: material ids resolved as registry default states
 * through the live texture atlas ({@link SpriteColorSampler}), biome tints
 * from the prediction biome table (summary columns carry numeric biome ids),
 * and flat detail for bedrock like {@code SyncedMaterialResolver} — the MCA
 * summary carries no bedrock thickness either. Water semantics mirror live
 * capture: the surface color is the fluid itself (tint pre-multiplied, tint
 * channel white), the seafloor color rides in the overlay plane.
 *
 * <p>Texture/model lookups are main-thread only, so uncached states are
 * resolved through a main-thread hop from the scan worker; the cache makes
 * that a one-time cost per distinct material id.
 */
public final class McaSnapshotBaker implements McaColumnBaker {
    private static final int UNKNOWN_BASE = 0xFF8C8C8C;
    private static final int NEUTRAL_TINT = 0xFFFFFFFF;
    private static final long SHUTDOWN_POLL_MS = 50L;

    private final MinecraftClient client;
    private final SpriteColorSampler sampler;
    private final BiomeTintResolver tints;
    private final Object cacheLock = new Object();
    private final Map<String, StateMaterial> materials = new ConcurrentHashMap<>();
    private final Map<Integer, BiomeTable.Entry> biomeEntries = new ConcurrentHashMap<>();
    private volatile long cachedGeneration;
    private volatile boolean shuttingDown;

    private record StateMaterial(
        int baseArgb,
        int xaeroBaseArgb,
        MaterialDetailProfile detail,
        int patternSalt,
        SyncedMaterialPalette.Tint tint,
        int fixedTintArgb,
        boolean air,
        boolean opaqueOccluder,
        SpriteColorSampler.TopSideSample topSide,
        ShellShape shape,
        short shapeMeta,
        byte shellFlags,
        int luminance
    ) {}

    private record ResolvedMaterial(StateMaterial material, boolean cacheable, long generation) {}

    public McaSnapshotBaker(final MinecraftClient client, final SpriteColorSampler sampler) {
        this.client = client;
        this.sampler = sampler;
        this.tints = new BiomeTintResolver(client);
        this.cachedGeneration = sampler.resourcePackGeneration();
    }

    /** Signals any waiting scan worker to stop awaiting main-thread resolution during shutdown. */
    public void beginShutdown() {
        shuttingDown = true;
    }

    /** Clears cached material samples after a resource-pack reload. */
    public void clearCache() {
        synchronized (cacheLock) {
            materials.clear();
            cachedGeneration = sampler.resourcePackGeneration();
        }
    }

    @Override
    public Baked bake(
        final SummaryCodec.Column column,
        final int worldX,
        final int worldZ,
        final int cubiomesBiomeId
    ) {
        final SurfaceKind kind = SurfaceKind.byOrdinal(column.kind());
        if (kind == SurfaceKind.VOID || kind == SurfaceKind.UNKNOWN) {
            return Baked.empty();
        }
        final StateMaterial skin = material(column.materialId());
        if (column.fluidDepth() > 0 && (kind == SurfaceKind.WATER || kind == SurfaceKind.LAVA)) {
            final String floorId = column.floorMaterialId();
            final StateMaterial floor = floorId.isEmpty() ? null : material(floorId);
            final int skinTint = kind == SurfaceKind.WATER
                ? waterTint(cubiomesBiomeId)
                : tintFor(skin, cubiomesBiomeId);
            return new Baked(
                tinted(skin, skinTint, worldX, worldZ),
                Argb.multiply(skin.xaeroBaseArgb(), skinTint),
                NEUTRAL_TINT,
                floor == null ? 0 : tinted(floor, tintFor(floor, cubiomesBiomeId), worldX, worldZ),
                floor == null ? 0 : floor.xaeroBaseArgb()
            );
        }
        return new Baked(
            skin.detail().apply(skin.baseArgb(), worldX, worldZ, skin.patternSalt()),
            skin.xaeroBaseArgb(),
            tintFor(skin, cubiomesBiomeId),
            0,
            0
        );
    }

    @Override
    public ShellBlock bakeShellBlock(
        final String blockId,
        final SurfaceKind fluidKind,
        final int cubiomesBiomeId
    ) {
        if (blockId == null || blockId.isEmpty()
            || "minecraft:air".equals(blockId)
            || "minecraft:cave_air".equals(blockId)
            || "minecraft:void_air".equals(blockId)) {
            return ShellBlock.AIR;
        }
        final StateMaterial mat = material(blockId);
        if (mat.air()) {
            return ShellBlock.AIR;
        }
        final int tint = (fluidKind == SurfaceKind.WATER && "minecraft:water".equals(blockId))
            ? waterTint(cubiomesBiomeId)
            : tintFor(mat, cubiomesBiomeId);
        final long packed = SpriteColorSampler.applyTopSideTint(mat.topSide(), tint);
        return new ShellBlock(
            false,
            mat.opaqueOccluder(),
            (int) (packed >>> 32),
            (int) packed,
            mat.shape(),
            mat.shapeMeta(),
            mat.shellFlags(),
            mat.luminance()
        );
    }

    /** Water pre-multiplies its tint into the surface color; land keeps the tint separate. */
    private int tintFor(final StateMaterial material, final int cubiomesBiomeId) {
        return switch (material.tint()) {
            case GRASS -> grassTint(cubiomesBiomeId);
            case FOLIAGE -> foliageTint(cubiomesBiomeId);
            case WATER -> waterTint(cubiomesBiomeId);
            case FIXED -> material.fixedTintArgb();
            case NONE -> NEUTRAL_TINT;
        };
    }

    private int tinted(
        final StateMaterial material, final int tint, final int worldX, final int worldZ
    ) {
        return material.detail().apply(
            Argb.multiply(material.baseArgb(), tint), worldX, worldZ, material.patternSalt()
        );
    }

    private void syncCacheGeneration() {
        final long observed = sampler.resourcePackGeneration();
        if (observed != cachedGeneration) {
            synchronized (cacheLock) {
                final long currentGen = sampler.resourcePackGeneration();
                if (currentGen != cachedGeneration) {
                    materials.clear();
                    cachedGeneration = currentGen;
                }
            }
        }
    }

    private StateMaterial material(final String materialId) {
        syncCacheGeneration();
        final StateMaterial cached = materials.get(materialId);
        if (cached != null) {
            return cached;
        }
        final ResolvedMaterial resolved = resolveOnMainThread(materialId);
        if (resolved.cacheable() && !shuttingDown) {
            synchronized (cacheLock) {
                final long currentGen = sampler.resourcePackGeneration();
                if (resolved.generation() == currentGen) {
                    if (cachedGeneration != currentGen) {
                        materials.clear();
                        cachedGeneration = currentGen;
                    }
                    materials.put(materialId, resolved.material());
                }
            }
        }
        return resolved.material();
    }

    /** Sprite sampling touches baked models; hop to the render thread for each uncached id. */
    private ResolvedMaterial resolveOnMainThread(final String materialId) {
        if (shuttingDown) {
            return transientUnknown();
        }
        if (client.isOnThread()) {
            return resolve(materialId);
        }
        final CountDownLatch done = new CountDownLatch(1);
        final ResolvedMaterial[] out = new ResolvedMaterial[1];
        client.execute(() -> {
            try {
                if (!shuttingDown) {
                    out[0] = resolve(materialId);
                }
            } finally {
                done.countDown();
            }
        });
        while (true) {
            if (shuttingDown || Thread.currentThread().isInterrupted()) {
                return transientUnknown();
            }
            try {
                if (done.await(SHUTDOWN_POLL_MS, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return transientUnknown();
            }
        }
        return out[0] != null ? out[0] : transientUnknown();
    }

    private ResolvedMaterial resolve(final String materialId) {
        if (shuttingDown) {
            return transientUnknown();
        }
        final long genBefore = sampler.resourcePackGeneration();
        final BlockState state = resolveState(materialId);
        if (state == null) {
            return new ResolvedMaterial(UNKNOWN_MATERIAL, true, sampler.resourcePackGeneration());
        }
        final ClientWorld world = client.world;
        if (world == null) {
            return transientUnknown();
        }
        final BlockPos reference = client.player == null ? BlockPos.ORIGIN : client.player.getBlockPos();
        final boolean air = state.isAir();
        final McChunkShellExtractor.ClassifiedShape classified = air
            ? null
            : McChunkShellExtractor.classifyBlockState(state);
        final SpriteColorSampler.TopSideSample topSide = air
            ? UNKNOWN_TOP_SIDE
            : sampler.resolveTopSideSample(state, world, reference);
        final StateMaterial resolved = new StateMaterial(
            sampler.baseColorFor(state, world, reference),
            sampler.xaeroColorFor(state, world, reference),
            // Summary columns carry no per-column bedrock count, so scanned bedrock stays
            // flat exactly like the synchronized map until the summary grows a thickness.
            state.getBlock() == Blocks.BEDROCK
                ? MaterialDetailProfile.flat()
                : sampler.detailProfileFor(state, world, reference),
            state.toString().hashCode(),
            tints.syncedTint(state),
            tints.fixedSyncedTint(state),
            air,
            !air && McChunkShellExtractor.isFullOpaqueBlock(state, world, reference),
            topSide,
            classified == null ? ShellShape.FULL_CUBE : classified.shape(),
            classified == null ? 0 : classified.meta(),
            classified == null ? 0 : classified.flags(),
            air ? 0 : McChunkShellExtractor.blockLuminance(state)
        );
        final long genAfter = sampler.resourcePackGeneration();
        return new ResolvedMaterial(resolved, genBefore == genAfter && !shuttingDown, genAfter);
    }

    private static final SpriteColorSampler.TopSideSample UNKNOWN_TOP_SIDE =
        new SpriteColorSampler.TopSideSample(UNKNOWN_BASE, false, UNKNOWN_BASE, false, UNKNOWN_BASE, true);

    private static final StateMaterial UNKNOWN_MATERIAL = unknown();

    private static ResolvedMaterial transientUnknown() {
        return new ResolvedMaterial(UNKNOWN_MATERIAL, false, -1L);
    }

    private static StateMaterial unknown() {
        return new StateMaterial(
            UNKNOWN_BASE, UNKNOWN_BASE, MaterialDetailProfile.flat(), 0,
            SyncedMaterialPalette.Tint.NONE, NEUTRAL_TINT,
            false, true, UNKNOWN_TOP_SIDE, ShellShape.FULL_CUBE, (short) 0, (byte) 0, 0
        );
    }

    /**
     * Resolves a bare material id against the live registry default state; summary
     * columns carry plain block ids, so any id the registry does not know degrades
     * to the neutral material instead of losing the column.
     */
    private static BlockState resolveState(final String materialId) {
        if (materialId == null || materialId.isEmpty()) {
            return null;
        }
        final Identifier id = Identifier.tryParse(materialId);
        if (id == null) {
            return null;
        }
        final Block block = Regs.block(id).orElse(null);
        return block == null ? null : block.getDefaultState();
    }

    private int grassTint(final int cubiomesBiomeId) {
        return biomeEntry(cubiomesBiomeId).grassTint();
    }

    private int foliageTint(final int cubiomesBiomeId) {
        return biomeEntry(cubiomesBiomeId).foliageTint();
    }

    private int waterTint(final int cubiomesBiomeId) {
        return biomeEntry(cubiomesBiomeId).waterTint();
    }

    private BiomeTable.Entry biomeEntry(final int cubiomesBiomeId) {
        return biomeEntries.computeIfAbsent(cubiomesBiomeId, BiomeTable::get);
    }
}
