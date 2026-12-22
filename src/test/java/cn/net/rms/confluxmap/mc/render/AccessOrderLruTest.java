package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;

/**
 * Pins the two reads of the texture LRU: the binding path ages an entry to the fresh end,
 * while a read-only query (the planner's completeness probes) resolves the entry without
 * touching the order - a probed-but-never-drawn tile must keep aging out.
 */
class AccessOrderLruTest {

    private static TileKey key(final String id) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, id, 0, 0, 0);
    }

    private static List<TileKey> order(final AccessOrderLru<TileKey, String> lru) {
        final List<TileKey> keys = new ArrayList<>();
        final var it = lru.iterator();
        while (it.hasNext()) {
            keys.add(it.next().getKey());
        }
        return keys;
    }

    @Test
    void getAgesTheEntryToTheFreshEnd() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        final TileKey b = key("b");
        lru.put(a, "a");
        lru.put(b, "b");
        assertEquals(List.of(a, b), order(lru));

        assertEquals("a", lru.get(a));

        assertEquals(List.of(b, a), order(lru));
    }

    @Test
    void putOverAnExistingKeyKeepsOneEntry() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        lru.put(a, "old");
        lru.put(a, "new");
        assertEquals(1, lru.size());
        assertEquals("new", lru.peek(a));
    }

    @Test
    void peekResolvesTheEntryWithoutMovingIt() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        final TileKey b = key("b");
        lru.put(a, "a");
        lru.put(b, "b");

        assertEquals("a", lru.peek(a));
        assertNull(lru.peek(key("missing")));

        assertEquals(List.of(a, b), order(lru));
        assertEquals("b", lru.peek(b));
    }

    @Test
    void containsKeyDoesNotMoveTheEntry() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        final TileKey b = key("b");
        lru.put(a, "a");
        lru.put(b, "b");

        assertTrue(lru.containsKey(a));
        assertFalse(lru.containsKey(key("missing")));

        assertEquals(List.of(a, b), order(lru));
    }

    @Test
    void iteratorRemoveDropsTheEntryFromBothViews() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        final TileKey b = key("b");
        lru.put(a, "a");
        lru.put(b, "b");

        final var it = lru.iterator();
        final Map.Entry<TileKey, String> oldest = it.next();
        assertEquals(a, oldest.getKey());
        it.remove();

        assertEquals(1, lru.size());
        assertEquals(List.of(b), order(lru));
        assertNull(lru.peek(a));
        assertEquals("b", lru.peek(b));
        assertFalse(lru.containsKey(a));
    }

    @Test
    void clearDropsBothViews() {
        final AccessOrderLru<TileKey, String> lru = new AccessOrderLru<>();
        final TileKey a = key("a");
        lru.put(a, "a");

        lru.clear();

        assertEquals(0, lru.size());
        assertNull(lru.peek(a));
        assertFalse(lru.containsKey(a));
        assertTrue(order(lru).isEmpty());
    }
}
