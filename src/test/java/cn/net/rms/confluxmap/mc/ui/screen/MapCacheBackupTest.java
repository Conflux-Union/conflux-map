package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.*;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MapCacheBackupTest {
    private static final String SKY = "minecraft_overworld", END = "minecraft_the_end";
    private static final String RENDER = SKY+"/relief/surface/lod2/-1_0.omt";
    private static final String CAVE = SKY+"/relief/on-roof-60/132/0_0.omt";
    private static final String SEEN = SKY+"/relief/seen.bin", PROGRESS = SKY+"/relief/surface/saved-chunks.bin";
    private static final String SETTINGS = "config/confluxmap/config.json";
    private static final String POINTS = "waypoints/"+SKY+".json";

    private static Waypoint point(String name, DimensionId dimension, Waypoint.Type type) {
        return new Waypoint(UUID.randomUUID(),name,dimension,1,2,3,0,name,true,false,type,123);
    }

    @Test void exportsInTheSameMillisecondKeepEveryArchive(@TempDir Path temp) throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05.006Z"), ZoneOffset.UTC);
        var backup = new MapCacheBackup(temp.resolve("cache"), clock);
        var catalog = backup.scan(SKY, null, new ConfluxConfig(), () -> false);
        var settings = new MapCacheBackup.Selection(Set.of(), false, false, false, false, false, false, true);
        var first = backup.write(temp, catalog, settings, () -> false, (n, t) -> {});
        byte[] original = Files.readAllBytes(first.path());
        var second = backup.write(temp, catalog, settings, () -> false, (n, t) -> {});
        var third = backup.write(temp, catalog, settings, () -> false, (n, t) -> {});
        assertEquals(3, Set.of(first.path(), second.path(), third.path()).size());
        assertArrayEquals(original, Files.readAllBytes(first.path()));
        for (var result : List.of(first, second, third)) {
            try (var zip = new ZipFile(result.path().toFile())) {
                assertNotNull(zip.getEntry("manifest.json"));
                assertNotNull(zip.getEntry(SETTINGS));
            }
        }
        try (var paths = Files.list(temp)) {
            assertTrue(paths.noneMatch(path -> path.toString().endsWith(".part")));
        }
    }

    @Test void exactSelectionAndZipContents(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("cache");
        for (String path : List.of(RENDER,CAVE,SEEN,PROGRESS, SKY+"/surface/r.0.-1.cfr",END+"/end/r.1.0.cfr",
                SKY+"/relief/surface/0_0.omt.tmp",SKY+"/relief/private.json")) {
            var file = root.resolve(path);
            Files.createDirectories(file.getParent());
            Files.write(file,new byte[10]);
        }
        var backup = new MapCacheBackup(root);
        var state = new WaypointStore.State(List.of(new WaypointSet("基地",true)),List.of(
            point("基地",DimensionId.OVERWORLD,Waypoint.Type.NORMAL),point("secret",DimensionId.END,Waypoint.Type.NORMAL),
            point("temporary",DimensionId.OVERWORLD,Waypoint.Type.TEMPORARY)));
        var config = new ConfluxConfig();
        config.hiddenSharedWaypointIds.add("private-id");
        var catalog = backup.scan(SKY,state,config,()->false)
            .withCaves(SKY,Map.of("cave-north/-32/1_-1.omt",new byte[6]));
        assertEquals(2,catalog.dimensions.size());
        var normal = new MapCacheBackup.Selection(Set.of(SKY,END),true,true,true,true,false,false,false);
        assertEquals(50,catalog.selected(normal));
        var all = new MapCacheBackup.Selection(Set.of(SKY,END),true,true,true,true,true,true,true);
        assertEquals(catalog.total(),catalog.selected(all));
        var onlyCaves = new MapCacheBackup.Selection(Set.of(SKY),true,true,false,false,true,false,false);
        var onlySeen = new MapCacheBackup.Selection(Set.of(SKY),false,false,true,true,false,false,false);
        var onlySettings = new MapCacheBackup.Selection(Set.of(),false,false,false,false,false,false,true);
        var onlyPoints = new MapCacheBackup.Selection(Set.of(SKY),false,false,false,false,false,true,false);
        assertFalse(normal.needsCaveSnapshot(SKY));
        assertTrue(onlyCaves.needsCaveSnapshot(SKY));
        assertFalse(onlyCaves.needsCaveSnapshot(END));
        assertFalse(new MapCacheBackup.Selection(Set.of(SKY),true,false,true,true,true,false,false)
            .needsCaveSnapshot(SKY));
        for (var choice : List.of(normal,all,onlyCaves,onlySeen,onlySettings,onlyPoints)) {
            var result = backup.write(temp.resolve("out"),catalog,choice,()->false,(n,t)->{});
            assertEquals(Files.size(result.path()),result.bytes());
            try (var zip = new ZipFile(result.path().toFile())) {
                var names = zip.stream().map(e->e.getName()).filter(s->!s.equals("manifest.json")).toList();
                assertEquals(catalog.selected(choice),names.stream().mapToLong(n->zip.getEntry(n).getSize()).sum());
                assertEquals(choice.render() && choice.surface(),names.contains(RENDER));
                assertEquals(choice.caves(),names.contains(CAVE));
                assertEquals(choice.caves(),names.contains(SKY+"/relief/cave-north/-32/1_-1.omt"));
                assertEquals(choice.exploration() && choice.render(),names.contains(PROGRESS));
                assertEquals(choice.settings(),names.contains(SETTINGS));
                assertEquals(choice.waypoints(),names.contains(POINTS));
                if (choice == onlySettings) {
                    var json = new String(zip.getInputStream(zip.getEntry(SETTINGS)).readAllBytes(),StandardCharsets.UTF_8);
                    assertFalse(json.contains("private-id"));
                    assertFalse(json.contains("predictionManualSeeds"));
                    assertFalse(json.contains("crossWorldSeedObservations"));
                    assertTrue(json.contains("reliefQuality"));
                }
                if (choice == onlyPoints) {
                    assertEquals(List.of(POINTS),names);
                    Path exported = temp.resolve("points.json");
                    Files.write(exported,zip.getInputStream(zip.getEntry(POINTS)).readAllBytes());
                    assertFalse(Files.readString(exported).contains("secret"));
                    var read = WaypointIo.loadState(exported,org.apache.logging.log4j.LogManager.getLogger());
                    assertEquals(1,read.waypoints().size());
                    assertEquals("基地",read.waypoints().get(0).name);
                    assertTrue(read.sets().contains(new WaypointSet("基地",true)));
                }
            }
        }
        assertThrows(CancellationException.class,()->backup.write(temp.resolve("out"),catalog,all,()->true,(n,t)->{}));
        try (var paths=Files.list(temp.resolve("out"))) {
            assertTrue(paths.noneMatch(path->path.toString().endsWith(".part")));
        }
    }

    @Test void flatCavesAreEncodedOnlyForTheSelectedViewAndDimension(@TempDir Path temp) throws Exception {
        var world = new MapWorld(new SessionGuard.Session(1L, WorldIdentity.singleplayer("test"), DimensionId.OVERWORLD));
        int n = ChunkSnapshot.COLUMNS;
        var chunk = new ChunkSnapshot(-1, 16, 1L, new short[n], new String[n], new byte[n],
            new int[n], new int[n], new int[n], new byte[n], new byte[n]);
        var layers = List.of(MapLayer.CAVE_AUTO, MapLayer.caveSlice(-32));
        for (var layer : layers) assertTrue(world.put(layer, chunk, SampleSource.REAL_LIVE));
        var root = temp.resolve("cache");
        var backup = new MapCacheBackup(root);
        var catalog = backup.scan(SKY, null, new ConfluxConfig(), () -> false)
            .withCaves(SKY, Map.of("cave-east/-32/0_0.omt", new byte[10]));
        var surface = new MapCacheBackup.Selection(Set.of(SKY), true, true, false, true, false, false, false);
        var other = new MapCacheBackup.Selection(Set.of(END), true, false, false, false, true, false, false);
        var relief = new MapCacheBackup.Selection(Set.of(SKY), false, true, false, false, true, false, false);
        var flat = new MapCacheBackup.Selection(Set.of(SKY), true, false, false, false, true, false, false);
        for (var skip : List.of(surface, other, relief)) {
            assertSame(catalog, catalog.withFlatCaves(world, skip, () -> true, (i, count) -> fail()));
        }
        assertThrows(CancellationException.class,
            () -> catalog.withFlatCaves(world, flat, () -> true, (i, count) -> fail()));
        var progress = new ArrayList<Integer>();
        var ready = catalog.withFlatCaves(world, flat, () -> false, (i, count) -> {
            assertEquals(layers.size(), count);
            progress.add(i);
        });
        assertEquals(List.of(1, 2), progress);
        assertEquals(10, ready.selected(relief));
        assertEquals(0, ready.selected(surface));
        assertEquals(0, ready.selected(other));
        assertEquals(ready.selected(flat), ready.withFlatCaves(world, flat, () -> false, (i,t) -> {}).selected(flat));
        var result = backup.write(temp.resolve("out"), ready, flat, () -> false, (i,t) -> {});
        try (var zip = new ZipFile(result.path().toFile())) {
            assertEquals(1 + layers.size(), zip.size());
            long bytes = 0;
            for (var layer : layers) {
                var entry = zip.getEntry(SKY + "/" + layer.cacheId() + "/r.-1.1.cfr");
                assertNotNull(entry);
                try (var input = zip.getInputStream(entry)) {
                    var data = RegionFileCodec.decode(input, -1, 1, layer.type().ordinal());
                    assertEquals(SampleSource.REAL_LIVE.ordinal(), data.chunkSourceOrdinal()[15]);
                }
                bytes += entry.getSize();
            }
            assertEquals(bytes, ready.selected(flat));
        }
        assertFalse(Files.exists(root));
    }

    @Test void reliefOptionsFollowSavedDataEvenWithoutARenderer(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("cache");
        Path flat = root.resolve(SKY + "/surface/r.0.0.cfr");
        Files.createDirectories(flat.getParent());
        Files.write(flat, new byte[]{1});
        var backup = new MapCacheBackup(root);
        var config = new ConfluxConfig();
        assertFalse(backup.scan(SKY, null, config, () -> false).hasRelief());
        for (var name : List.of(RENDER, CAVE, SEEN, PROGRESS)) {
            var path = root.resolve(name);
            Files.createDirectories(path.getParent());
            Files.write(path, new byte[]{2});
            var catalog = backup.scan(END, null, config, () -> false);
            assertTrue(catalog.hasRelief(), name);
            Files.delete(path);
        }
        assertFalse(backup.scan(END, null, config, () -> false).hasRelief());
    }

    @Test void surfaceAndCavesStayIndependentAcrossDimensions(@TempDir Path temp) throws Exception {
        String nether = "minecraft_the_nether";
        String flat = nether + "/nether_roof/r.0.0.cfr";
        String under = nether + "/relief/under-roof-60-fog/lod1/0_0.omt";
        String over = nether + "/relief/on-roof-60/132/0_0.omt";
        String cave = SKY + "/relief/cave-east/-16/0_0.omt";
        String slice = SKY + "/relief/surface/-8/-1_0.omt";
        String portableSky = SKY + "/relief/portable-surface-lit-north/-1_0.omt";
        String portableFloor = SKY + "/relief/portable-cave-lit-west/-16/-1_0.omt";
        var dims = Set.of(SKY, nether);
        Path root = temp.resolve("cache");
        for (var name : List.of(flat, under, over, cave, slice, portableSky, portableFloor, RENDER, SEEN, PROGRESS)) {
            Files.createDirectories(root.resolve(name).getParent());
            Files.write(root.resolve(name), new byte[10]);
        }
        var backup = new MapCacheBackup(root);
        var catalog = backup.scan(SKY, null, new ConfluxConfig(), () -> false);
        for (boolean surface : List.of(false, true)) for (boolean caves : List.of(false, true)) {
            var choice = new MapCacheBackup.Selection(dims, true, true, true, surface, caves, false, false);
            var expected = new HashSet<String>();
            if (surface) expected.addAll(List.of(flat, under, portableSky, RENDER, PROGRESS));
            if (caves) expected.addAll(List.of(over, cave, slice, portableFloor));
            if (surface || caves) expected.add(SEEN);
            assertEquals(expected.size() * 10L, catalog.selected(choice));
            var result = backup.write(temp.resolve("out"), catalog, choice, () -> false, (n,t) -> {});
            if (expected.isEmpty()) {
                assertNull(result);
                continue;
            }
            try (var zip = new ZipFile(result.path().toFile())) {
                var manifest = new Gson().fromJson(new String(
                    zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(), StandardCharsets.UTF_8), JsonObject.class);
                assertEquals(surface, manifest.get("surface").getAsBoolean());
                assertEquals(caves, manifest.get("caves").getAsBoolean());
                assertEquals(expected.size(), manifest.get("files").getAsInt());
                expected.add("manifest.json");
                assertEquals(expected, new HashSet<>(zip.stream().map(e -> e.getName()).toList()));
            }
        }
    }
}
