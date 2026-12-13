/* Browser-only cubiomes wrapper. A dedicated Web Worker owns this generator. */
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "generator.h"

#define CFX_WEB_OK 0
#define CFX_WEB_BAD_STATE 1
#define CFX_WEB_BAD_ARGS 3
#define CFX_WEB_ALLOC 4
#define CFX_WEB_GENERATION 5
#define CFX_WEB_WRONG_DIM 6
#define CFX_WEB_NETHER_ROOF_Y 127
#define CFX_WEB_TILE_SIZE 256
#define CFX_WEB_MARGIN 1
#define CFX_WEB_GRID_SIZE (CFX_WEB_TILE_SIZE + 2 * CFX_WEB_MARGIN)
#define CFX_WEB_GRID_CELLS (CFX_WEB_GRID_SIZE * CFX_WEB_GRID_SIZE)
#define CFX_WEB_WATER_LEVEL 62
#define CFX_WEB_SURFACE_WATER 1
#define CFX_WEB_SURFACE_VOID 2
#define CFX_WEB_OVERVIEW_ITERATIONS 2
#define CFX_WEB_OVERVIEW_INTERPOLATION_MIN (CFX_WEB_WATER_LEVEL + 18)
#define CFX_WEB_OVERVIEW_INTERPOLATION_MAX_WATER (CFX_WEB_WATER_LEVEL - 6)
#define CFX_WEB_OVERVIEW_BIOME_GATE (CFX_WEB_WATER_LEVEL + 2)
#define CFX_WEB_DETAIL_MIN_STRIDE 4
#define CFX_WEB_JAGGED_KEEP_OCTAVES 4
/* Waterline protection bands (mirror of CFX_WATERLINE_* in native/shim/confluxnative.c):
 * CFX_WEB_WATERLINE_ROUND_* guards double->int rounding near sea level, CFX_WEB_WATERLINE_CELL_*
 * is the integer relief band that forces exact point solves in the adaptive macro grid. */
#define CFX_WEB_WATERLINE_ROUND_LO 60.5
#define CFX_WEB_WATERLINE_ROUND_HI 65.5
#define CFX_WEB_WATERLINE_CELL_LO 61
#define CFX_WEB_WATERLINE_CELL_HI 65
#define CFX_WEB_CANOPY_SALT UINT64_C(0x27220A5FA9A9A797)
#define CFX_WEB_CLEARING_SALT UINT64_C(0x6A09E667F3BCC909)
#define CFX_WEB_HEIGHT_SALT UINT64_C(0xBB67AE8584CAA73B)
#define CFX_WEB_MIX_X UINT64_C(0x9E3779B185EBCA87)
#define CFX_WEB_MIX_Z UINT64_C(0xC2B2AE3D27D4EB4F)

static Generator generator;
static SurfaceNoise surfaceNoise;
static int mc;
static int dimension;
static int biomeData[CFX_WEB_GRID_CELLS];
static int heightData[CFX_WEB_GRID_CELLS];
static int surfaceData[CFX_WEB_GRID_CELLS];
static int canopyData[CFX_WEB_GRID_CELLS];
static uint64_t worldSeed;
static int ready;

static int cfxWebGenerateBiomesStrided(
    int scale, int x, int z, int w, int h, int stride, int *sampled
);
static int cfxWebIsWaterBiome(int biome);

static uint64_t cfxWebSplitmix64(uint64_t input)
{
    uint64_t x = input + UINT64_C(0x9E3779B97F4A7C15);
    x = (x ^ (x >> 30)) * UINT64_C(0xBF58476D1CE4E5B9);
    x = (x ^ (x >> 27)) * UINT64_C(0x94D049BB133111EB);
    return x ^ (x >> 31);
}

static uint64_t cfxWebCanopyHash(uint64_t seed, int blockX, int blockZ)
{
    uint64_t hash = cfxWebSplitmix64(seed ^ CFX_WEB_CANOPY_SALT);
    hash = cfxWebSplitmix64(
        hash ^ (uint64_t) (int64_t) blockX * CFX_WEB_MIX_X
    );
    return cfxWebSplitmix64(
        hash ^ (uint64_t) (int64_t) blockZ * CFX_WEB_MIX_Z
    );
}

static int cfxWebBernoulli(uint64_t hash, double probability)
{
    const uint64_t threshold = (uint64_t) (probability * 4294967296.0);
    return (hash & UINT64_C(0xFFFFFFFF)) < threshold;
}

static int cfxWebHeightValue(uint64_t seed, int cellX, int cellZ)
{
    return (int) ((cfxWebCanopyHash(
        seed ^ CFX_WEB_HEIGHT_SALT, cellX, cellZ
    ) >> 40) & 3);
}

static int cfxWebLerpCanopyHeight(int from, int to, int offset)
{
    return from + floordiv((to - from) * offset, 4);
}

static int cfxWebSmoothCanopyHeight(uint64_t seed, int blockX, int blockZ)
{
    const int cellX = floordiv(blockX, 4);
    const int cellZ = floordiv(blockZ, 4);
    const int fx = blockX - cellX * 4;
    const int fz = blockZ - cellZ * 4;
    const int top = cfxWebLerpCanopyHeight(
        cfxWebHeightValue(seed, cellX, cellZ),
        cfxWebHeightValue(seed, cellX + 1, cellZ), fx
    );
    const int bottom = cfxWebLerpCanopyHeight(
        cfxWebHeightValue(seed, cellX, cellZ + 1),
        cfxWebHeightValue(seed, cellX + 1, cellZ + 1), fx
    );
    return cfxWebLerpCanopyHeight(top, bottom, fz);
}

static int cfxWebInsideCanopyBlob(
    uint64_t seed, int blockX, int blockZ, double coverage
)
{
    if (coverage <= 0.0)
        return 0;
    const int cellX = floordiv(blockX, 4);
    const int cellZ = floordiv(blockZ, 4);
    double probability = coverage * 16.0 / 9.0;
    if (probability > 1.0)
        probability = 1.0;
    int dz, dx;
    for (dz = -1; dz <= 1; dz++)
        for (dx = -1; dx <= 1; dx++)
        {
            const int originX = (cellX + dx) * 4;
            const int originZ = (cellZ + dz) * 4;
            const uint64_t hash = cfxWebCanopyHash(seed, originX, originZ);
            if (!cfxWebBernoulli(hash, probability))
                continue;
            const int radius = 1 + (int) ((hash >> 40) & 1);
            const int centerX = originX + (int) ((hash >> 41) & 3);
            const int centerZ = originZ + (int) ((hash >> 43) & 3);
            const int ddx = blockX - centerX;
            const int ddz = blockZ - centerZ;
            if (ddx * ddx + ddz * ddz <= radius * radius)
                return 1;
        }
    return 0;
}

static int cfxWebCanopyBump(
    uint64_t seed, int blockX, int blockZ, int lod, double treeCover
)
{
    if (lod >= 2)
        return cfxWebBernoulli(
            cfxWebCanopyHash(seed, blockX, blockZ), treeCover
        ) ? 2 : 0;
    const int dense = treeCover >= 0.5;
    const int foliage = dense
        ? !cfxWebInsideCanopyBlob(
            seed ^ CFX_WEB_CLEARING_SALT, blockX, blockZ, 1.0 - treeCover
        )
        : cfxWebInsideCanopyBlob(seed, blockX, blockZ, treeCover);
    if (!foliage)
        return 0;
    return (treeCover >= 0.75 ? 7 : 3)
        + cfxWebSmoothCanopyHeight(seed, blockX, blockZ);
}

static double cfxWebTreeCover(int biome)
{
    switch (biome)
    {
        case 1: case 129: case 177: return 0.02;
        case 3: case 35: case 36: case 131: case 162: case 163: case 164:
            return 0.05;
        case 175: return 0.12;
        case 6: case 38: case 134: case 166: return 0.15;
        case 5: case 19: case 30: case 31: case 133: case 158: return 0.2;
        case 178: return 0.22;
        case 34: return 0.25;
        case 23: case 151: case 185: return 0.3;
        case 4: case 18: case 27: case 28: case 132: case 155: case 156:
            return 0.35;
        case 32: case 33: case 160: case 161: return 0.4;
        case 184: case 186: return 0.45;
        case 29: case 157: return 0.5;
        case 21: case 22: case 149: case 168: case 169: return 0.9;
        default: return 0.0;
    }
}

static void cfxWebGenerateCanopy(int blockX, int blockZ, int lod)
{
    const int blockStride = 1 << lod;
    const int originX = blockX - blockStride;
    const int originZ = blockZ - blockStride;
    int z, x;
    memset(canopyData, 0, sizeof(canopyData));
    for (z = 0; z < CFX_WEB_GRID_SIZE; z++)
        for (x = 0; x < CFX_WEB_GRID_SIZE; x++)
        {
            const int index = z*CFX_WEB_GRID_SIZE+x;
            const int biome = biomeData[index];
            const double treeCover = cfxWebTreeCover(biome);
            if ((surfaceData[index] & (CFX_WEB_SURFACE_WATER | CFX_WEB_SURFACE_VOID))
                || biome == 10 || biome == 11 || biome == 50 || treeCover <= 0.0)
                continue;
            canopyData[index] = cfxWebCanopyBump(
                worldSeed, originX + x*blockStride, originZ + z*blockStride,
                lod, treeCover
            );
        }
}

/*
 * Per-pixel biome cell loop, mirroring LodSampling.runSubBiomeCells with one
 * sample per pixel: cells of 2x2 output pixels partition the whole sweep, corner
 * anchors from the odd-pixel biome lattice. A cell whose four corner biomes
 * agree copies that biome across its pixels, but only when none of the cell's
 * own four pixel heights sits in the one-block band where the fluid
 * classification reads the biome id (height == WATER_LEVEL - 1: below it water
 * is height-decided, at/above sea level land is - so shores, shelves and river
 * beds keep exact samples). A deep-water cell - every corner a water biome,
 * every pixel under that band - copies any corner too: all water biomes render
 * with the same tint and the height alone classifies the column. Every other
 * cell solves its pixels exactly, each with its own pixel's height -
 * value-for-value what a dense sweep returns.
 */
static inline int cfxWebWaterFreezeClass(int biomeId) {
    if (biomeId == 10 || biomeId == 11) return 1;
    if (biomeId == 50) return 2;
    return 0;
}

static void cfxWebRunSubBiomeCells(
    int blockX, int blockZ, int lod,
    const int *anchorBiomes, int anchorsW
)
{
    const int blockStride = 1 << lod;
    const int originX = blockX - blockStride;
    const int originZ = blockZ - blockStride;
    const int cells = CFX_WEB_GRID_SIZE / 2;
    int cz, cx;
    for (cz = 0; cz < cells; cz++)
        for (cx = 0; cx < cells; cx++)
        {
            const int corner = anchorBiomes[cz*anchorsW+cx];
            int copyable;
            if (corner == anchorBiomes[cz*anchorsW+cx+1]
                && corner == anchorBiomes[(cz+1)*anchorsW+cx]
                && corner == anchorBiomes[(cz+1)*anchorsW+cx+1])
            {
                copyable = 1;
                int j, i;
                for (j = 0; j < 2 && copyable; j++)
                    for (i = 0; i < 2; i++)
                        if (heightData[(cz*2+j)*CFX_WEB_GRID_SIZE + cx*2+i]
                            == CFX_WEB_WATER_LEVEL - 1)
                        {
                            copyable = 0;
                            break;
                        }
            }
            else
            {
                const int b10 = anchorBiomes[cz*anchorsW+cx+1];
                const int b01 = anchorBiomes[(cz+1)*anchorsW+cx];
                const int b11 = anchorBiomes[(cz+1)*anchorsW+cx+1];
                copyable = cfxWebIsWaterBiome(corner)
                    && cfxWebIsWaterBiome(b10)
                    && cfxWebIsWaterBiome(b01)
                    && cfxWebIsWaterBiome(b11)
                    && (cfxWebWaterFreezeClass(corner) == cfxWebWaterFreezeClass(b10))
                    && (cfxWebWaterFreezeClass(corner) == cfxWebWaterFreezeClass(b01))
                    && (cfxWebWaterFreezeClass(corner) == cfxWebWaterFreezeClass(b11));
                if (copyable)
                {
                    int j, i;
                    for (j = 0; j < 2 && copyable; j++)
                        for (i = 0; i < 2; i++)
                            if (heightData[(cz*2+j)*CFX_WEB_GRID_SIZE + cx*2+i]
                                >= CFX_WEB_WATER_LEVEL - 1)
                            {
                                copyable = 0;
                                break;
                            }
                }
            }
            if (copyable)
            {
                int z, x;
                for (z = 0; z < 2; z++)
                    for (x = 0; x < 2; x++)
                        biomeData[(cz*2+z)*CFX_WEB_GRID_SIZE + cx*2+x] = corner;
                continue;
            }
            {
                int z, x;
                for (z = 0; z < 2; z++)
                    for (x = 0; x < 2; x++)
                    {
                        const int index = (cz*2+z)*CFX_WEB_GRID_SIZE + cx*2+x;
                        const int height = heightData[index];
                        const int y = height < CFX_WEB_WATER_LEVEL
                            ? CFX_WEB_WATER_LEVEL : height;
                        int x4, y4, z4;
                        voronoiAccess3D(
                            generator.sha, originX + (cx*2+x)*blockStride,
                            y, originZ + (cz*2+z)*blockStride, &x4, &y4, &z4
                        );
                        biomeData[index] = sampleBiomeNoise(
                            &generator.bn, NULL, x4, y4, z4, NULL, 0
                        );
                    }
            }
        }
}

static int cfxWebGenerateBiomesStrided(
    int scale, int x, int z, int w, int h, int stride, int *sampled
)
{
    const int64_t rawWidth64 = (int64_t) (w - 1) * stride + 1;
    const int64_t rawHeight64 = (int64_t) (h - 1) * stride + 1;
    if (rawWidth64 <= 0 || rawWidth64 > (1 << 20)
        || rawHeight64 <= 0 || rawHeight64 > (1 << 20))
        return CFX_WEB_BAD_ARGS;
    const int rawWidth = (int) rawWidth64;

    if (scale == 1)
    {
        /* The final Voronoi layer is not query-shape invariant: cubiomes derives
         * the Voronoi source plane with a "-2 then floor" origin, which for
         * origins at 2 or 3 mod 4 omits the west/north neighbour cells, so cells
         * near a query boundary can resolve to the wrong biome in patches. Query
         * a two-cell margin on every side and read only the interior (mirrors
         * the JNI shim's cfxGenerateBiomesStrided). */
        const int margin = 8;
        const int64_t denseWidth64 = rawWidth64 + 2*margin;
        const int64_t denseHeight64 = rawHeight64 + 2*margin;
        if (denseWidth64 * denseHeight64 > (1 << 20))
            return CFX_WEB_BAD_ARGS;
        const int denseWidth = (int) denseWidth64;
        const int denseHeight = (int) denseHeight64;
        Range range = {scale, x - margin, z - margin, denseWidth, denseHeight, 0, 1};
        int *dense = allocCache(&generator, range);
        if (dense == NULL)
            return CFX_WEB_ALLOC;
        if (dimension == DIM_NETHER)
            range.y = CFX_WEB_NETHER_ROOF_Y;
        const int err = genBiomes(&generator, dense, range);
        if (err != 0)
        {
            free(dense);
            return CFX_WEB_GENERATION;
        }
        int j, i;
        for (j = 0; j < h; j++)
            for (i = 0; i < w; i++)
                sampled[j*w+i] =
                    dense[(j*stride + margin)*denseWidth + (i*stride + margin)];
        free(dense);
        return CFX_WEB_OK;
    }

    /* Scales above the Voronoi zoom are pure zoom/island layer output, which
     * is query-shape invariant, so the sample rows can share one dense 2D
     * generation instead of re-running the whole layer stack per row (mirrors
     * the JNI shim's cfxGenerateBiomesStrided). For a 258x258 LOD4 tile the
     * per-row form issues 258 full stack traversals over a 1029-cell span;
     * banded dense generation covers the same cells with bit-identical values
     * and caps each band at 1M cells. */
    const int64_t unitsBudget = (int64_t) (1 << 20) / rawWidth64;
    const int64_t bandRows = (unitsBudget - 1) / stride + 1;
    int j0 = 0;
    while (j0 < h)
    {
        const int rows = (int64_t) (h - j0) < bandRows ? h - j0 : (int) bandRows;
        const int bandUnitsH = (rows - 1) * stride + 1;
        Range range = {scale, x, z + j0*stride, rawWidth, bandUnitsH, 0, 1};
        if (dimension == DIM_NETHER)
            range.y = CFX_WEB_NETHER_ROOF_Y / 4;
        int *band = allocCache(&generator, range);
        if (band == NULL)
            return CFX_WEB_ALLOC;
        const int err = genBiomes(&generator, band, range);
        if (err != 0)
        {
            free(band);
            return CFX_WEB_GENERATION;
        }
        int j, i;
        for (j = 0; j < rows; j++)
        {
            int *dst = sampled + (size_t) (j0 + j) * w;
            const int *src = band + (size_t) j * stride * rawWidth;
            for (i = 0; i < w; i++)
                dst[i] = src[i*stride];
        }
        free(band);
        j0 += rows;
    }
    return CFX_WEB_OK;
}

static double cfxWebMaintainPrecision(double value)
{
    return value - floor(value / 33554432.0 + 0.5) * 33554432.0;
}

static float cfxWebPeaksAndValleys(float weirdness)
{
    return -(fabsf(fabsf(weirdness) - 0.6666667F) - 0.33333334F) * 3.0F;
}

static void cfxWebTerrainParameters(
    const BiomeNoise *noise, int cellX, int cellZ, float values[4]
)
{
    double px = cellX;
    double pz = cellZ;
    px += sampleDoublePerlin(&noise->climate[NP_SHIFT], cellX, 0, cellZ) * 4.0;
    pz += sampleDoublePerlin(&noise->climate[NP_SHIFT], cellZ, cellX, 0) * 4.0;
    const float weirdness = sampleDoublePerlin(
        &noise->climate[NP_WEIRDNESS], px, 0, pz
    );
    values[SP_CONTINENTALNESS] = sampleDoublePerlin(
        &noise->climate[NP_CONTINENTALNESS], px, 0, pz
    );
    values[SP_EROSION] = sampleDoublePerlin(
        &noise->climate[NP_EROSION], px, 0, pz
    );
    values[SP_RIDGES] = cfxWebPeaksAndValleys(weirdness);
    values[SP_WEIRDNESS] = weirdness;
}

/*
 * Octave truncation for the coarse LOD lattices, mirroring CfxNoiseDetail in the
 * JNI shim: with the caller's sampling stride known, terrain-noise octaves whose
 * wavelength is shorter than that stride cannot show up in the output grid except
 * as aliasing, so the coarse entry point skips them outright. The cut keeps one
 * octave beyond the strict stride Nyquist limit (octmin/octmax at wavelength >=
 * stride/2, octmain at >= stride/4) - the strict cut measured 0.38% ocean-to-land
 * flips on the visual corpus against a 0.3% gate, while this cut measures 0.15%.
 * Truncation deliberately changes results at strides >= 8 only; the per-pixel
 * full-detail entry keeps LOD0-1 overviews, the waterline-band solves and the
 * exact-residual anchors at today's values bit-for-bit.
 */
typedef struct {
    int mainFirst;   /* first octmain octave evaluated */
    int minMaxFirst; /* first octmin/octmax octave evaluated */
    int truncated;
} CfxWebNoiseDetail;

static const CfxWebNoiseDetail CFX_WEB_DETAIL_FULL = {0, 0, 0};

static CfxWebNoiseDetail cfxWebNoiseDetailForStride(
    const SurfaceNoise *noise, int stride
)
{
    CfxWebNoiseDetail d = CFX_WEB_DETAIL_FULL;
    if (stride < CFX_WEB_DETAIL_MIN_STRIDE)
        return d;
    d.truncated = 1;
    const double scaledXz = 684.412 * noise->xzScale;
    double w = 1.0 / scaledXz;
    while (d.minMaxFirst < 16 && w < (double) stride * 0.5)
    {
        w *= 2.0;
        d.minMaxFirst++;
    }
    w = 1.0 / (scaledXz / noise->xzFactor);
    while (d.mainFirst < 8 && w < (double) stride * 0.25)
    {
        w *= 2.0;
        d.mainFirst++;
    }
    return d;
}

/* sampleDoublePerlin over only the first maxOct octaves (coarsest first). The
 * jaggedness term's per-octave amplitude halves with xOctaveInit's persistence,
 * so the first four octaves carry ~94% of its energy. */
static double cfxWebSampleDoublePerlinPrefix(
    const DoublePerlinNoise *noise, double x, double y, double z, int maxOct
)
{
    const double f = 337.0 / 331.0;
    double v = 0.0;
    int i;
    for (i = 0; i < maxOct && i < noise->octA.octcnt; i++)
    {
        const PerlinNoise *p = noise->octA.octaves + i;
        const double lf = p->lacunarity;
        v += p->amplitude * samplePerlin(
            p, maintainPrecision(x * lf), maintainPrecision(y * lf),
            maintainPrecision(z * lf), 0, 0);
    }
    for (i = 0; i < maxOct && i < noise->octB.octcnt; i++)
    {
        const PerlinNoise *p = noise->octB.octaves + i;
        const double lf = p->lacunarity;
        const double bx = x * f;
        const double by = y * f;
        const double bz = z * f;
        v += p->amplitude * samplePerlin(
            p, maintainPrecision(bx * lf), maintainPrecision(by * lf),
            maintainPrecision(bz * lf), 0, 0);
    }
    return v * noise->amplitude;
}

static double cfxWebModernTerrainNoise(
    const SurfaceNoise *noise, int x, int y, int z,
    const CfxWebNoiseDetail *detail
)
{
    const double scaledXz = 684.412 * noise->xzScale;
    const double scaledY = 684.412 * noise->yScale;
    const double dx = x * scaledXz;
    const double dy = y * scaledY;
    const double dz = z * scaledXz;
    const double mainX = dx / noise->xzFactor;
    const double mainY = dy / noise->yFactor;
    const double mainZ = dz / noise->xzFactor;
    const double smearY = scaledY * 8.0;
    const double mainSmearY = smearY / noise->yFactor;
    double interpolation = 0.0;
    double frequency = ldexp(1.0, -detail->mainFirst);
    int i;

    for (i = detail->mainFirst; i < 8; i++)
    {
        interpolation += samplePerlin117(&noise->octmain.octaves[i],
            cfxWebMaintainPrecision(mainX * frequency),
            cfxWebMaintainPrecision(mainY * frequency),
            cfxWebMaintainPrecision(mainZ * frequency),
            mainSmearY * frequency,
            mainY * frequency) / frequency;
        frequency *= 0.5;
    }

    const double blend = (interpolation / 10.0 + 1.0) * 0.5;
    double lower = 0.0;
    double upper = 0.0;
    frequency = ldexp(1.0, -detail->minMaxFirst);
    for (i = detail->minMaxFirst; i < 16; i++)
    {
        const double sx = cfxWebMaintainPrecision(dx * frequency);
        const double sy = cfxWebMaintainPrecision(dy * frequency);
        const double sz = cfxWebMaintainPrecision(dz * frequency);
        const double yScale = smearY * frequency;
        if (blend < 1.0)
            lower += samplePerlin117(&noise->octmin.octaves[i],
                sx, sy, sz, yScale, dy * frequency) / frequency;
        if (blend > 0.0)
            upper += samplePerlin117(&noise->octmax.octaves[i],
                sx, sy, sz, yScale, dy * frequency) / frequency;
        frequency *= 0.5;
    }
    return clampedLerp(blend, lower / 512.0, upper / 512.0) / 128.0;
}

static int cfxWebModernOverviewHeight(
    int x4, int z4, const CfxWebNoiseDetail *detail
)
{
    const BiomeNoise *noise = &generator.bn;
    float values[4];
    cfxWebTerrainParameters(noise, x4, z4, values);
    const double offset = -0.50375F + getSpline(noise->sp, values);
    const double factor = getSpline(noise->factorSp, values);
    const double jaggedness = getSpline(noise->jaggedSp, values);
    double jagged = 0.0;
    if (!detail->truncated)
    {
        jagged = sampleDoublePerlin(
            &noise->jagged, x4 * 4 * 1500.0, 0.0, z4 * 4 * 1500.0
        );
        if (jagged < 0.0)
            jagged *= 0.5;
        jagged *= jaggedness;
    }
    else if (jaggedness != 0.0F)
    {
        /* The jagged spline vanishes outside peak terrain, and the product with
         * a zero multiplier is zero anyway - so the term is skipped outright
         * where the spline output is exactly zero. */
        jagged = cfxWebSampleDoublePerlinPrefix(
            &noise->jagged, x4 * 4 * 1500.0, 0.0, z4 * 4 * 1500.0,
            CFX_WEB_JAGGED_KEEP_OCTAVES
        );
        if (jagged < 0.0)
            jagged *= 0.5;
        jagged *= jaggedness;
    }

    const double base = 1.0 + offset + jagged;
    double y = 128.0 * base;
    if (factor <= 1e-9)
    {
        if (y >= CFX_WEB_WATERLINE_ROUND_LO && y <= CFX_WEB_WATERLINE_ROUND_HI) return (int) floor(y);
        return (int) lround(y);
    }
    int i;
    for (i = 0; i < CFX_WEB_OVERVIEW_ITERATIONS; i++)
    {
        const double terrain = cfxWebModernTerrainNoise(
            &noise->terrain, x4 * 4, (int) floor(y), z4 * 4, detail
        );
        const double above = 128.0 * (base + terrain / factor);
        const double below = 128.0 * (base + terrain / (4.0 * factor));
        const double next = above >= 128.0 * base ? above : below;
        if (fabs(next - y) < 1.5)
        {
            y = next;
            break;
        }
        y = next;
    }
    if (y >= CFX_WEB_WATERLINE_ROUND_LO && y <= CFX_WEB_WATERLINE_ROUND_HI)
        return (int) floor(y);
    return (int) lround(y);
}

// Strictly symmetric linear interpolation with unbiased rounding.
// Guarantees algebraic invariant under endpoint exchange:
// cfxWebLerpSymmetric(y0, y1, x, D) == cfxWebLerpSymmetric(y1, y0, D - x, D)
static inline int cfxWebLerpSymmetric(int y0, int y1, int x, int D) {
    const int numer = (D - x) * y0 + x * y1;
    if (numer >= 0) {
        return (numer + (D >> 1)) / D;
    } else {
        return (numer - (D >> 1)) / D;
    }
}

// Second-order discrete Laplacian curvature and saddle-distortion energy metric.
// Pure integer bitwise arithmetic without additional noise evaluation overhead.
// Prefixed cfxWeb: test_web_legacy.c compiles this file and the JNI shim into one TU.
static inline int cfxWebEvaluateCurvatureEnergy(int c00, int c10, int c01, int c11, int cMid) {
    int min_h = c00, max_h = c00;
    if (c10 < min_h) min_h = c10;
    if (c10 > max_h) max_h = c10;
    if (c01 < min_h) min_h = c01;
    if (c01 > max_h) max_h = c01;
    if (c11 < min_h) min_h = c11;
    if (c11 > max_h) max_h = c11;
    if (cMid < min_h) min_h = cMid;
    if (cMid > max_h) max_h = cMid;
    const int drop = max_h - min_h;

    const int laplacian = abs(4 * cMid - (c00 + c10 + c01 + c11));
    const int saddle = abs((c00 + c11) - (c10 + c01));

    int energy = drop;
    if (((laplacian + 1) >> 1) > energy) energy = (laplacian + 1) >> 1;
    if (saddle > energy) energy = saddle;
    return energy;
}

// MIRROR of native/shim/adaptive_macro.h: same subdivision gate, 5-point topology, waterline
// band and rounding. Any change there MUST land here in the same commit, or the web preview map
// diverges from the in-game rendering.
static inline int cfxWebEvaluateAdaptiveMacroGrid(
    int *macro, int gridW, int gridH,
    int minX4, int minZ4, const CfxWebNoiseDetail *detail
)
{
    const int W = gridW;
    const int H = gridH;
    /* Empty queries are a caller bug, not a success. */
    if (W <= 0 || H <= 0) return CFX_WEB_BAD_ARGS;

    const int startCellX = floordiv(minX4, 4);
    const int endCellX   = floordiv(minX4 + W - 1, 4);
    const int startCellZ = floordiv(minZ4, 4);
    const int endCellZ   = floordiv(minZ4 + H - 1, 4);

    const int numCellsX = endCellX - startCellX + 1;
    const int numCellsZ = endCellZ - startCellZ + 1;

    const int cornerW = numCellsX + 1;
    const int cornerH = numCellsZ + 1;

    int *corners = (int *)malloc(cornerW * cornerH * sizeof(int));
    if (!corners) return CFX_WEB_ALLOC;

    for (int cz = 0; cz < cornerH; cz++) {
        int worldZ4 = (startCellZ + cz) * 4;
        for (int cx = 0; cx < cornerW; cx++) {
            int worldX4 = (startCellX + cx) * 4;
            corners[cz * cornerW + cx] = cfxWebModernOverviewHeight(worldX4, worldZ4, detail);
        }
    }

    for (int cz = 0; cz < numCellsZ; cz++) {
        const int cellWorldZ4 = (startCellZ + cz) * 4;
        int lz0 = cellWorldZ4 - minZ4;
        int lz1 = lz0 + 4;
        int clampZ0 = (lz0 < 0) ? 0 : lz0;
        int clampZ1 = (lz1 > H) ? H : lz1;
        if (clampZ0 >= clampZ1) continue;

        for (int cx = 0; cx < numCellsX; cx++) {
            const int cellWorldX4 = (startCellX + cx) * 4;
            int lx0 = cellWorldX4 - minX4;
            int lx1 = lx0 + 4;
            int clampX0 = (lx0 < 0) ? 0 : lx0;
            int clampX1 = (lx1 > W) ? W : lx1;
            if (clampX0 >= clampX1) continue;

            int c00 = corners[cz * cornerW + cx];
            int c10 = corners[cz * cornerW + (cx + 1)];
            int c01 = corners[(cz + 1) * cornerW + cx];
            int c11 = corners[(cz + 1) * cornerW + (cx + 1)];

            int midX = cellWorldX4 + 2;
            int midZ = cellWorldZ4 + 2;
            int cMid = cfxWebModernOverviewHeight(midX, midZ, detail);

            int min_h = c00, max_h = c00;
            if (c10 < min_h) min_h = c10;
            if (c10 > max_h) max_h = c10;
            if (c01 < min_h) min_h = c01;
            if (c01 > max_h) max_h = c01;
            if (c11 < min_h) min_h = c11;
            if (c11 > max_h) max_h = c11;
            if (cMid < min_h) min_h = cMid;
            if (cMid > max_h) max_h = cMid;

            const int is_waterline = (min_h <= CFX_WEB_WATERLINE_CELL_HI && max_h >= CFX_WEB_WATERLINE_CELL_LO);
            const int energy = cfxWebEvaluateCurvatureEnergy(c00, c10, c01, c11, cMid);

            if (energy > 4 || is_waterline) {
                int cTop   = (c00 + c10 + 1) >> 1;
                int cBot   = (c01 + c11 + 1) >> 1;
                int cLeft  = (c00 + c01 + 1) >> 1;
                int cRight = (c10 + c11 + 1) >> 1;

                for (int qz = 0; qz < 2; qz++) {
                    int subZ0 = clampZ0 > (lz0 + qz * 2) ? clampZ0 : (lz0 + qz * 2);
                    int subZ1 = clampZ1 < (lz0 + (qz + 1) * 2) ? clampZ1 : (lz0 + (qz + 1) * 2);
                    if (subZ0 >= subZ1) continue;

                    for (int qx = 0; qx < 2; qx++) {
                        int subX0 = clampX0 > (lx0 + qx * 2) ? clampX0 : (lx0 + qx * 2);
                        int subX1 = clampX1 < (lx0 + (qx + 1) * 2) ? clampX1 : (lx0 + (qx + 1) * 2);
                        if (subX0 >= subX1) continue;

                        int qc00, qc10, qc01, qc11;
                        if (qz == 0 && qx == 0) { qc00 = c00; qc10 = cTop; qc01 = cLeft; qc11 = cMid; }
                        else if (qz == 0 && qx == 1) { qc00 = cTop; qc10 = c10; qc01 = cMid; qc11 = cRight; }
                        else if (qz == 1 && qx == 0) { qc00 = cLeft; qc10 = cMid; qc01 = c01; qc11 = cBot; }
                        else { qc00 = cMid; qc10 = cRight; qc01 = cBot; qc11 = c11; }

                        int qmin = qc00, qmax = qc00;
                        if (qc10 < qmin) qmin = qc10;
                        if (qc10 > qmax) qmax = qc10;
                        if (qc01 < qmin) qmin = qc01;
                        if (qc01 > qmax) qmax = qc01;
                        if (qc11 < qmin) qmin = qc11;
                        if (qc11 > qmax) qmax = qc11;

                        const int q_is_waterline = (qmin <= CFX_WEB_WATERLINE_CELL_HI && qmax >= CFX_WEB_WATERLINE_CELL_LO);
                        if (qmax - qmin > 5 || q_is_waterline) {
                            for (int lz = subZ0; lz < subZ1; lz++) {
                                int worldZ4 = minZ4 + lz;
                                for (int lx = subX0; lx < subX1; lx++) {
                                    int worldX4 = minX4 + lx;
                                    macro[lz * W + lx] = cfxWebModernOverviewHeight(worldX4, worldZ4, detail);
                                }
                            }
                        } else {
                            int qWorldX4 = cellWorldX4 + qx * 2;
                            int qWorldZ4 = cellWorldZ4 + qz * 2;
                            for (int lz = subZ0; lz < subZ1; lz++) {
                                int dz = (minZ4 + lz) - qWorldZ4;
                                for (int lx = subX0; lx < subX1; lx++) {
                                    int dx = (minX4 + lx) - qWorldX4;
                                    int top = cfxWebLerpSymmetric(qc00, qc10, dx, 2);
                                    int bot = cfxWebLerpSymmetric(qc01, qc11, dx, 2);
                                    macro[lz * W + lx] = cfxWebLerpSymmetric(top, bot, dz, 2);
                                }
                            }
                        }
                    }
                }
            } else {
                for (int lz = clampZ0; lz < clampZ1; lz++) {
                    int dz = (minZ4 + lz) - cellWorldZ4;
                    for (int lx = clampX0; lx < clampX1; lx++) {
                        int dx = (minX4 + lx) - cellWorldX4;
                        int top = cfxWebLerpSymmetric(c00, c10, dx, 4);
                        int bot = cfxWebLerpSymmetric(c01, c11, dx, 4);
                        macro[lz * W + lx] = cfxWebLerpSymmetric(top, bot, dz, 4);
                    }
                }
            }
        }
    }

    free(corners);
    return CFX_WEB_OK;
}

/* sampleOctaveAmp over the octave suffix [firstOct, octcnt). octdepth stores
 * its octaves finest-first (see cfxWebLegacyDepthOctaveFloor), so a suffix
 * start drops the shortest-wavelength octaves while keeping the accumulation
 * order of the survivors identical to sampleOctaveAmp. */
static double cfxWebSampleOctaveAmpSuffix(const OctaveNoise *noise, double x, double y, double z,
        double yamp, double ymin, int ydefault, int firstOct)
{
    double v = 0;
    int i;
    for (i = firstOct > 0 ? firstOct : 0; i < noise->octcnt; i++)
    {
        PerlinNoise *p = noise->octaves + i;
        double lf = p->lacunarity;
        double ax = maintainPrecision(x * lf);
        double ay = ydefault ? -p->b : maintainPrecision(y * lf);
        double az = maintainPrecision(z * lf);
        double pv = samplePerlin(p, ax, ay, az, yamp * lf, ymin * lf);
        v += p->amplitude * pv;
    }
    return v;
}

/*
 * Octave truncation for the legacy depth noise on coarse LOD windows
 * (mirrors the JNI shim's cfxLegacyDepthOctaveFloor). octdepth is built with
 * omin=-15 and 16 octaves, finest-first: octave i carries wavelength
 * 2^i/50 blocks at the overview's sampling argument and the eight finest
 * octaves hold just 0.39% of the total amplitude. Coarse windows skip the
 * octaves shorter than half the sampling stride - the same "one octave
 * beyond the strict stride Nyquist limit" cut the modern coarse lattices
 * apply. Waterline micro queries and small exact-anchor grids stay on the
 * full-detail per-pixel entry (see CFX_WEB_LEGACY_TRUNCATE_MIN_CELLS).
 */
/* Octave count of the legacy depth noise (`octdepth`, omin=-15). */
#define CFX_WEB_LEGACY_DEPTH_OCTAVES 16

static int cfxWebLegacyDepthOctaveFloor(int stride)
{
    int k = 0;
    /* Stop one short of the octave count: an empty suffix would make the
     * depth term identically zero and collapse every height to a constant
     * (mirrors the JNI shim). */
    while (k < CFX_WEB_LEGACY_DEPTH_OCTAVES - 1 && (double) (1 << k) < 25.0 * stride)
        k++;
    return k;
}

/* Biome-independent part of the legacy overview height, as the per-pixel
 * formula: the depth-noise offset with its full clamp chain. */
static double cfxWebLegacyDensityOffset(
    const SurfaceNoise *sn, double quartX, double quartZ, int firstOct
)
{
    double offset = cfxWebSampleOctaveAmpSuffix(
        &sn->octdepth, quartX * 200.0, 10.0, quartZ * 200.0,
        1.0, 0.0, 1.0, firstOct
    );
    offset *= 65535.0 / 8000.0;
    if (offset < 0.0)
        offset *= -0.3;
    offset = offset * 3.0 - 2.0;
    if (offset > 1.0)
        offset = 1.0;
    offset *= 17.0 / 64.0;
    return offset < 0.0 ? offset / 28.0 : offset / 40.0;
}

static int cfxWebLegacyOverviewHeight(int biome, int blockX, int blockZ)
{
    double biomeDepth, biomeScale;
    getBiomeDepthAndScale(biome, &biomeDepth, &biomeScale, NULL);
    (void) biomeScale;
    const double blendedDepth = ((biomeDepth * 4.0 - 1.0) / 8.0)
        * (17.0 / 64.0);
    const double densityOffset = cfxWebLegacyDensityOffset(
        &surfaceNoise, blockX / 4.0, blockZ / 4.0, 0
    );
    return (int) floor(128.0 * (0.53125 + densityOffset + blendedDepth));
}

/*
 * Memo-aware wrapper for the legacy overview biome grid (mirrors the JNI
 * shim's cfxGenerateOverviewBiomes): the tile flow requests the identical
 * strided window twice per tile - once inside the overview heights, once for
 * the biome layer, with the LOD0-1 exact-residual anchor window interleaved -
 * so two slots turn the second full layer-stack pass into a memcpy. WASM
 * generator state is a single instance driven by one worker, so statics are
 * safe. Memoize tile-sized windows only (see CFX_WEB_OVERVIEW_MEMO_MAX_CELLS).
 */
#define CFX_WEB_OVERVIEW_MEMO_MAX_CELLS (1 << 17)
#define CFX_WEB_OVERVIEW_MEMO_SLOTS 2

static int webOverviewMemoValid[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoX[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoZ[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoW[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoH[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoStride[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int *webOverviewMemoBiomes[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static size_t webOverviewMemoCap[CFX_WEB_OVERVIEW_MEMO_SLOTS];
static int webOverviewMemoNext;

static int cfxWebOverviewBiomes(
    int blockX, int blockZ, int w, int h, int blockStride, int *out
)
{
    const int cells = w * h;
    int slot;
    for (slot = 0; slot < CFX_WEB_OVERVIEW_MEMO_SLOTS; slot++)
    {
        if (webOverviewMemoValid[slot]
            && webOverviewMemoX[slot] == blockX
            && webOverviewMemoZ[slot] == blockZ
            && webOverviewMemoW[slot] == w
            && webOverviewMemoH[slot] == h
            && webOverviewMemoStride[slot] == blockStride)
        {
            memcpy(out, webOverviewMemoBiomes[slot], sizeof(int) * (size_t) cells);
            return CFX_WEB_OK;
        }
    }

    const int scale = blockStride < 4 ? 1 : 4;
    const int err = cfxWebGenerateBiomesStrided(
        scale, floordiv(blockX, scale), floordiv(blockZ, scale),
        w, h, blockStride < 4 ? blockStride : blockStride / 4, out
    );
    if (err != CFX_WEB_OK)
        return err;

    if (cells <= CFX_WEB_OVERVIEW_MEMO_MAX_CELLS)
    {
        const int target = webOverviewMemoNext;
        webOverviewMemoNext = (target + 1) % CFX_WEB_OVERVIEW_MEMO_SLOTS;
        if (webOverviewMemoCap[target] < (size_t) cells)
        {
            int *grown = realloc(
                webOverviewMemoBiomes[target], sizeof(int) * (size_t) cells);
            if (grown != NULL)
            {
                webOverviewMemoBiomes[target] = grown;
                webOverviewMemoCap[target] = (size_t) cells;
            }
        }
        if (webOverviewMemoCap[target] >= (size_t) cells)
        {
            memcpy(webOverviewMemoBiomes[target], out, sizeof(int) * (size_t) cells);
            webOverviewMemoValid[target] = 1;
            webOverviewMemoX[target] = blockX;
            webOverviewMemoZ[target] = blockZ;
            webOverviewMemoW[target] = w;
            webOverviewMemoH[target] = h;
            webOverviewMemoStride[target] = blockStride;
        }
    }
    return CFX_WEB_OK;
}

/* Coarse legacy overview windows at or above this cell count skip the
 * sub-Nyquist depth-noise octaves; the exact-residual anchor grids and the
 * stride-4 waterline micro queries stay below the bar and keep full detail
 * (mirrors the JNI shim's CFX_LEGACY_TRUNCATE_MIN_CELLS). */
#define CFX_WEB_LEGACY_TRUNCATE_MIN_CELLS 4096


static int cfxWebOverviewHeightsImpl(
    int blockX, int blockZ, int w, int h, int stride, int *out,
    const CfxWebNoiseDetail *detail, int truncateLegacy
)
{
    if (mc >= MC_1_18)
    {
        if (stride <= 4 && (w > 1 || h > 1))
        {
            const int lastX = blockX + (w - 1) * stride;
            const int lastZ = blockZ + (h - 1) * stride;
            const int minX4 = floordiv(blockX, 4);
            const int minZ4 = floordiv(blockZ, 4);
            const int maxX4 = floordiv(lastX, 4) + 1;
            const int maxZ4 = floordiv(lastZ, 4) + 1;
            const int gridW = maxX4 - minX4 + 1;
            const int gridH = maxZ4 - minZ4 + 1;
            int *macro = malloc(sizeof(int) * (size_t) gridW * gridH);
            if (macro == NULL)
                return CFX_WEB_ALLOC;
            CfxWebNoiseDetail macroDetail = cfxWebNoiseDetailForStride(&generator.bn.terrain, 4);
            const CfxWebNoiseDetail *activeDetail = detail->truncated ? detail : &macroDetail;
            const int macroErr = cfxWebEvaluateAdaptiveMacroGrid(macro, gridW, gridH, minX4, minZ4, activeDetail);
            if (macroErr != CFX_WEB_OK)
            {
                free(macro);
                return macroErr;
            }
            int j, i;
            for (j = 0; j < h; j++)
            {
                const int sampleZ = blockZ + j * stride;
                const int z4 = floordiv(sampleZ, 4);
                const int fz = sampleZ - z4 * 4;
                const int iz = z4 - minZ4;
                for (i = 0; i < w; i++)
                {
                    const int sampleX = blockX + i * stride;
                    const int x4 = floordiv(sampleX, 4);
                    const int fx = sampleX - x4 * 4;
                    const int ix = x4 - minX4;
                    const int top = cfxWebLerpSymmetric(macro[iz*gridW+ix], macro[iz*gridW+ix+1], fx, 4);
                    const int bottom = cfxWebLerpSymmetric(macro[(iz+1)*gridW+ix], macro[(iz+1)*gridW+ix+1], fx, 4);
                    out[j*w+i] = cfxWebLerpSymmetric(top, bottom, fz, 4);
                }
            }
            free(macro);
        }
        else
        {
            int j, i;
            for (j = 0; j < h; j++)
                for (i = 0; i < w; i++)
                    out[j*w+i] = cfxWebModernOverviewHeight(
                        floordiv(blockX + i*stride, 4),
                        floordiv(blockZ + j*stride, 4), detail
                    );
        }
        return CFX_WEB_OK;
    }

    /* --- pre-1.18 dispatch (mirrors the JNI shim) -----------------------
     * The legacy height is a closed form: floor(128 * (0.53125 +
     * densityOffset(x,z) + blendedDepth(biome))). stride < 4 solves the
     * depth noise once per world-aligned quart corner - vanilla 1.17 itself
     * evaluates the depth noise per quart column - and bilinearly
     * interpolates the biome-independent base per output pixel; stride >= 4
     * windows above CFX_WEB_LEGACY_TRUNCATE_MIN_CELLS skip the depth-noise
     * octaves shorter than half the sampling stride. Waterline micro
     * queries and small anchor grids keep the full-detail per-pixel entry. */
    const int cells = w * h;
    int *biomes = malloc(sizeof(int) * (size_t) cells);
    if (biomes == NULL)
        return CFX_WEB_ALLOC;
    const int err = cfxWebOverviewBiomes(blockX, blockZ, w, h, stride, biomes);
    if (err != CFX_WEB_OK)
    {
        free(biomes);
        return err;
    }

    if (stride < 4 && (w > 1 || h > 1))
    {
        const int lastX = blockX + (w - 1) * stride;
        const int lastZ = blockZ + (h - 1) * stride;
        const int minX4 = floordiv(blockX, 4);
        const int minZ4 = floordiv(blockZ, 4);
        const int maxX4 = floordiv(lastX, 4) + 1;
        const int maxZ4 = floordiv(lastZ, 4) + 1;
        const int gridW = maxX4 - minX4 + 1;
        const int gridH = maxZ4 - minZ4 + 1;
        double *base = malloc(sizeof(double) * (size_t) gridW * gridH);
        if (base == NULL)
        {
            free(biomes);
            return CFX_WEB_ALLOC;
        }
        int j, i;
        /* The lattice resolves one offset per 4x4-block cell, so the corner
         * solves apply the same coarse-window octave cut as a stride-4
         * window: octaves shorter than half the cell size hold 0.39% of the
         * amplitude and only alias inside the bilinear interpolation. */
        const int latticeFirstOct = cfxWebLegacyDepthOctaveFloor(4);
        for (j = 0; j < gridH; j++)
            for (i = 0; i < gridW; i++)
                base[j*gridW+i] = 0.53125 + cfxWebLegacyDensityOffset(
                    &surfaceNoise, (double) (minX4 + i), (double) (minZ4 + j),
                    latticeFirstOct
                );
        for (j = 0; j < h; j++)
        {
            const int sampleZ = blockZ + j * stride;
            const int z4 = floordiv(sampleZ, 4);
            const double fz = (double) (sampleZ - z4*4) / 4.0;
            const int iz = z4 - minZ4;
            for (i = 0; i < w; i++)
            {
                const int sampleX = blockX + i * stride;
                const int x4 = floordiv(sampleX, 4);
                const double fx = (double) (sampleX - x4*4) / 4.0;
                const int ix = x4 - minX4;
                double biomeDepth, biomeScale;
                getBiomeDepthAndScale(biomes[j*w+i], &biomeDepth, &biomeScale, NULL);
                (void) biomeScale;
                const double blendedDepth = ((biomeDepth * 4.0 - 1.0) / 8.0)
                    * (17.0 / 64.0);
                const double b00 = base[iz*gridW+ix];
                const double top = b00 + (base[iz*gridW+ix+1] - b00) * fx;
                const double b01 = base[(iz+1)*gridW+ix];
                const double bottom = b01 + (base[(iz+1)*gridW+ix+1] - b01) * fx;
                const double lerped = top + (bottom - top) * fz;
                out[j*w+i] = (int) floor(128.0 * (lerped + blendedDepth));
            }
        }
        free(base);
    }
    else if (truncateLegacy && stride >= 4 && (w > 1 || h > 1)
        && cells >= CFX_WEB_LEGACY_TRUNCATE_MIN_CELLS)
    {
        const int firstOct = cfxWebLegacyDepthOctaveFloor(stride);
        int j, i;
        for (j = 0; j < h; j++)
            for (i = 0; i < w; i++)
            {
                double biomeDepth, biomeScale;
                getBiomeDepthAndScale(biomes[j*w+i], &biomeDepth, &biomeScale, NULL);
                (void) biomeScale;
                const double blendedDepth = ((biomeDepth * 4.0 - 1.0) / 8.0)
                    * (17.0 / 64.0);
                const double densityOffset = cfxWebLegacyDensityOffset(
                    &surfaceNoise, (blockX + i*stride) / 4.0,
                    (blockZ + j*stride) / 4.0, firstOct
                );
                out[j*w+i] =
                    (int) floor(128.0 * (0.53125 + densityOffset + blendedDepth));
            }
    }
    else
    {
        int j, i;
        for (j = 0; j < h; j++)
            for (i = 0; i < w; i++)
                out[j*w+i] = cfxWebLegacyOverviewHeight(
                    biomes[j*w+i], blockX + i*stride, blockZ + j*stride
                );
    }
    free(biomes);
    return CFX_WEB_OK;
}

static int cfxWebOverviewHeights(
    int blockX, int blockZ, int w, int h, int stride, int *out
)
{
    /* 1x1 micro-queries are strictly reserved for waterline / coastline point precision */
    CfxWebNoiseDetail detail = (w == 1 && h == 1)
        ? CFX_WEB_DETAIL_FULL
        : cfxWebNoiseDetailForStride(&generator.bn.terrain, stride);
    return cfxWebOverviewHeightsImpl(
        blockX, blockZ, w, h, stride, out, &detail, 0
    );
}

/*
 * Coarse-lattice variant for the LOD2-4 anchor sweeps: same geometry, but
 * terrain-noise octaves shorter than the sampling stride are skipped (see
 * CfxWebNoiseDetail). Waterline-band and exact-residual callers must keep the
 * full-detail entry above.
 */
static int cfxWebOverviewHeightsCoarse(
    int blockX, int blockZ, int w, int h, int stride, int *out
)
{
    /* Same adaptive detail as the full entry (1x1 stays full-detail); this entry
     * owns the pre-1.18 octave truncation. */
    CfxWebNoiseDetail detail = (w == 1 && h == 1)
        ? CFX_WEB_DETAIL_FULL
        : cfxWebNoiseDetailForStride(&generator.bn.terrain, stride);
    return cfxWebOverviewHeightsImpl(
        blockX, blockZ, w, h, stride, out, &detail, 1
    );
}

static int cfxWebLerp(int from, int to, int offset, int extent)
{
    return from + floordiv((to - from) * offset, extent);
}

/*
 * Solves the sub-biome lattice's corner anchors for the band gate and the cell
 * loop, mirroring LodSampling.solveSubBiomeAnchors: one height-aware biome
 * sample at every second output pixel (odd tile-local pixels -1+2k; the far
 * corner anchors sit one sub-sample past the grid and their height input falls
 * back to the margin pixel). Heights come from heightData rows/cols 2k, i.e.
 * anchor-anchored reconstruction values, so the sweep may run before the
 * waterline band resolution rewrites the odd pixels - the Java side relies on
 * exactly that order to feed the gate.
 */
static void cfxWebSolveSubBiomeAnchors(
    int blockX0, int blockZ0, int anchorBlockStride,
    int *anchorBiomes, int anchorsW
)
{
    int kz, kx;
    for (kz = 0; kz < anchorsW; kz++)
        for (kx = 0; kx < anchorsW; kx++)
        {
            const int row = kz*2 < CFX_WEB_GRID_SIZE
                ? kz*2 : CFX_WEB_GRID_SIZE - 1;
            const int col = kx*2 < CFX_WEB_GRID_SIZE
                ? kx*2 : CFX_WEB_GRID_SIZE - 1;
            const int height = heightData[row*CFX_WEB_GRID_SIZE + col];
            const int y = height < CFX_WEB_WATER_LEVEL
                ? CFX_WEB_WATER_LEVEL : height;
            int x4, y4, z4;
            voronoiAccess3D(
                generator.sha, blockX0 + kx*anchorBlockStride,
                y, blockZ0 + kz*anchorBlockStride, &x4, &y4, &z4
            );
            anchorBiomes[kz*anchorsW+kx] = sampleBiomeNoise(
                &generator.bn, NULL, x4, y4, z4, NULL, 0
            );
        }
}

/*
 * Whether any biome anchor around an overview quad is water-relevant: the quad
 * spans even pixels 2k..2k+2 and the biome anchors sit at odd pixels 2k-1..2k+3,
 * so the 3x3 block of anchor indices k..k+2 covers the quad plus one anchor of
 * margin per side. Out-of-range anchors are skipped, as on the Java side.
 */
static int cfxWebWaterRelevantNeighbourhood(
    const int *anchorBiomes, int anchorsW, int quadKx, int quadKz
)
{
    int dz, dx;
    for (dz = 0; dz <= 2; dz++)
    {
        const int az = quadKz + dz;
        if (az < 0 || az >= anchorsW)
            continue;
        for (dx = 0; dx <= 2; dx++)
        {
            const int ax = quadKx + dx;
            if (ax < 0 || ax >= anchorsW)
                continue;
            if (cfxWebIsWaterBiome(anchorBiomes[az*anchorsW+ax]))
                return 1;
        }
    }
    return 0;
}

/*
 * Fills heightData with the 1.18+ LOD2-4 anchor-lattice overview, mirroring the
 * Java side's stage order exactly (blockX/blockZ are the tile origin, grid pixel
 * p maps to blockX + p*blockStride for p in [-1, 256]): coarse anchor solves on
 * even tile-local pixels, bilinear reconstruction everywhere (band pixels keep
 * tentative values), then the sub-biome anchor sweep, then the waterline band
 * resolution. A reconstructed odd pixel keeps its interpolated value only where
 * its anchor quad sits deep on one side of the waterline - open water below sea
 * level, or highland at least CFX_WEB_OVERVIEW_INTERPOLATION_MIN above it - or
 * entirely above CFX_WEB_OVERVIEW_BIOME_GATE with no water-relevant biome
 * anchor in the 3x3 neighbourhood, since the band's job there was only
 * hidden-river protection and the biome lattice answers that directly. Every
 * other crossing pixel keeps a fresh stride-4 full-detail solve, so the
 * waterline cannot drift. Returns the biome anchor grid for the caller's cell
 * loop (a count x count int buffer the caller frees).
 */
static int cfxWebOverviewHeightsAnchored(
    int blockX, int blockZ, int blockStride, int **outBiomeAnchors
)
{
    const int minP = -1;
    const int maxP = CFX_WEB_GRID_SIZE - 2;
    const int minK = floordiv(minP, 2);
    const int maxK = floordiv(maxP, 2) + (maxP & 1);
    const int count = maxK - minK + 1;
    int *macro = malloc(sizeof(int) * (size_t) count * count);
    if (macro == NULL)
        return CFX_WEB_ALLOC;
    /* Anchor solves go through the coarse entry: their stride is double the
     * pixel stride, detail finer than that is dropped. */
    int err = cfxWebOverviewHeightsCoarse(
        blockX + 2*minK*blockStride, blockZ + 2*minK*blockStride,
        count, count, 2*blockStride, macro
    );
    int *biomeAnchors = NULL;
    if (err == CFX_WEB_OK)
    {
        int j, i;
        for (j = 0; j < CFX_WEB_GRID_SIZE; j++)
        {
            const int pixelZ = minP + j;
            const int kz = floordiv(pixelZ, 2) - minK;
            const int oddZ = pixelZ - 2*floordiv(pixelZ, 2);
            for (i = 0; i < CFX_WEB_GRID_SIZE; i++)
            {
                const int pixelX = minP + i;
                const int kx = floordiv(pixelX, 2) - minK;
                const int oddX = pixelX - 2*floordiv(pixelX, 2);
                const int h00 = macro[kz*count+kx];
                int value = h00;
                if (oddX || oddZ)
                {
                    /* Guard the right-hand anchor: at the last lattice column kx+1 would wrap into
                     * the next row (and read past the buffer on the last row). */
                    const int h10 = (kx + 1 < count) ? macro[kz*count+kx+1] : h00;
                    const int top = oddX ? cfxWebLerp(h00, h10, 1, 2) : h00;
                    if (oddZ)
                    {
                        const int h01 = macro[(kz+1)*count+kx];
                        const int bottom = oddX && (kx + 1 < count)
                            ? cfxWebLerp(h01, macro[(kz+1)*count+kx+1], 1, 2)
                            : h01;
                        value = cfxWebLerp(top, bottom, 1, 2);
                    }
                    else
                    {
                        value = top;
                    }
                }
                heightData[j*CFX_WEB_GRID_SIZE+i] = value;
            }
        }
        biomeAnchors = malloc(sizeof(int) * (size_t) count * count);
        if (biomeAnchors == NULL)
        {
            err = CFX_WEB_ALLOC;
        }
        else
        {
            cfxWebSolveSubBiomeAnchors(
                blockX - blockStride, blockZ - blockStride,
                2*blockStride, biomeAnchors, count
            );
        }
    }
    if (err == CFX_WEB_OK)
    {
        int j, i;
        for (j = 0; j < CFX_WEB_GRID_SIZE && err == CFX_WEB_OK; j++)
        {
            const int pixelZ = minP + j;
            const int kz = floordiv(pixelZ, 2) - minK;
            const int oddZ = pixelZ - 2*floordiv(pixelZ, 2);
            for (i = 0; i < CFX_WEB_GRID_SIZE && err == CFX_WEB_OK; i++)
            {
                const int pixelX = minP + i;
                const int kx = floordiv(pixelX, 2) - minK;
                const int oddX = pixelX - 2*floordiv(pixelX, 2);
                if (!oddX && !oddZ)
                    continue;
                const int h00 = macro[kz*count+kx];
                int lowest = h00;
                int highest = h00;
                /* Bounds check, not a parity check: the envelope must keep the right-hand anchor
                 * for every pixel that has one, and only skip it at the last lattice column where
                 * kx+1 would wrap into the next row. */
                const int hasRight = (kx + 1 < count);
                if (hasRight)
                {
                    const int h10 = macro[kz*count+kx+1];
                    if (h10 < lowest) lowest = h10;
                    if (h10 > highest) highest = h10;
                }
                if (oddZ)
                {
                    const int h01 = macro[(kz+1)*count+kx];
                    if (h01 < lowest) lowest = h01;
                    if (h01 > highest) highest = h01;
                    if (hasRight)
                    {
                        const int h11 = macro[(kz+1)*count+kx+1];
                        if (h11 < lowest) lowest = h11;
                        if (h11 > highest) highest = h11;
                    }
                }
                if (highest < CFX_WEB_OVERVIEW_INTERPOLATION_MAX_WATER
                    || lowest >= CFX_WEB_OVERVIEW_INTERPOLATION_MIN)
                {
                    continue;
                }
                if (lowest >= CFX_WEB_OVERVIEW_BIOME_GATE
                    && !cfxWebWaterRelevantNeighbourhood(
                        biomeAnchors, count, kx + minK, kz + minK))
                {
                    continue;
                }
                /* Stride 4 keeps the per-cell solve a per-pixel overview used;
                 * a stride-1 query would blend quart cells. Full detail, not
                 * the coarse entry, because these pixels are the waterline. */
                err = cfxWebOverviewHeights(
                    blockX + pixelX*blockStride,
                    blockZ + pixelZ*blockStride,
                    1, 1, 4, &heightData[j*CFX_WEB_GRID_SIZE+i]
                );
            }
        }
    }
    free(macro);
    if (err != CFX_WEB_OK)
    {
        free(biomeAnchors);
        return err;
    }
    *outBiomeAnchors = biomeAnchors;
    return CFX_WEB_OK;
}

static int cfxWebApplyExactResiduals(
    int blockX, int blockZ, int lod, int blockStride, int *fluidConfidence
)
{
    const int correctionStride = lod == 0 ? 8 : 16;
    const int pixelSpan = CFX_WEB_GRID_SIZE - 1;
    const int intervals = (pixelSpan + correctionStride - 1) / correctionStride;
    const int anchorSize = intervals + 1;
    const int cells = anchorSize * anchorSize;
    const int anchorStride = correctionStride * blockStride;
    int *overview = malloc(sizeof(int) * (size_t) cells);
    int *exact = malloc(sizeof(int) * (size_t) cells);
    int *fluid = malloc(sizeof(int) * (size_t) cells);
    int *surface = malloc(sizeof(int) * (size_t) cells);
    int *flags = malloc(sizeof(int) * (size_t) cells);
    if (overview == NULL || exact == NULL || fluid == NULL
        || surface == NULL || flags == NULL)
    {
        free(overview); free(exact); free(fluid); free(surface); free(flags);
        return CFX_WEB_ALLOC;
    }
    int err = cfxWebOverviewHeights(
        blockX, blockZ, anchorSize, anchorSize, anchorStride, overview
    );
    if (err == CFX_WEB_OK)
    {
        err = mapOverworldSurfaceColumns(
            exact, fluid, surface, flags, &generator, &surfaceNoise,
            blockX, blockZ, anchorSize, anchorSize, anchorStride
        ) == 0 ? CFX_WEB_OK : CFX_WEB_GENERATION;
    }
    if (err == CFX_WEB_OK)
    {
        int j, i;
        for (j = 0; j < anchorSize; j++)
            for (i = 0; i < anchorSize; i++)
                overview[j*anchorSize+i] = exact[j*anchorSize+i]
                    - overview[j*anchorSize+i];
        for (j = 0; j < CFX_WEB_GRID_SIZE; j++)
        {
            const int az0 = j / correctionStride;
            const int az1 = az0 + 1;
            const int fz = j % correctionStride;
            for (i = 0; i < CFX_WEB_GRID_SIZE; i++)
            {
                const int ax0 = i / correctionStride;
                const int ax1 = ax0 + 1;
                const int fx = i % correctionStride;
                const int top = cfxWebLerp(
                    overview[az0*anchorSize+ax0], overview[az0*anchorSize+ax1],
                    fx, correctionStride
                );
                const int bottom = cfxWebLerp(
                    overview[az1*anchorSize+ax0], overview[az1*anchorSize+ax1],
                    fx, correctionStride
                );
                const int index = j*CFX_WEB_GRID_SIZE+i;
                if (lod == 0)
                {
                    const int fluidTop = cfxWebLerp(
                        (flags[az0*anchorSize+ax0] & 1) ? 256 : 0,
                        (flags[az0*anchorSize+ax1] & 1) ? 256 : 0,
                        fx, correctionStride
                    );
                    const int fluidBottom = cfxWebLerp(
                        (flags[az1*anchorSize+ax0] & 1) ? 256 : 0,
                        (flags[az1*anchorSize+ax1] & 1) ? 256 : 0,
                        fx, correctionStride
                    );
                    fluidConfidence[index] = cfxWebLerp(
                        fluidTop, fluidBottom, fz, correctionStride
                    );
                }
                if (lod == 0 && fluidConfidence[index] > 128)
                {
                    const int exactTop = cfxWebLerp(
                        exact[az0*anchorSize+ax0], exact[az0*anchorSize+ax1],
                        fx, correctionStride
                    );
                    const int exactBottom = cfxWebLerp(
                        exact[az1*anchorSize+ax0], exact[az1*anchorSize+ax1],
                        fx, correctionStride
                    );
                    heightData[index] = cfxWebLerp(
                        exactTop, exactBottom, fz, correctionStride
                    );
                }
                else
                {
                    heightData[index] += cfxWebLerp(
                        top, bottom, fz, correctionStride
                    );
                }
            }
        }
    }
    free(overview); free(exact); free(fluid); free(surface); free(flags);
    return err;
}

static int cfxWebIsWaterBiome(int biome)
{
    switch (biome)
    {
        case 0: case 7: case 10: case 11: case 24:
        case 44: case 45: case 46: case 48: case 49: case 50:
            return 1;
        default:
            return 0;
    }
}

static int cfxWebGenerateOverworld(int blockX, int blockZ, int lod, int exact)
{
    const int blockStride = 1 << lod;
    const int originX = blockX - blockStride;
    const int originZ = blockZ - blockStride;
    int *fluidConfidence = calloc(CFX_WEB_GRID_CELLS, sizeof(int));
    if (fluidConfidence == NULL)
        return CFX_WEB_ALLOC;
    int *biomeAnchors = NULL;
    int err;
    if (mc >= MC_1_18 && lod >= 2)
    {
        err = cfxWebOverviewHeightsAnchored(
            blockX, blockZ, blockStride, &biomeAnchors
        );
        if (err != CFX_WEB_OK)
        {
            biomeAnchors = NULL;
            err = cfxWebOverviewHeights(
                originX, originZ, CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE,
                blockStride, heightData
            );
        }
    }
    else
    {
        err = cfxWebOverviewHeights(
            originX, originZ, CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE,
            blockStride, heightData
        );
    }
    if (err == CFX_WEB_OK && exact && lod <= 1)
        err = cfxWebApplyExactResiduals(
            originX, originZ, lod, blockStride, fluidConfidence
        );
    if (err == CFX_WEB_OK)
    {
        if (mc >= MC_1_18 && biomeAnchors != NULL)
        {
            /*
             * LOD2-4: the cell lattice answers the plain per-pixel biome table
             * (one sample per pixel, no sub-sampling), the subsumption the Java
             * side performs when it array-copies the sweep into biomeId.
             */
            cfxWebRunSubBiomeCells(
                blockX, blockZ, lod, biomeAnchors,
                CFX_WEB_GRID_SIZE / 2 + 1
            );
        }
        else if (mc >= MC_1_18)
        {
            int j, i;
            for (j = 0; j < CFX_WEB_GRID_SIZE; j++)
                for (i = 0; i < CFX_WEB_GRID_SIZE; i++)
                {
                    const int index = j*CFX_WEB_GRID_SIZE+i;
                    const int x = originX + i*blockStride;
                    const int z = originZ + j*blockStride;
                    const int y = heightData[index] < CFX_WEB_WATER_LEVEL
                        ? CFX_WEB_WATER_LEVEL : heightData[index];
                    int x4, y4, z4;
                    voronoiAccess3D(generator.sha, x, y, z, &x4, &y4, &z4);
                    biomeData[index] = sampleBiomeNoise(
                        &generator.bn, NULL, x4, y4, z4, NULL, 0
                    );
                }
        }
        else
        {
            err = cfxWebOverviewBiomes(
                originX, originZ, CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE,
                blockStride, biomeData
            );
        }
    }
    if (err == CFX_WEB_OK)
    {
        int i;
        for (i = 0; i < CFX_WEB_GRID_CELLS; i++)
        {
            const int belowSea = heightData[i] < CFX_WEB_WATER_LEVEL;
            const int fluid = lod == 0
                ? fluidConfidence[i] >= 128
                : heightData[i] < CFX_WEB_WATER_LEVEL - 1;
            const int water = belowSea && (fluid || cfxWebIsWaterBiome(biomeData[i]));
            int depth = water ? CFX_WEB_WATER_LEVEL - heightData[i] : 0;
            if (depth < 0) depth = 0;
            if (depth > 255) depth = 255;
            surfaceData[i] = (water ? CFX_WEB_SURFACE_WATER : 0) | (depth << 8);
        }
    }
    free(biomeAnchors);
    free(fluidConfidence);
    return err;
}

static int cfxWebGenerateFlatDimension(int blockX, int blockZ, int lod)
{
    const int blockStride = 1 << lod;
    const int scale = blockStride < 4 ? 1 : 4;
    const int originX = blockX - blockStride;
    const int originZ = blockZ - blockStride;
    const int err = cfxWebGenerateBiomesStrided(
        scale, floordiv(originX, scale), floordiv(originZ, scale),
        CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE,
        blockStride / scale, biomeData
    );
    if (err != CFX_WEB_OK)
        return err;
    const int height = dimension == DIM_NETHER ? CFX_WEB_NETHER_ROOF_Y : 64;
    int i;
    for (i = 0; i < CFX_WEB_GRID_CELLS; i++)
    {
        heightData[i] = height;
        surfaceData[i] = 0;
    }
    return CFX_WEB_OK;
}

static int cfxWebEndHeightsStrided(
    int x4, int z4, int w, int h, int stride, int *out
)
{
    const int rawWidth = (w - 1) * stride + 1;
    float *row = malloc(sizeof(float) * (size_t) rawWidth);
    if (row == NULL)
        return CFX_WEB_ALLOC;
    int j, i;
    for (j = 0; j < h; j++)
    {
        if (mapEndSurfaceHeight(
            row, &generator.en, &surfaceNoise,
            x4, z4 + j * stride, rawWidth, 1, 4, 0
        ) != 0)
        {
            free(row);
            return CFX_WEB_GENERATION;
        }
        for (i = 0; i < w; i++)
            out[j*w+i] = (int) floorf(row[i*stride]);
    }
    free(row);
    return CFX_WEB_OK;
}

static int cfxWebGenerateEnd(int blockX, int blockZ, int lod)
{
    const int blockStride = 1 << lod;
    int err = CFX_WEB_OK;
    if (lod <= 1)
    {
        const int sMin = floordiv(-blockStride, 4);
        const int sMax = floordiv(256 * blockStride, 4) + 1;
        const int sampleSize = sMax - sMin + 1;
        int *raw = malloc(sizeof(int) * (size_t) sampleSize * sampleSize);
        if (raw == NULL)
            return CFX_WEB_ALLOC;
        err = cfxWebEndHeightsStrided(
            floordiv(blockX, 4) + sMin, floordiv(blockZ, 4) + sMin,
            sampleSize, sampleSize, 1, raw
        );
        if (err == CFX_WEB_OK)
        {
            int pz, px;
            for (pz = -1; pz <= 256; pz++)
            {
                const int offsetZ = pz * blockStride;
                const int baseZ = floordiv(offsetZ, 4);
                const int fz = offsetZ - baseZ * 4;
                const int z0 = baseZ - sMin;
                for (px = -1; px <= 256; px++)
                {
                    const int offsetX = px * blockStride;
                    const int baseX = floordiv(offsetX, 4);
                    const int fx = offsetX - baseX * 4;
                    const int x0 = baseX - sMin;
                    const int a = raw[z0*sampleSize+x0];
                    const int b = raw[z0*sampleSize+x0+1];
                    const int c = raw[(z0+1)*sampleSize+x0];
                    const int d = raw[(z0+1)*sampleSize+x0+1];
                    const int index = (pz+1)*CFX_WEB_GRID_SIZE+px+1;
                    if (a == 0 && b == 0 && c == 0 && d == 0)
                        heightData[index] = INT32_MIN;
                    else
                    {
                        const int top = cfxWebLerp(a, b, fx, 4);
                        const int bottom = cfxWebLerp(c, d, fx, 4);
                        heightData[index] = cfxWebLerp(top, bottom, fz, 4);
                    }
                }
            }
        }
        free(raw);
    }
    else if (lod == 2)
    {
        err = cfxWebEndHeightsStrided(
            floordiv(blockX, 4) - 1, floordiv(blockZ, 4) - 1,
            CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE, 1, heightData
        );
        int i;
        for (i = 0; err == CFX_WEB_OK && i < CFX_WEB_GRID_CELLS; i++)
            if (heightData[i] == 0) heightData[i] = INT32_MIN;
    }
    else if (lod == 3)
    {
        const int sampleSize = CFX_WEB_GRID_SIZE * 2;
        int *raw = malloc(sizeof(int) * (size_t) sampleSize * sampleSize);
        if (raw == NULL)
            return CFX_WEB_ALLOC;
        err = cfxWebEndHeightsStrided(
            floordiv(blockX, 4) - 2, floordiv(blockZ, 4) - 2,
            sampleSize, sampleSize, 1, raw
        );
        if (err == CFX_WEB_OK)
        {
            int z, x;
            for (z = 0; z < CFX_WEB_GRID_SIZE; z++)
                for (x = 0; x < CFX_WEB_GRID_SIZE; x++)
                {
                    const int a = raw[(z*2)*sampleSize+x*2];
                    const int b = raw[(z*2)*sampleSize+x*2+1];
                    const int c = raw[(z*2+1)*sampleSize+x*2];
                    const int d = raw[(z*2+1)*sampleSize+x*2+1];
                    heightData[z*CFX_WEB_GRID_SIZE+x] =
                        a == 0 && b == 0 && c == 0 && d == 0
                            ? INT32_MIN : floordiv(a+b+c+d, 4);
                }
        }
        free(raw);
    }
    else
    {
        const int pixelsPerSample = 2;
        const int sMin = floordiv(-1, pixelsPerSample);
        const int sMax = floordiv(256, pixelsPerSample);
        const int sampleSize = sMax - sMin + 1;
        int *raw = malloc(sizeof(int) * (size_t) sampleSize * sampleSize);
        if (raw == NULL)
            return CFX_WEB_ALLOC;
        err = cfxWebEndHeightsStrided(
            floordiv(blockX, 4) + sMin * 8,
            floordiv(blockZ, 4) + sMin * 8,
            sampleSize, sampleSize, 8, raw
        );
        if (err == CFX_WEB_OK)
        {
            int pz, px;
            for (pz = -1; pz <= 256; pz++)
                for (px = -1; px <= 256; px++)
                {
                    const int sourceZ = floordiv(pz, pixelsPerSample) - sMin;
                    const int sourceX = floordiv(px, pixelsPerSample) - sMin;
                    const int value = raw[sourceZ*sampleSize+sourceX];
                    heightData[(pz+1)*CFX_WEB_GRID_SIZE+px+1] =
                        value == 0 ? INT32_MIN : value;
                }
        }
        free(raw);
    }
    if (err != CFX_WEB_OK)
        return err;

    const int scale = blockStride < 4 ? 1 : 4;
    err = cfxWebGenerateBiomesStrided(
        scale,
        floordiv(blockX - blockStride, scale),
        floordiv(blockZ - blockStride, scale),
        CFX_WEB_GRID_SIZE, CFX_WEB_GRID_SIZE,
        blockStride / scale, biomeData
    );
    if (err != CFX_WEB_OK)
        return err;
    if (lod == 4)
    {
        int *coarse = malloc(sizeof(heightData));
        if (coarse == NULL)
            return CFX_WEB_ALLOC;
        memcpy(coarse, heightData, sizeof(heightData));
        int z, x;
        for (z = 0; z < CFX_WEB_GRID_SIZE; z++)
            for (x = 0; x < CFX_WEB_GRID_SIZE; x++)
            {
                const int index = z*CFX_WEB_GRID_SIZE+x;
                if (coarse[index] != INT32_MIN || biomeData[index] == 40)
                    continue;
                int nearest = INT32_MIN;
                int nearestDistance = 3;
                int dz, dx;
                for (dz = -1; dz <= 1; dz++)
                    for (dx = -1; dx <= 1; dx++)
                    {
                        const int nx = x + dx;
                        const int nz = z + dz;
                        const int distance = dx*dx + dz*dz;
                        if (nx < 0 || nx >= CFX_WEB_GRID_SIZE
                            || nz < 0 || nz >= CFX_WEB_GRID_SIZE
                            || distance >= nearestDistance)
                            continue;
                        const int candidate = coarse[nz*CFX_WEB_GRID_SIZE+nx];
                        if (candidate != INT32_MIN)
                        {
                            nearest = candidate;
                            nearestDistance = distance;
                        }
                    }
                if (nearest != INT32_MIN)
                    heightData[index] = nearest;
            }
        free(coarse);
    }
    int i;
    for (i = 0; i < CFX_WEB_GRID_CELLS; i++)
        surfaceData[i] = heightData[i] == INT32_MIN ? CFX_WEB_SURFACE_VOID : 0;
    return CFX_WEB_OK;
}

__attribute__((visibility("default")))
int cfxWebInit(int mcVersion, int64_t seed, int dim, int flags)
{
    if (mcVersion <= MC_UNDEF || mcVersion > MC_NEWEST)
        return CFX_WEB_BAD_ARGS;
    if (dim != DIM_OVERWORLD && dim != DIM_NETHER && dim != DIM_END)
        return CFX_WEB_WRONG_DIM;
    memset(&generator, 0, sizeof(generator));
    memset(&surfaceNoise, 0, sizeof(surfaceNoise));
    setupGenerator(&generator, mcVersion, (uint32_t) flags);
    applySeed(&generator, dim, (uint64_t) seed);
    initSurfaceNoise(&surfaceNoise, dim, (uint64_t) seed, mcVersion);
    worldSeed = (uint64_t) seed;
    mc = mcVersion;
    dimension = dim;
    /* The overview biome memo keys on geometry alone; a new seed or version
     * invalidates every stored window. */
    memset(webOverviewMemoValid, 0, sizeof(webOverviewMemoValid));
    ready = 1;
    return CFX_WEB_OK;
}

__attribute__((visibility("default")))
int cfxWebGenerateTile(int blockX, int blockZ, int lod, int exact)
{
    if (!ready)
        return CFX_WEB_BAD_STATE;
    if (lod < 0 || lod > 4)
        return CFX_WEB_BAD_ARGS;
    int result;
    if (dimension == DIM_OVERWORLD)
        result = cfxWebGenerateOverworld(blockX, blockZ, lod, exact != 0);
    else if (dimension == DIM_END)
        result = exact
            ? cfxWebGenerateEnd(blockX, blockZ, lod)
            : cfxWebGenerateFlatDimension(blockX, blockZ, lod);
    else
        result = cfxWebGenerateFlatDimension(blockX, blockZ, lod);
    if (result == CFX_WEB_OK)
        cfxWebGenerateCanopy(blockX, blockZ, lod);
    return result;
}

__attribute__((visibility("default")))
int *cfxWebBiomeData(void)
{
    return biomeData;
}

__attribute__((visibility("default")))
int *cfxWebHeightData(void)
{
    return heightData;
}

__attribute__((visibility("default")))
int *cfxWebSurfaceData(void)
{
    return surfaceData;
}

__attribute__((visibility("default")))
int *cfxWebCanopyData(void)
{
    return canopyData;
}
