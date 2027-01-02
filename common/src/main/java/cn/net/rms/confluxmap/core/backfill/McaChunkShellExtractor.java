package cn.net.rms.confluxmap.core.backfill;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.net.PackedBits;
import cn.net.rms.confluxmap.server.DecodedChunkColumn;
import java.util.List;

/**
 * Game-free offline 2.5D {@link ChunkShell} extractor operating on Anvil {@link DecodedChunkColumn}s.
 *
 * <p>Pre-classifies each section's compact block palette once (air, pure fluid, opaque occluder)
 * so buried interior blocks require zero string/map lookups and only exposed shell blocks invoke
 * {@link McaColumnBaker#bakeShellBlock}. Tagged {@link SampleSource#REAL_SCAN} so live client
 * {@link SampleSource#REAL_LIVE} shells always take precedence once visited.
 */
public final class McaChunkShellExtractor {
    /** Vertical scan window below the first opaque terrain surface: covers cliffs and overhangs. */
    private static final int MAX_SURFACE_SCAN_DEPTH = 48;
    /** Cap conservative unloaded-border exposure below the first opaque terrain surface (matches live extractor). */
    private static final int UNLOADED_BORDER_EXPOSURE_DEPTH = 8;

    private McaChunkShellExtractor() {
    }

    /**
     * Extracts {@link ChunkShell}s for all chunks marked {@code true} in {@code needMask} within
     * one 16×16 summary region ({@code localZ * 16 + localX}). Neighbor chunks present in
     * {@code chunks256} are used for seamless cross-chunk exposure culling.
     */
    public static ChunkShell[] extractRegion(
        final DecodedChunkColumn[] chunks256,
        final boolean[] needMask,
        final long revision,
        final McaColumnBaker baker
    ) {
        if (chunks256 == null || chunks256.length != 256 || baker == null) {
            return null;
        }
        final ChunkGrid[] grids = new ChunkGrid[256];
        for (int i = 0; i < 256; i++) {
            final DecodedChunkColumn col = chunks256[i];
            if (col != null && col.generated()) {
                grids[i] = ChunkGrid.build(col, baker);
            }
        }
        final ChunkShell[] out = new ChunkShell[256];
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                final int idx = (cz << 4) | cx;
                if (needMask != null && !needMask[idx]) {
                    continue;
                }
                final ChunkGrid grid = grids[idx];
                if (grid == null) {
                    continue;
                }
                final ChunkGrid north = cz > 0 ? grids[((cz - 1) << 4) | cx] : null;
                final ChunkGrid south = cz < 15 ? grids[((cz + 1) << 4) | cx] : null;
                final ChunkGrid west = cx > 0 ? grids[(cz << 4) | (cx - 1)] : null;
                final ChunkGrid east = cx < 15 ? grids[(cz << 4) | (cx + 1)] : null;
                out[idx] = extractChunk(grid, north, south, west, east, revision, baker);
            }
        }
        return out;
    }

    /** Extracts one {@link ChunkShell} from a single decoded chunk (for unit tests and isolated scans). */
    public static ChunkShell extractSingle(
        final DecodedChunkColumn chunk,
        final long revision,
        final McaColumnBaker baker
    ) {
        if (chunk == null || !chunk.generated() || baker == null) {
            return null;
        }
        final ChunkGrid grid = ChunkGrid.build(chunk, baker);
        return extractChunk(grid, null, null, null, null, revision, baker);
    }

    private static ChunkShell extractChunk(
        final ChunkGrid grid,
        final ChunkGrid north,
        final ChunkGrid south,
        final ChunkGrid west,
        final ChunkGrid east,
        final long revision,
        final McaColumnBaker baker
    ) {
        final boolean provisionalBorder = north == null || south == null || west == null || east == null;
        final ChunkShell.Builder builder = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_SCAN, revision
        ).provisionalBorder(provisionalBorder);
        if (grid.highestNonEmptyY < grid.minY) {
            return builder.build();
        }
        final int[] waterArgbOut = new int[1];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                scanColumn(grid, north, south, west, east, lx, lz, baker, builder, waterArgbOut);
            }
        }
        if (waterArgbOut[0] != 0) {
            builder.chunkWaterArgb(waterArgbOut[0]);
        }
        return builder.build();
    }

    private static void scanColumn(
        final ChunkGrid grid,
        final ChunkGrid north,
        final ChunkGrid south,
        final ChunkGrid west,
        final ChunkGrid east,
        final int lx,
        final int lz,
        final McaColumnBaker baker,
        final ChunkShell.Builder builder,
        final int[] waterArgbOut
    ) {
        int y = grid.highestNonEmptyY;
        final int minScanY = grid.minY;
        int topSurfaceY = Integer.MIN_VALUE;
        int topOpaqueY = Integer.MIN_VALUE;
        int airAbove = 15;
        int skyAbove = 15;
        int opaqueLayersAbove = 0;

        boolean inFluidRun = false;
        int fluidTopY = 0;
        int fluidDepthCount = 0;
        int fluidArgb = 0;
        int fluidSky = 15;
        int fluidBlockLight = 0;
        int fluidAirGap = 15;
        SurfaceKind activeFluidKind = SurfaceKind.UNKNOWN;

        while (y >= minScanY) {
            final SectionCache sec = grid.sectionForY(y);
            if (sec == null || sec.allAir) {
                if (inFluidRun) {
                    emitFluid(builder, lx, lz, fluidTopY, fluidDepthCount,
                        fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                    inFluidRun = false;
                }
                final int secBottom = (Math.floorDiv(y, 16) << 4);
                final int skip = y - Math.max(secBottom, minScanY) + 1;
                airAbove = Math.min(15, airAbove + skip);
                y = secBottom - 1;
                continue;
            }

            final int palIdx = sec.paletteIndex(lx, y, lz);
            if (sec.paletteAir[palIdx]) {
                if (inFluidRun) {
                    emitFluid(builder, lx, lz, fluidTopY, fluidDepthCount,
                        fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                    inFluidRun = false;
                }
                airAbove = Math.min(15, airAbove + 1);
                y--;
                continue;
            }

            if (topSurfaceY == Integer.MIN_VALUE) {
                topSurfaceY = y;
            }
            final boolean depthExceeded = topOpaqueY != Integer.MIN_VALUE
                ? (topOpaqueY - y) > MAX_SURFACE_SCAN_DEPTH
                : (topSurfaceY - y) > MAX_SURFACE_SCAN_DEPTH * 2;
            if (depthExceeded) {
                builder.markColumnDepthTruncated(lx, lz);
                break;
            }

            final SurfaceKind fluidKind = sec.fluidKinds[palIdx];
            if (sec.palettePureFluid[palIdx]) {
                if (!inFluidRun || fluidKind != activeFluidKind) {
                    if (inFluidRun) {
                        emitFluid(builder, lx, lz, fluidTopY, fluidDepthCount,
                            fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                    }
                    inFluidRun = true;
                    activeFluidKind = fluidKind;
                    fluidTopY = y;
                    fluidDepthCount = 1;
                    final int biomeId = grid.source.biomeIdAt(lx, y, lz);
                    final String name = sec.names[palIdx];
                    final boolean isLava = fluidKind == SurfaceKind.LAVA
                        || "minecraft:lava".equals(name);
                    // Live samples the fluid's own default state: a run that starts on an
                    // underwater plant takes the water color, never the plant's sprite.
                    final McaColumnBaker.ShellBlock sb = baker.bakeShellBlock(
                        isLava ? "minecraft:lava" : "minecraft:water", fluidKind, biomeId
                    );
                    final int rawTop = sb.topArgb();
                    fluidArgb = isLava
                        ? (0xFF000000 | (rawTop & 0x00FFFFFF))
                        : ((0xA8 << 24) | (rawTop & 0x00FFFFFF));
                    if (!isLava && waterArgbOut[0] == 0) {
                        waterArgbOut[0] = fluidArgb;
                    }
                    fluidSky = skyAbove;
                    fluidBlockLight = isLava ? 15 : grid.blockLightAt(lx, y + 1, lz);
                    fluidAirGap = Math.min(15, Math.max(1, airAbove));
                } else {
                    fluidDepthCount++;
                }
                skyAbove = Math.max(0, skyAbove - 1);
                airAbove = 0;
                y--;
                continue;
            }

            if (inFluidRun) {
                emitFluid(builder, lx, lz, fluidTopY, fluidDepthCount,
                    fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
                inFluidRun = false;
            }

            final boolean fullOpaque = sec.paletteOpaque[palIdx];
            if (fullOpaque && topOpaqueY == Integer.MIN_VALUE) {
                topOpaqueY = y;
            }

            final boolean exposed = isBlockExposed(grid, north, south, west, east, lx, y, lz, topOpaqueY);
            if (exposed) {
                final int biomeId = grid.source.biomeIdAt(lx, y, lz);
                final McaColumnBaker.ShellBlock sb = baker.bakeShellBlock(sec.names[palIdx], fluidKind, biomeId);
                if (!sb.air()) {
                    final int blAt = grid.blockLightAt(lx, y, lz);
                    final int blAbove = grid.blockLightAt(lx, y + 1, lz);
                    final int effectiveBl = Math.max(Math.max(blAt, blAbove), sb.luminance());
                    byte flags = sb.flags();
                    if (fullOpaque) {
                        flags &= (byte) ~ChunkShell.FLAG_CUTOUT;
                    }
                    if (sb.luminance() >= 8) {
                        flags |= ChunkShell.FLAG_EMISSIVE;
                    }
                    if (fluidKind == SurfaceKind.WATER) {
                        flags |= ChunkShell.FLAG_WATERLOGGED;
                    }
                    builder.addSegment(
                        lx, lz, y, 1,
                        sb.shape(), sb.shapeMeta(), flags,
                        sb.topArgb(), sb.sideArgb(),
                        skyAbove, effectiveBl, airAbove
                    );
                }
            }

            if (fullOpaque) {
                airAbove = 0;
                opaqueLayersAbove++;
                skyAbove = Math.max(0, 12 - opaqueLayersAbove * 3);
            } else {
                airAbove = Math.max(airAbove, 1);
                if (opaqueLayersAbove == 0) {
                    skyAbove = Math.max(10, skyAbove - 1);
                }
            }
            y--;
        }

        if (inFluidRun) {
            emitFluid(builder, lx, lz, fluidTopY, fluidDepthCount,
                fluidArgb, fluidSky, fluidBlockLight, fluidAirGap);
        }
    }

    private static void emitFluid(
        final ChunkShell.Builder builder,
        final int lx,
        final int lz,
        final int topY,
        final int depthBlocks,
        final int argb,
        final int sky,
        final int bl,
        final int airGap
    ) {
        final int bucket = Math.max(0, Math.min(15, depthBlocks / 2));
        builder.addSegment(
            lx, lz, topY, 1,
            ShellShape.FLUID_SURFACE,
            ShellShape.fluidSurfaceMeta(14, false, bucket),
            (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
            argb, argb, sky, bl, airGap
        );
    }

    private static boolean isBlockExposed(
        final ChunkGrid grid,
        final ChunkGrid north,
        final ChunkGrid south,
        final ChunkGrid west,
        final ChunkGrid east,
        final int lx,
        final int y,
        final int lz,
        final int topOpaqueY
    ) {
        return isNonOpaqueNeighbor(grid, north, south, west, east, lx, y + 1, lz, topOpaqueY)
            || isNonOpaqueNeighbor(grid, north, south, west, east, lx, y - 1, lz, topOpaqueY)
            || isNonOpaqueNeighbor(grid, north, south, west, east, lx + 1, y, lz, topOpaqueY)
            || isNonOpaqueNeighbor(grid, north, south, west, east, lx - 1, y, lz, topOpaqueY)
            || isNonOpaqueNeighbor(grid, north, south, west, east, lx, y, lz + 1, topOpaqueY)
            || isNonOpaqueNeighbor(grid, north, south, west, east, lx, y, lz - 1, topOpaqueY);
    }

    private static boolean isNonOpaqueNeighbor(
        final ChunkGrid grid,
        final ChunkGrid north,
        final ChunkGrid south,
        final ChunkGrid west,
        final ChunkGrid east,
        final int lx,
        final int y,
        final int lz,
        final int topOpaqueY
    ) {
        final ChunkGrid target;
        final int tx;
        final int tz;
        if (lx < 0) {
            target = west;
            tx = 15;
            tz = lz;
        } else if (lx >= 16) {
            target = east;
            tx = 0;
            tz = lz;
        } else if (lz < 0) {
            target = north;
            tx = lx;
            tz = 15;
        } else if (lz >= 16) {
            target = south;
            tx = lx;
            tz = 0;
        } else {
            target = grid;
            tx = lx;
            tz = lz;
        }
        if (target == null) {
            return topOpaqueY == Integer.MIN_VALUE
                || (topOpaqueY - y) <= UNLOADED_BORDER_EXPOSURE_DEPTH;
        }
        if (y < target.minY) {
            return false;
        }
        if (y > target.maxY) {
            return true;
        }
        final SectionCache sec = target.sectionForY(y);
        if (sec == null || sec.allAir) {
            return true;
        }
        final int palIdx = sec.paletteIndex(tx, y, tz);
        return !sec.paletteOpaque[palIdx];
    }

    private static boolean isAirBlockName(final String name) {
        return name == null || name.isEmpty()
            || "minecraft:air".equals(name)
            || "minecraft:cave_air".equals(name)
            || "minecraft:void_air".equals(name);
    }

    private static boolean isPureFluidName(final String name) {
        return "minecraft:water".equals(name) || "minecraft:lava".equals(name);
    }

    // The set the live extractor's isPureFluidBlock treats as pure fluid. Matched by block id, not
    // the baker's air flag: the production baker answers with a non-air solid for these.
    private static boolean isUnderwaterPlantName(final String name) {
        return "minecraft:kelp".equals(name)
            || "minecraft:kelp_plant".equals(name)
            || "minecraft:seagrass".equals(name)
            || "minecraft:tall_seagrass".equals(name)
            || "minecraft:bubble_column".equals(name);
    }

    private static final class SectionCache {
        final String[] names;
        final SurfaceKind[] fluidKinds;
        final long[] states;
        final int bits;
        final byte[] blockLight;
        final boolean[] paletteAir;
        final boolean[] palettePureFluid;
        final boolean[] paletteOpaque;
        final boolean allAir;

        SectionCache(final DecodedChunkColumn.Section s, final McaColumnBaker baker) {
            this.names = s.names();
            this.fluidKinds = s.fluidKinds();
            this.states = s.states();
            this.bits = s.bits();
            this.blockLight = s.blockLight();
            final int n = names.length;
            this.paletteAir = new boolean[n];
            this.palettePureFluid = new boolean[n];
            this.paletteOpaque = new boolean[n];
            boolean everyAir = true;
            for (int i = 0; i < n; i++) {
                final String name = names[i];
                if (isAirBlockName(name)) {
                    paletteAir[i] = true;
                } else if (isPureFluidName(name) || isUnderwaterPlantName(name)) {
                    palettePureFluid[i] = true;
                    everyAir = false;
                } else {
                    final McaColumnBaker.ShellBlock sb = baker.bakeShellBlock(name, fluidKinds[i], 1);
                    if (sb.air() && fluidKinds[i] != SurfaceKind.UNKNOWN) {
                        // Any other block that bakes as air with a fluid kind continues the fluid
                        // column instead of breaking inFluidRun underwater.
                        palettePureFluid[i] = true;
                        everyAir = false;
                    } else {
                        paletteAir[i] = sb.air();
                        paletteOpaque[i] = !sb.air() && sb.opaqueOccluder();
                        if (!paletteAir[i]) {
                            everyAir = false;
                        }
                    }
                }
            }
            this.allAir = everyAir;
        }

        int paletteIndex(final int x, final int y, final int z) {
            if (states.length == 0) {
                return 0;
            }
            final int localIndex = ((y & 15) << 8) | (z << 4) | x;
            final int decoded = PackedBits.decode(states, bits, localIndex);
            return decoded < names.length ? decoded : names.length - 1;
        }

        int blockLight(final int x, final int y, final int z) {
            if (blockLight == null || blockLight.length == 0) {
                return 0;
            }
            final int index = ((y & 15) << 8) | (z << 4) | x;
            final int byteIndex = index >>> 1;
            if (byteIndex >= blockLight.length) {
                return 0;
            }
            return (blockLight[byteIndex] >>> ((index & 1) * 4)) & 0xF;
        }
    }

    private static final class ChunkGrid {
        final DecodedChunkColumn source;
        final int minSectionY;
        final int minY;
        final int maxY;
        final int highestNonEmptyY;
        final SectionCache[] sections;

        private ChunkGrid(
            final DecodedChunkColumn source,
            final int minSectionY,
            final int maxSectionY,
            final int highestNonEmptyY,
            final SectionCache[] sections
        ) {
            this.source = source;
            this.minSectionY = minSectionY;
            this.minY = minSectionY << 4;
            this.maxY = (maxSectionY << 4) + 15;
            this.highestNonEmptyY = highestNonEmptyY;
            this.sections = sections;
        }

        static ChunkGrid build(final DecodedChunkColumn source, final McaColumnBaker baker) {
            final List<DecodedChunkColumn.Section> list = source.sections();
            if (list.isEmpty()) {
                return new ChunkGrid(source, 0, -1, -1, new SectionCache[0]);
            }
            int minSy = Integer.MAX_VALUE;
            int maxSy = Integer.MIN_VALUE;
            for (final DecodedChunkColumn.Section s : list) {
                if (s.y() < minSy) minSy = s.y();
                if (s.y() > maxSy) maxSy = s.y();
            }
            final SectionCache[] arr = new SectionCache[maxSy - minSy + 1];
            int highestY = (minSy << 4) - 1;
            for (final DecodedChunkColumn.Section s : list) {
                final SectionCache cache = new SectionCache(s, baker);
                arr[s.y() - minSy] = cache;
                if (!cache.allAir) {
                    final int secTop = (s.y() << 4) + 15;
                    if (secTop > highestY) {
                        highestY = secTop;
                    }
                }
            }
            return new ChunkGrid(source, minSy, maxSy, highestY, arr);
        }

        SectionCache sectionForY(final int y) {
            final int idx = (y >> 4) - minSectionY;
            return (idx >= 0 && idx < sections.length) ? sections[idx] : null;
        }

        int blockLightAt(final int x, final int y, final int z) {
            final SectionCache sec = sectionForY(y);
            return sec == null ? 0 : sec.blockLight(x, y, z);
        }
    }
}
