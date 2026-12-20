package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileGridSpec;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Pins the plane dispatch contract of {@link TileUploadBus}: every callback reaches only the
 * plane whose {@code owns(key)} matches, a drain notifies every registered plane once and never
 * on an empty drain, and a per-plane discard removes only that plane's queued uploads and
 * returns the dropped keys.
 */
class TileUploadBusTest {

    private static TileKey key(final String layer, final int tileX) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, layer, 0, tileX, 0);
    }

    private static final class RecordingPlane implements TilePlane {
        private final Predicate<TileCacheKey> owns;
        private boolean wantsTiming;
        private final List<String> events = new ArrayList<>();
        private final List<TileUpdate> drained = new ArrayList<>();

        RecordingPlane(final Predicate<TileCacheKey> owns) {
            this.owns = owns;
        }

        @Override
        public boolean owns(final TileCacheKey key) {
            return owns.test(key);
        }

        @Override
        public void requestTile(final TileCacheKey key) {
            events.add("request:" + key.planeId());
        }

        @Override
        public void onTileRetained(final TileCacheKey key) {
            events.add("retained:" + key.planeId());
        }

        @Override
        public void onUploadsDrained(final List<TileUpdate> updates) {
            events.add("drained:" + updates.size());
            drained.addAll(updates);
        }

        @Override
        public void onUploadDisplaced(final TileCacheKey key) {
            events.add("displaced:" + key.planeId());
        }

        @Override
        public void onTileEvicted(final TileCacheKey key) {
            events.add("evicted:" + key.planeId());
        }

        @Override
        public void onUploadCapacityFreed() {
            events.add("capacity-freed");
        }

        @Override
        public boolean needsUploadTiming() {
            return wantsTiming;
        }

        @Override
        public void onTileUploaded(final TileCacheKey key, final long uploadNanos) {
            events.add("uploaded:" + key.planeId() + ":" + uploadNanos);
        }
    }

    private static RecordingPlane realPlane() {
        return new RecordingPlane(key -> !key.planeId().endsWith("!pred"));
    }

    private static RecordingPlane predictedPlane() {
        return new RecordingPlane(key -> key.planeId().endsWith("!pred"));
    }

    @Test
    void routesCallbacksByOwnership() {
        final TileUploadBus bus = new TileUploadBus();
        final RecordingPlane real = realPlane();
        final RecordingPlane pred = predictedPlane();
        bus.registerPlane(real);
        bus.registerPlane(pred);

        final TileKey realKey = key("surface", 1);
        final TileKey predKey = key("surface!pred", 1);
        bus.requestTile(realKey);
        bus.requestTile(predKey);
        bus.notifyTileRetained(realKey);
        bus.notifyTileRetained(predKey);
        bus.notifyTileEvicted(realKey);
        bus.notifyTileEvicted(predKey);

        assertEquals(
            List.of("request:surface", "retained:surface", "evicted:surface"),
            real.events
        );
        assertEquals(
            List.of("request:surface!pred", "retained:surface!pred", "evicted:surface!pred"),
            pred.events
        );
    }

    @Test
    void drainNotifiesEveryPlaneOnceAndSkipsEmptyDrains() {
        final TileUploadBus bus = new TileUploadBus();
        final RecordingPlane real = realPlane();
        final RecordingPlane pred = predictedPlane();
        bus.registerPlane(real);
        bus.registerPlane(pred);

        assertEquals(List.of(), bus.drainUploads(4));
        assertTrue(real.events.isEmpty());
        assertTrue(pred.events.isEmpty());

        bus.mailbox().submit(TileUpdate.fullTile(key("surface!pred", 2), new int[0]));
        bus.mailbox().submit(TileUpdate.fullTile(key("surface", 3), new int[0]));
        final List<TileUpdate> drained = bus.drainUploads(8);

        assertEquals(2, drained.size());
        assertEquals(List.of("drained:2"), real.events);
        assertEquals(List.of("drained:2"), pred.events);
        assertEquals(2, real.drained.size());
        assertEquals(2, pred.drained.size());
    }

    @Test
    void capacityDisplacementReachesTheOwningPlane() {
        final TileUploadBus bus = new TileUploadBus();
        final RecordingPlane real = realPlane();
        final RecordingPlane pred = predictedPlane();
        bus.registerPlane(real);
        bus.registerPlane(pred);

        final TileKey oldest = key("surface!pred", 0);
        bus.mailbox().submit(TileUpdate.fullTile(oldest, new int[0]));
        for (int i = 1; i <= UploadMailbox.CAPACITY; i++) {
            bus.mailbox().submit(TileUpdate.fullTile(key("surface", i), new int[0]));
        }

        assertEquals(List.of("displaced:surface!pred"), pred.events);
        assertTrue(real.events.isEmpty());
    }

    @Test
    void discardForPlaneRemovesOnlyOwnedKeysAndReturnsThem() {
        final TileUploadBus bus = new TileUploadBus();
        final RecordingPlane real = realPlane();
        bus.registerPlane(real);

        final TileKey realKey = key("surface", 1);
        final TileKey predKey = key("surface!pred", 1);
        bus.mailbox().submit(TileUpdate.fullTile(realKey, new int[0]));
        bus.mailbox().submit(TileUpdate.fullTile(predKey, new int[0]));

        final List<TileCacheKey> dropped = bus.discardForPlane(real);

        assertEquals(List.of(realKey), dropped);
        assertEquals(1, bus.mailbox().pending());
        assertEquals(List.of(predKey), bus.drainUploads(4).stream().map(TileUpdate::world2dKey).toList());
    }

    @Test
    void customGridKeyIsAcceptedByTheSharedContract() {
        final TileCacheKey oblique = new TileCacheKey() {
            @Override
            public Kind kind() {
                return Kind.OBLIQUE_25D;
            }

            @Override
            public WorldIdentity world() {
                return WorldIdentity.NONE;
            }

            @Override
            public DimensionId dimension() {
                return DimensionId.OVERWORLD;
            }

            @Override
            public String planeId() {
                return "surface|0";
            }

            @Override
            public int lod() {
                return 0;
            }

            @Override
            public int gridX() {
                return 0;
            }

            @Override
            public int gridZ() {
                return 0;
            }

            @Override
            public TileGridSpec gridSpec() {
                return TileGridSpec.OBLIQUE_25D;
            }

            @Override
            public TileCacheKey parentKey() {
                return this;
            }

            @Override
            public TileCacheKey childKey(final int quadrantX, final int quadrantZ) {
                return this;
            }
        };
        assertEquals(TileCacheKey.Kind.OBLIQUE_25D, TileCacheKey.requireSupported(oblique).kind());
        assertEquals(64, TileGridSpec.OBLIQUE_25D.spanUnits(0));
        assertEquals(4096, TileGridSpec.OBLIQUE_25D.spanUnits(6));
        assertEquals(512, TileGridSpec.WORLD_2D.spanUnits(1));
    }

    @Test
    void uploadTimingAndCapacityFreedRouteThroughTheBus() {
        final TileUploadBus bus = new TileUploadBus();
        final RecordingPlane real = realPlane();
        final RecordingPlane pred = predictedPlane();
        pred.wantsTiming = true;
        bus.registerPlane(real);
        bus.registerPlane(pred);

        assertTrue(bus.needsUploadTiming());
        bus.notifyTileUploaded(key("surface!pred", 2), 42L);
        bus.notifyUploadCapacityFreed();

        assertEquals(List.of("uploaded:surface!pred:42", "capacity-freed"), pred.events);
        assertEquals(List.of("capacity-freed"), real.events);
    }
}
