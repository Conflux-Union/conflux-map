package cn.net.rms.confluxmap.core.model;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe canonical registry mapping Minecraft block sprite identifiers
 * (e.g. {@code "minecraft:block/grass_block_top"}) to compact 14-bit texture slot IDs
 * ({@code 1..MAX_SLOTS}, with {@code 0} reserved for untextured vertex-color fallback).
 *
 * <p>Kept strictly platform-isolated in {@code :common} so {@link ChunkShell},
 * {@link SurfaceShellCodec}, and
 * {@link cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher} never depend on Minecraft classes.
 * The client GPU backends resolve registered IDs against the live {@code blocks.png} atlas and
 * automatically track {@link #revision()} and {@link #atlasReloadGeneration()} to update their
 * compact GPU UV lookup table.
 */
public final class BlockTextureRegistry {
    /** Reserved slot ID indicating no block texture (render using flat vertex color). */
    public static final int UNTEXTURED = 0;
    /** Maximum UTF-8 byte length accepted for a canonical sprite identifier (shared with codec). */
    public static final int MAX_SPRITE_ID_UTF8_BYTES = 512;
    /** Maximum texel width of the RGBA8 UV lookup table (2 texels per slot -> 128 slots/row). */
    public static final int UV_TABLE_WIDTH = 256;
    /** Maximum texel height of the RGBA8 UV lookup table (128 rows -> 16384 total slots). */
    public static final int UV_TABLE_HEIGHT = 128;
    /** Maximum number of distinct sprite slots representable in the GPU UV lookup table (1..16383). */
    public static final int MAX_SLOTS = (UV_TABLE_WIDTH / 2) * UV_TABLE_HEIGHT - 1;

    private static final Object LOCK = new Object();
    private static final Map<String, Integer> ID_BY_SPRITE = new HashMap<>(256);
    private static String[] spriteById = new String[256];
    private static volatile boolean[] unavailableView = new boolean[256];
    private static int nextId = 1;
    private static volatile long revision = 1L;
    private static final AtomicLong ATLAS_RELOAD_GENERATION = new AtomicLong(1L);

    private BlockTextureRegistry() {
    }

    /**
     * Registers or looks up a canonical sprite identifier (e.g. {@code "minecraft:block/stone"}).
     * Returns {@link #UNTEXTURED} ({@code 0}) if {@code spriteId} is null/blank, exceeds
     * {@link #MAX_SPRITE_ID_UTF8_BYTES} UTF-8 bytes, or if the registry has reached {@link #MAX_SLOTS}.
     */
    public static int register(final String spriteId) {
        if (spriteId == null || spriteId.isEmpty()) {
            return UNTEXTURED;
        }
        if (spriteId.length() > MAX_SPRITE_ID_UTF8_BYTES
            || spriteId.getBytes(StandardCharsets.UTF_8).length > MAX_SPRITE_ID_UTF8_BYTES) {
            return UNTEXTURED;
        }
        synchronized (LOCK) {
            final Integer existing = ID_BY_SPRITE.get(spriteId);
            if (existing != null) {
                return existing;
            }
            if (nextId > MAX_SLOTS) {
                return UNTEXTURED;
            }
            final int id = nextId++;
            if (id >= spriteById.length) {
                final int nextLen = Math.min(MAX_SLOTS + 1, spriteById.length * 2);
                spriteById = Arrays.copyOf(spriteById, nextLen);
                unavailableView = Arrays.copyOf(unavailableView, nextLen);
            }
            spriteById[id] = spriteId;
            ID_BY_SPRITE.put(spriteId, id);
            revision++;
            return id;
        }
    }

    /** Looks up the canonical sprite identifier for {@code id}, or {@code null} for {@link #UNTEXTURED}. */
    public static String spriteId(final int id) {
        if (id <= UNTEXTURED) {
            return null;
        }
        synchronized (LOCK) {
            return id < nextId ? spriteById[id] : null;
        }
    }

    /**
     * Lock-free availability check used during background chunk meshing: returns {@code false}
     * for {@link #UNTEXTURED} or for slots confirmed missing from the live client block atlas
     * (so meshes cleanly fall back to their saved {@code topArgb}/{@code sideArgb} colors).
     */
    public static boolean isSlotAvailable(final int id) {
        if (id <= UNTEXTURED) {
            return false;
        }
        final boolean[] view = unavailableView;
        return id >= view.length || !view[id];
    }

    /**
     * Atomically updates the live atlas availability mask for slots {@code 1..available.length - 1}.
     * Returns {@code true} if any previously-available slot transitioned to unavailable (or vice versa),
     * signaling that cached meshes referencing affected slots should be rebuilt.
     */
    public static boolean updateAtlasAvailability(final boolean[] available) {
        if (available == null) {
            return false;
        }
        synchronized (LOCK) {
            final int len = Math.max(unavailableView.length, available.length);
            final boolean[] prev = unavailableView;
            final boolean[] next = new boolean[len];
            boolean changed = false;
            final int limit = Math.min(available.length, nextId);
            for (int id = 1; id < limit; id++) {
                final boolean unavail = !available[id];
                next[id] = unavail;
                final boolean wasUnavail = id < prev.length && prev[id];
                if (unavail != wasUnavail) {
                    changed = true;
                }
            }
            unavailableView = next;
            return changed;
        }
    }

    /** Marks all registered slots as available (used when clearing client atlas state or in tests). */
    public static void resetAtlasAvailability() {
        synchronized (LOCK) {
            unavailableView = new boolean[spriteById.length];
        }
    }

    /** Increments the resource-pack reload generation so GPU UV tables refresh after F3+T reloads. */
    public static void notifyResourcePackReload() {
        ATLAS_RELOAD_GENERATION.incrementAndGet();
    }

    /** Monotonic counter incremented on every client resource-pack reload. */
    public static long atlasReloadGeneration() {
        return ATLAS_RELOAD_GENERATION.get();
    }

    /** Current number of registered sprite IDs (slots {@code 1..count()}). */
    public static int count() {
        synchronized (LOCK) {
            return nextId - 1;
        }
    }

    /** Monotonic revision incremented whenever a new sprite ID is registered. */
    public static long revision() {
        return revision;
    }

    /**
     * Copies all currently registered sprite IDs into a fresh array indexed by slot ID
     * ({@code result[0] == null}, {@code result[1..count]} populated).
     */
    public static String[] snapshotSprites() {
        synchronized (LOCK) {
            return Arrays.copyOf(spriteById, nextId);
        }
    }

    /** Packs a base sprite slot (low 16 bits) and optional overlay sprite slot (high 16 bits). */
    public static int packTexSlot(final int baseTexId, final int overlayTexId) {
        return (baseTexId & 0xFFFF) | ((overlayTexId & 0xFFFF) << 16);
    }

    /** Extracts the base sprite slot ID (low 16 bits). */
    public static int baseTexId(final int packedTexSlot) {
        return packedTexSlot & 0xFFFF;
    }

    /** Extracts the optional overlay sprite slot ID (high 16 bits, e.g. grass_block_side_overlay). */
    public static int overlayTexId(final int packedTexSlot) {
        return (packedTexSlot >>> 16) & 0xFFFF;
    }
}
