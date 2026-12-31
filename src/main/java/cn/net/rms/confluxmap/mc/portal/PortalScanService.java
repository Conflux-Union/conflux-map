package cn.net.rms.confluxmap.mc.portal;

import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.portal.PortalAxis;
import cn.net.rms.confluxmap.core.portal.PortalChunkScanner;
import cn.net.rms.confluxmap.core.portal.PortalKind;
import cn.net.rms.confluxmap.core.portal.PortalMarker;
import cn.net.rms.confluxmap.core.portal.PortalService;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.Direction;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.PalettedContainer;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Client-side detection of activated portal blocks (nether portals, end
 * portals, end gateways) feeding {@link PortalService}. Detection is
 * chunk-granular with a palette prefilter: a section whose palette cannot
 * contain a tracked block is skipped without touching its 4096 cells, so a
 * chunk-load scan costs a handful of palette lookups for ordinary terrain.
 *
 * <p>Three triggers, all on the main thread: a chunk arriving from the server
 * (via {@code PortalScanHandler}), a block update inside a chunk that either
 * introduces a portal block or sits in an already-tracked chunk (same
 * handler), and a one-shot pass over the loaded chunks when a session starts
 * or the setting is switched on mid-session. Block updates never edit
 * markers incrementally - they schedule a full rescan of that one chunk, which
 * keeps anchors and multi-kind chunks correct in both directions (a portal
 * lit by another player appears; a dismantled one disappears).
 *
 * <p>Markers are attributed to the dimension of {@code client.world}, never
 * to the session dimension: the session tracker only rotates at the end of a
 * tick, so chunks arriving right after a dimension switch would otherwise be
 * filed under the dimension the player just left, and those markers would
 * show up on the wrong dimension's map.
 */
public final class PortalScanService {
    private final MinecraftClient client;
    private final ConfluxConfig config;
    private final PortalService portals;

    private Map<Block, PortalKind> portalBlocks;
    private boolean pendingInitialScan;

    public PortalScanService(
        final MinecraftClient client,
        final ConfluxConfig config,
        final PortalService portals
    ) {
        this.client = client;
        this.config = config;
        this.portals = portals;
    }

    public void register() {
        ClientTickEvents.END_CLIENT_TICK.register(ignored -> tick());
    }

    /** Main thread, from the session tracker: rescan loaded chunks once the world is up. */
    public void onSessionChanged(final SessionGuard.Session session) {
        pendingInitialScan = session.active();
    }

    /** The setting was switched on mid-session; catch up with what is already loaded. */
    public void requestLoadedChunkScan() {
        scanLoadedChunks();
    }

    /** Mixin entry: a whole chunk just arrived from the server. */
    public void chunkLoaded(final WorldChunk chunk) {
        if (config.portalMarkersEnabled) {
            scanChunk(chunk);
        }
    }

    /** Mixin entry: one block changed (single update or section-delta batch member). */
    public void blockUpdated(final int x, final int y, final int z, final BlockState state) {
        final ClientWorld world = client.world;
        if (!config.portalMarkersEnabled || world == null) {
            return;
        }
        final DimensionId dimension = Dimensions.of(world);
        if (portalBlocks().containsKey(state.getBlock())
            || portals.hasMarkersInChunk(dimension, x >> 4, z >> 4)) {
            rescanChunkAt(x >> 4, z >> 4);
        }
    }

    private void tick() {
        if (pendingInitialScan && client.world != null && client.player != null) {
            pendingInitialScan = false;
            if (config.portalMarkersEnabled) {
                scanLoadedChunks();
            }
        }
    }

    private void scanLoadedChunks() {
        final ClientWorld world = client.world;
        if (world == null || client.player == null) {
            return;
        }
        final int radius = MinecraftAccess.viewDistance(client);
        final int playerChunkX = client.player.getBlockX() >> 4;
        final int playerChunkZ = client.player.getBlockZ() >> 4;
        for (int chunkX = playerChunkX - radius; chunkX <= playerChunkX + radius; chunkX++) {
            for (int chunkZ = playerChunkZ - radius; chunkZ <= playerChunkZ + radius; chunkZ++) {
                final WorldChunk chunk = world.getChunkManager()
                    .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                if (chunk != null) {
                    scanChunk(chunk);
                }
            }
        }
    }

    private void rescanChunkAt(final int chunkX, final int chunkZ) {
        final ClientWorld world = client.world;
        if (world == null) {
            return;
        }
        final WorldChunk chunk = world.getChunkManager()
            .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk != null) {
            scanChunk(chunk);
        }
    }

    private void scanChunk(final WorldChunk chunk) {
        final ClientWorld world = client.world;
        if (world == null) {
            return;
        }
        final DimensionId dimension = Dimensions.of(world);
        //#if MC>=260100
        //$$ final int chunkX = chunk.getPos().x();
        //$$ final int chunkZ = chunk.getPos().z();
        //#else
        final int chunkX = chunk.getPos().x;
        final int chunkZ = chunk.getPos().z;
        //#endif
        portals.applyChunkScan(
            dimension, chunkX, chunkZ,
            findPortals(chunk, dimension, chunkX, chunkZ, world.getBottomY())
        );
    }

    /**
     * Scans one chunk in bottom-up section order, extracting each kind's
     * chunk-local connected bounds and axis; empty when the chunk holds none.
     */
    private List<PortalMarker> findPortals(
        final WorldChunk chunk,
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final int bottomY
    ) {
        final Map<Block, PortalKind> tracked = portalBlocks();
        if (tracked.isEmpty()) {
            return List.of();
        }
        final ChunkSection[] sections = chunk.getSectionArray();
        final int sectionCount = sections.length;
        final Predicate<BlockState> isTracked = state -> tracked.containsKey(state.getBlock());
        boolean[] candidateSections = null;
        for (int i = 0; i < sectionCount; i++) {
            final ChunkSection section = sections[i];
            if (isSectionEmpty(section)) {
                continue;
            }
            if (sectionStates(section).hasAny(isTracked)) {
                if (candidateSections == null) {
                    candidateSections = new boolean[sectionCount];
                }
                candidateSections[i] = true;
            }
        }
        if (candidateSections == null) {
            return List.of();
        }
        final boolean[] hasPortalSection = candidateSections;
        return PortalChunkScanner.scan(
            dimension, chunkX, chunkZ,
            new PortalChunkScanner.ChunkBlockView() {
                @Override
                public int sectionCount() {
                    return sectionCount;
                }

                @Override
                public int bottomY() {
                    return bottomY;
                }

                @Override
                public boolean sectionMayContainPortal(final int sectionIndex) {
                    return hasPortalSection[sectionIndex];
                }

                @Override
                public PortalKind kindAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    final BlockState state = sectionStates(sections[sectionIndex]).get(
                        localX, localY, localZ
                    );
                    return tracked.get(state.getBlock());
                }

                @Override
                public PortalAxis axisAt(
                    final int sectionIndex, final int localX, final int localY, final int localZ
                ) {
                    final BlockState state = sectionStates(sections[sectionIndex]).get(
                        localX, localY, localZ
                    );
                    return axisOf(state);
                }
            }
        );
    }

    private static boolean isSectionEmpty(final ChunkSection section) {
        //#if MC>=11800
        //$$ return section == null || section.isEmpty();
        //#else
        return ChunkSection.isEmpty(section);
        //#endif
    }

    private static PalettedContainer<BlockState> sectionStates(final ChunkSection section) {
        //#if MC>=11800
        //$$ return section.getBlockStateContainer();
        //#else
        return section.getContainer();
        //#endif
    }

    private static PortalAxis axisOf(final BlockState state) {
        if (!state.contains(Properties.HORIZONTAL_AXIS)) {
            return PortalAxis.ANY;
        }
        final Direction.Axis axis = state.get(Properties.HORIZONTAL_AXIS);
        if (axis == Direction.Axis.X) {
            return PortalAxis.X;
        }
        if (axis == Direction.Axis.Z) {
            return PortalAxis.Z;
        }
        return PortalAxis.ANY;
    }

    private Map<Block, PortalKind> portalBlocks() {
        Map<Block, PortalKind> resolved = portalBlocks;
        if (resolved == null) {
            final Map<Block, PortalKind> fresh = new HashMap<>();
            for (final PortalKind kind : PortalKind.values()) {
                Regs.block(Ids.of(kind.blockId())).ifPresent(block -> fresh.put(block, kind));
            }
            portalBlocks = fresh;
            resolved = fresh;
        }
        return resolved;
    }
}
