package cn.net.rms.confluxmap.api.consumer;

import cn.net.rms.confluxmap.api.ActionApi;
import cn.net.rms.confluxmap.api.ConfluxMapApi;
import cn.net.rms.confluxmap.api.ConfluxMapEvents;
import cn.net.rms.confluxmap.api.ConfluxMapPlugin;
import cn.net.rms.confluxmap.api.IconApi;
import cn.net.rms.confluxmap.api.MapDataApi;
import cn.net.rms.confluxmap.api.MarkerApi;
import cn.net.rms.confluxmap.api.OverlayApi;
import cn.net.rms.confluxmap.api.PositionApi;
import cn.net.rms.confluxmap.api.SharedWaypointApi;
import cn.net.rms.confluxmap.api.TerrainApi;
import cn.net.rms.confluxmap.api.WaypointApi;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compiles and exercises the public API from outside {@code cn.net.rms.confluxmap.api},
 * exactly the way a third-party mod would: this class deliberately imports nothing
 * outside {@code cn.net.rms.confluxmap.api}, which the compiler itself proves is both
 * sufficient to integrate and sealed against package-private internals.
 */
class PublicApiConsumerViewTest {
    @Test
    void instanceIsEmptyBeforeClientStartup() {
        assertTrue(ConfluxMapApi.instance().isEmpty());
    }

    @Test
    void pluginEntryInterfaceIsImplementable() {
        final UUID[] received = new UUID[1];
        final int[] apiVersion = new int[1];
        final ConfluxMapPlugin plugin = api -> {
            received[0] = UUID.nameUUIDFromBytes(api.version().getBytes());
            apiVersion[0] = api.apiVersion();
        };
        plugin.onConfluxMapInitialize(new StubApi());
        assertEquals(UUID.nameUUIDFromBytes("stub".getBytes()), received[0]);
        assertEquals(ConfluxMapApi.API_VERSION, apiVersion[0]);
    }

    @Test
    void waypointEditBuilderLeavesUnsetFieldsNull() {
        final WaypointApi.WaypointEdit edit = WaypointApi.WaypointEdit.builder()
            .name("Home")
            .position(1, 64, 2)
            .colorArgb(0xFF3498DB)
            .build();
        assertEquals("Home", edit.name());
        assertEquals(1, edit.x());
        assertEquals(64, edit.y());
        assertEquals(2, edit.z());
        assertEquals(0xFF3498DB, edit.colorArgb());
        assertEquals(null, edit.visible());
        assertEquals(null, edit.dimensionId());
        assertEquals(null, edit.group());
        assertEquals(null, edit.type());
    }

    @Test
    void requestPayloadsExposeNoPublicConstructors() {
        assertEquals(0, ConfluxMapEvents.WaypointListOpening.class.getConstructors().length);
        assertEquals(0, ConfluxMapEvents.TeleportLandingResolve.class.getConstructors().length);
    }

    @Test
    void snapshotPayloadsDefensivelyCopyTheirLists() {
        final List<SharedWaypointApi.ApiSharedWaypoint> mutable = new ArrayList<>();
        final ConfluxMapEvents.SharedWaypointChange change = new ConfluxMapEvents.SharedWaypointChange(
            mutable
        );
        mutable.add(new SharedWaypointApi.ApiSharedWaypoint(
            UUID.randomUUID(), "Trirrin", "base", "minecraft:overworld",
            1, 64, 2, 0xFFF1C40F, WaypointApi.WaypointType.NORMAL, "", "", 0L
        ));
        assertTrue(change.waypoints().isEmpty());

        final ConfluxMapEvents.LocationActionEvent action = new ConfluxMapEvents.LocationActionEvent(
            ConfluxMapEvents.LocationAction.TELEPORT, 1, 2, "minecraft:overworld", false
        );
        assertEquals(ConfluxMapEvents.LocationAction.TELEPORT, action.action());
        assertEquals(1, action.blockX());
        assertEquals(2, action.blockZ());
        assertFalse(action.heightKnown());
    }

    @Test
    void mapLinkExtensionRecordsDefensivelyCopyAndPreserveBackwardsCompat() {
        final MarkerApi.ApiMarker legacyMarker = new MarkerApi.ApiMarker(
            "m1", "minecraft:overworld", 1, 64, 2, "Label", 0xFF112233,
            "minecraft:apple", true, true, 0
        );
        assertEquals(null, legacyMarker.iconKey());

        final List<OverlayApi.Point2D> ring = new ArrayList<>(List.of(
            new OverlayApi.Point2D(0, 0),
            new OverlayApi.Point2D(10, 0),
            new OverlayApi.Point2D(10, 10)
        ));
        final OverlayApi.ApiPolygon polygon = new OverlayApi.ApiPolygon(
            "p1", "minecraft:overworld", ring, null, 0x40FF0000, 0xFFFF0000, 2f, "Zone", true, true, 0
        );
        ring.clear();
        assertEquals(3, polygon.outerRing().size());
        assertTrue(polygon.holes().isEmpty());

        final int[] colors = new int[TerrainApi.COLUMNS_PER_CHUNK];
        final short[] heights = new short[TerrainApi.COLUMNS_PER_CHUNK];
        colors[0] = 0xFF123456;
        heights[0] = 70;
        final TerrainApi.ExternalTerrainChunk chunk = new TerrainApi.ExternalTerrainChunk(
            "minecraft:overworld", null, 0, 0, colors, heights, null
        );
        colors[0] = 0;
        heights[0] = 0;
        assertEquals(0xFF123456, chunk.colorArgb()[0]);
        assertEquals(70, chunk.surfaceY()[0]);
    }

    /** A plugin-side implementation of the facade, to keep the api types honest. */
    private static final class StubApi implements ConfluxMapApi {
        @Override
        public String version() {
            return "stub";
        }

        @Override
        public ConfluxMapEvents events() {
            return null;
        }

        @Override
        public WaypointApi waypoints() {
            return null;
        }

        @Override
        public SharedWaypointApi sharedWaypoints() {
            return null;
        }

        @Override
        public MapDataApi mapData() {
            return null;
        }

        @Override
        public MarkerApi markers() {
            return null;
        }

        @Override
        public IconApi icons() {
            return null;
        }

        @Override
        public PositionApi positions() {
            return null;
        }

        @Override
        public OverlayApi overlays() {
            return null;
        }

        @Override
        public TerrainApi terrain() {
            return null;
        }

        @Override
        public ActionApi actions() {
            return null;
        }
    }
}
