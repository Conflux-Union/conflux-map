package cn.net.rms.confluxmap.core.model;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Thread-safe canonical registry mapping Minecraft block sprite identifiers
 * (e.g. {@code "minecraft:block/grass_block_top"}) to compact 16-bit texture slot IDs
 * ({@code 1..MAX_SLOTS}, with {@code 0} reserved for untextured vertex-color fallback).
 *
 * <p>Kept strictly platform-isolated in {@code :common} so {@link cn.net.rms.confluxmap.core.model.ChunkShell},
 * {@link cn.net.rms.confluxmap.core.model.SurfaceShellCodec}, and
 * {@link cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher} never depend on Minecraft classes.
 * The client GPU backends resolve registered IDs against the live {@code blocks.png} atlas and
 * automatically track {@link #revision()} to update their compact GPU UV lookup table.
 */
public final class BlockTextureRegistry {
    /** Reserved slot ID indicating no block texture (render using flat vertex color). */
    public static final int UNTEXTURED = 0;
    /** Maximum number of distinct sprite slots representable in the GPU UV lookup table (1..4095). */
    public static final int MAX_SLOTS = 4095;
    /** Maximum texel capacity of the 128x64 RGBA8 UV lookup table (2 texels per slot -> 4096 slots). */
    public static final int UV_TABLE_WIDTH = 128;
    public static final int UV_TABLE_HEIGHT = 64;

    private static final Object LOCK = new Object();
    private static final Map<String, Integer> ID_BY_SPRITE = new HashMap<>(256);
    private static String[] spriteById = new String[256];
    private static int nextId = 1;
    private static volatile long revision = 1L;

    private BlockTextureRegistry() {
    }

    /**
     * Registers or looks up a canonical sprite identifier (e.g. {@code "minecraft:block/stone"}).
     * Returns {@link #UNTEXTURED} ({@code 0}) if {@code spriteId} is null/blank or if the registry
     * has reached {@link #MAX_SLOTS}.
     */
    public static int register(final String spriteId) {
        if (spriteId == null || spriteId.isEmpty()) {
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
                spriteById = Arrays.copyOf(spriteById, Math.min(MAX_SLOTS + 1, spriteById.length * 2));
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
