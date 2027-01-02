package cn.net.rms.confluxmap.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BlockTextureRegistry}: deduplication, UTF-8 length limits, 16-bit slot
 * packing, live atlas availability toggling, resource-pack reload generation, and concurrency.
 */
class BlockTextureRegistryTest {

    @AfterEach
    void restoreAtlasAvailability() {
        BlockTextureRegistry.resetAtlasAvailability();
    }

    @Test
    void registerDeduplicatesAndResolvesCanonicalSpriteIds() {
        final String spriteA = "test:block/btr_dedup_stone";
        final String spriteB = "test:block/btr_dedup_oak_planks";

        final int idA1 = BlockTextureRegistry.register(spriteA);
        final long revAfterA = BlockTextureRegistry.revision();
        assertTrue(idA1 > BlockTextureRegistry.UNTEXTURED);
        assertEquals(idA1, BlockTextureRegistry.register(spriteA));
        assertEquals(revAfterA, BlockTextureRegistry.revision(), "Duplicate register must not bump revision");

        final int idB = BlockTextureRegistry.register(spriteB);
        assertTrue(idB > BlockTextureRegistry.UNTEXTURED && idB != idA1);
        assertTrue(BlockTextureRegistry.revision() > revAfterA);

        assertEquals(spriteA, BlockTextureRegistry.spriteId(idA1));
        assertEquals(spriteB, BlockTextureRegistry.spriteId(idB));
        assertNull(BlockTextureRegistry.spriteId(BlockTextureRegistry.UNTEXTURED));
        assertNull(BlockTextureRegistry.spriteId(-5));
        assertNull(BlockTextureRegistry.spriteId(BlockTextureRegistry.count() + 100));

        final String[] snapshot = BlockTextureRegistry.snapshotSprites();
        assertNull(snapshot[0]);
        assertEquals(spriteA, snapshot[idA1]);
        assertEquals(spriteB, snapshot[idB]);
    }

    @Test
    void registerRejectsNullEmptyAndOverlongUtf8SpriteIds() {
        final long revBefore = BlockTextureRegistry.revision();
        assertEquals(BlockTextureRegistry.UNTEXTURED, BlockTextureRegistry.register(null));
        assertEquals(BlockTextureRegistry.UNTEXTURED, BlockTextureRegistry.register(""));

        final String overAscii = "test:block/" + "a".repeat(BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES);
        assertTrue(overAscii.getBytes(StandardCharsets.UTF_8).length > BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES);
        assertEquals(BlockTextureRegistry.UNTEXTURED, BlockTextureRegistry.register(overAscii));

        // 171 3-byte UTF-8 characters = 513 bytes (> 512) even though String.length() == 171.
        final String overMultiByte = "\u4E2D".repeat(171);
        assertTrue(overMultiByte.length() < BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES);
        assertTrue(overMultiByte.getBytes(StandardCharsets.UTF_8).length > BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES);
        assertEquals(BlockTextureRegistry.UNTEXTURED, BlockTextureRegistry.register(overMultiByte));
        assertEquals(revBefore, BlockTextureRegistry.revision(), "Rejected IDs must not mutate registry");

        final String prefix = "test:block/btr_exact512_";
        final String exact512 = prefix + "x".repeat(BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES - prefix.length());
        assertEquals(BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES, exact512.getBytes(StandardCharsets.UTF_8).length);
        final int exactId = BlockTextureRegistry.register(exact512);
        assertTrue(exactId > BlockTextureRegistry.UNTEXTURED);
        assertEquals(exact512, BlockTextureRegistry.spriteId(exactId));
    }

    @Test
    void packAndUnpackTexSlotPreservesBaseAndOverlayIds() {
        assertEquals(0, BlockTextureRegistry.packTexSlot(0, 0));
        assertEquals(0, BlockTextureRegistry.baseTexId(0));
        assertEquals(0, BlockTextureRegistry.overlayTexId(0));

        final int packed = BlockTextureRegistry.packTexSlot(1234, BlockTextureRegistry.MAX_SLOTS);
        assertEquals(1234, BlockTextureRegistry.baseTexId(packed));
        assertEquals(BlockTextureRegistry.MAX_SLOTS, BlockTextureRegistry.overlayTexId(packed));

        final int maxPacked = BlockTextureRegistry.packTexSlot(0xFFFF, 0xFFFF);
        assertEquals(0xFFFF, BlockTextureRegistry.baseTexId(maxPacked));
        assertEquals(0xFFFF, BlockTextureRegistry.overlayTexId(maxPacked));
    }

    @Test
    void availabilityMaskAndReloadGenerationTrackClientAtlasState() {
        final int idA = BlockTextureRegistry.register("test:block/btr_avail_a");
        final int idB = BlockTextureRegistry.register("test:block/btr_avail_b");

        assertFalse(BlockTextureRegistry.isSlotAvailable(BlockTextureRegistry.UNTEXTURED));
        assertFalse(BlockTextureRegistry.isSlotAvailable(-1));
        assertTrue(BlockTextureRegistry.isSlotAvailable(idA));
        assertTrue(BlockTextureRegistry.isSlotAvailable(idB));

        final int limit = BlockTextureRegistry.count() + 1;
        final boolean[] mask = new boolean[limit];
        for (int i = 1; i < limit; i++) {
            mask[i] = true;
        }
        mask[idB] = false;

        assertTrue(BlockTextureRegistry.updateAtlasAvailability(mask), "First transition must report changed");
        assertFalse(BlockTextureRegistry.updateAtlasAvailability(mask), "Idempotent update must report unchanged");
        assertTrue(BlockTextureRegistry.isSlotAvailable(idA));
        assertFalse(BlockTextureRegistry.isSlotAvailable(idB));

        mask[idB] = true;
        assertTrue(BlockTextureRegistry.updateAtlasAvailability(mask), "Restoring availability must report changed");
        assertTrue(BlockTextureRegistry.isSlotAvailable(idB));

        final long genBefore = BlockTextureRegistry.atlasReloadGeneration();
        BlockTextureRegistry.notifyResourcePackReload();
        assertEquals(genBefore + 1, BlockTextureRegistry.atlasReloadGeneration());
    }

    @Test
    void concurrentRegistrationIsThreadSafeAndDeterministic() throws Exception {
        final int threads = 8;
        final int spritesPerThread = 24;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Callable<int[]>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    final int[] ids = new int[spritesPerThread];
                    for (int i = 0; i < spritesPerThread; i++) {
                        ids[i] = BlockTextureRegistry.register("test:block/btr_concurrent_" + i);
                    }
                    return ids;
                });
            }
            final List<Future<int[]>> futures = pool.invokeAll(tasks);
            final int[] expected = futures.get(0).get();
            final Set<Integer> unique = new HashSet<>();
            for (final int id : expected) {
                assertTrue(id > BlockTextureRegistry.UNTEXTURED);
                assertTrue(unique.add(id), "Distinct sprite names must receive distinct slot IDs");
            }
            for (int t = 1; t < threads; t++) {
                final int[] actual = futures.get(t).get();
                for (int i = 0; i < spritesPerThread; i++) {
                    assertEquals(expected[i], actual[i], "All threads must observe identical slot ID");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
