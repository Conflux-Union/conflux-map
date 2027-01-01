package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalIoTest {
    private static final Logger LOGGER = LogManager.getLogger(PortalIoTest.class);

    @TempDir
    Path tempDir;

    @Test
    void roundTripsMarkersPerDimension() throws IOException {
        final Path file = tempDir.resolve("portals.json");
        final Map<DimensionId, List<PortalMarker>> state = new LinkedHashMap<>();
        state.put(DimensionId.OVERWORLD, List.of(
            new PortalMarker(DimensionId.OVERWORLD, 3, -4, PortalKind.NETHER_PORTAL, 55, -60),
            new PortalMarker(DimensionId.OVERWORLD, 3, -4, PortalKind.END_PORTAL, 58, -62)
        ));
        state.put(DimensionId.END, List.of(
            new PortalMarker(DimensionId.END, 10, 10, PortalKind.END_GATEWAY, 160, 160)
        ));
        PortalIo.saveChecked(file, state);

        final Map<DimensionId, List<PortalMarker>> loaded = PortalIo.load(file, LOGGER);
        assertEquals(state, loaded);
    }

    @Test
    void missingFileLoadsEmpty() {
        assertTrue(PortalIo.load(tempDir.resolve("absent.json"), LOGGER).isEmpty());
    }

    @Test
    void corruptFileIsQuarantinedAndLoadsEmpty() throws IOException {
        final Path file = tempDir.resolve("portals.json");
        Files.writeString(file, "not json at all");
        assertTrue(PortalIo.load(file, LOGGER).isEmpty());
        assertFalse(Files.exists(file));
        assertTrue(Files.exists(tempDir.resolve("portals.json.bad")));
    }

    @Test
    void unknownKindsAndDimensionsAreDroppedSilently() throws IOException {
        final Path file = tempDir.resolve("portals.json");
        Files.writeString(file, """
            {
              "schemaVersion": 1,
              "dimensions": {
                "minecraft:overworld": [
                  {"kind": "nether_portal", "chunkX": 1, "chunkZ": 2, "x": 20, "z": 40},
                  {"kind": "end_portal_frame", "chunkX": 1, "chunkZ": 2, "x": 21, "z": 41},
                  null
                ]
              }
            }
            """);
        final Map<DimensionId, List<PortalMarker>> loaded = PortalIo.load(file, LOGGER);
        assertEquals(1, loaded.size());
        assertEquals(
            List.of(new PortalMarker(DimensionId.OVERWORLD, 1, 2, PortalKind.NETHER_PORTAL, 20, 40)),
            loaded.get(DimensionId.OVERWORLD)
        );
    }

    @Test
    void futureSchemaLoadsEmptyWithoutClobbering() throws IOException {
        final Path file = tempDir.resolve("portals.json");
        Files.writeString(file, """
            {
              "schemaVersion": 99,
              "dimensions": {"minecraft:overworld": [
                {"kind": "nether_portal", "chunkX": 1, "chunkZ": 2, "x": 20, "z": 40}
              ]}
            }
            """);
        assertTrue(PortalIo.load(file, LOGGER).isEmpty());
        assertTrue(Files.exists(file), "a future-schema file must be left untouched");
    }

    @Test
    void roundTripsBoundedMarkersWithAxisAndVerticalExtent() throws IOException {
        final Path file = tempDir.resolve("portals-bounded.json");
        final Map<DimensionId, List<PortalMarker>> state = new LinkedHashMap<>();
        state.put(DimensionId.OVERWORLD, List.of(
            new PortalMarker(
                DimensionId.OVERWORLD, 0, 0, PortalKind.NETHER_PORTAL, 14, 5,
                14, 15, -60, -58, 5, 5, PortalAxis.X
            ),
            new PortalMarker(
                DimensionId.OVERWORLD, 1, 0, PortalKind.END_PORTAL, 16, 14,
                16, 16, 32, 32, 14, 15, PortalAxis.ANY
            )
        ));
        PortalIo.saveChecked(file, state);

        final Map<DimensionId, List<PortalMarker>> loaded = PortalIo.load(file, LOGGER);
        assertEquals(state, loaded);
    }

    @Test
    void legacyV1EntriesAndInvertedBoundsFallBackSafely() throws IOException {
        final Path file = tempDir.resolve("legacy.json");
        Files.writeString(file, """
            {
              "schemaVersion": 1,
              "dimensions": {
                "minecraft:overworld": [
                  {"kind": "nether_portal", "chunkX": 0, "chunkZ": 0, "x": 15, "z": 5},
                  {
                    "kind": "end_portal",
                    "chunkX": 1,
                    "chunkZ": 0,
                    "x": 16,
                    "z": 5,
                    "minX": 20,
                    "maxX": 16,
                    "minY": 40,
                    "maxY": 30,
                    "minZ": 9,
                    "maxZ": 5,
                    "axis": "invalid"
                  }
                ]
              }
            }
            """);
        final Map<DimensionId, List<PortalMarker>> loaded = PortalIo.load(file, LOGGER);
        assertEquals(
            List.of(
                new PortalMarker(DimensionId.OVERWORLD, 0, 0, PortalKind.NETHER_PORTAL, 15, 5),
                new PortalMarker(DimensionId.OVERWORLD, 1, 0, PortalKind.END_PORTAL, 16, 5)
            ),
            loaded.get(DimensionId.OVERWORLD)
        );
        assertFalse(loaded.get(DimensionId.OVERWORLD).get(0).hasVerticalBounds());
        assertFalse(loaded.get(DimensionId.OVERWORLD).get(1).hasVerticalBounds());
    }
}
