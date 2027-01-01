package cn.net.rms.confluxmap.mc.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.annotation.Annotation;
import cn.net.rms.confluxmap.core.annotation.AnnotationIo;
import cn.net.rms.confluxmap.core.annotation.AnnotationPersistence;
import cn.net.rms.confluxmap.core.annotation.AnnotationPoint;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.annotation.AnnotationStyle;
import cn.net.rms.confluxmap.core.annotation.LineAnnotationGeometry;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldObservation;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileIo;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileRegistry;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileResolver;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldResolution;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasRegistry;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasResolver;
import cn.net.rms.confluxmap.core.multiworld.SpawnPos;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.navigation.TravelNetwork;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.portal.PortalIo;
import cn.net.rms.confluxmap.core.portal.PortalKind;
import cn.net.rms.confluxmap.core.portal.PortalMarker;
import cn.net.rms.confluxmap.core.store.ClientStoreRoots;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointIo;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointCollection;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointLibraryService;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointMetadata;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientMultiworldServiceTest {
    private static final String ADDRESS = "proxy.example.net:25565";
    private static final Logger LOGGER = LogManager.getLogger("ClientMultiworldServiceTest");

    @TempDir
    Path tempDir;

    @Test
    void differentSeedProxyJoinStillSelectsASeparateProfile() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));

        service.onGameJoin(11L);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();
        service.onGameJoin(22L);
        final WorldIdentity second = service.resolve(ADDRESS).orElseThrow();

        assertNotEquals(first.worldId(), second.worldId());
    }

    @Test
    void differentRespawnSeedCompletesARepeatedSeedProxyTransition() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        service.onGameJoin(11L);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onGameJoin(11L);
        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        service.onRespawn(22L);
        final WorldIdentity second = service.resolve(ADDRESS).orElseThrow();

        assertNotEquals(first.worldId(), second.worldId());
    }

    @Test
    void resolvedVisitDoesNotRotateWhenLateSignalsFavorAnotherProfile() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(registry, ids());
        final ClientMultiworldService service = service(resolver);
        service.onGameJoin(11L);
        final WorldIdentity locked = service.resolve(ADDRESS).orElseThrow();
        final String serverId = locked.serverId();
        final ClientWorldProfile competing = resolver.resolve(
            serverId, observation(22L, Map.of("brand", "other"))
        ).profile();
        final Map<String, String> lateSignals = Map.of(
            "brand", "target", "commands", "target", "dimension", "target"
        );
        resolver.select(serverId, competing.id(), observation(11L, lateSignals));

        service.onRespawn(11L);
        service.observeSignals(lateSignals);

        assertEquals(locked, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void emptySeedInitialJoinResolvesAndSameWorldRespawnKeepsProfileLock() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        service.onGameJoin(OptionalLong.empty());
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        service.observeSignals(Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "the_nether"
        ));

        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void emptySeedProxyJoinStaysAmbiguousInsteadOfReusingTheDepartedWorld() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final Map<String, String> signals = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld", "biomes", "b"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(signals);
        service.resolve(ADDRESS).orElseThrow();

        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(signals);

        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        assertTrue(service.resolve(ADDRESS).isEmpty());
    }

    @Test
    void emptySeedRespawnKeepsProfileForSameWorldAndDimensionChange() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final SpawnPos overworldSpawn = new SpawnPos(8, 64, 8);
        final SpawnPos netherSpawn = new SpawnPos(0, 80, 0);
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "c", "biomes", "overworld-biomes"
        );
        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, overworldSpawn);
        service.observeSignals(overworld);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty(), DimensionId.OVERWORLD, overworldSpawn);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());

        service.onRespawn(OptionalLong.empty(), DimensionId.NETHER, netherSpawn);
        service.observeSignals(Map.of(
            "brand", "vanilla", "commands", "c", "biomes", "nether-biomes"
        ));
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void emptySeedRespawnTreatsCommandChangesAsSameWorld() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "commands-a", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "overworld-biomes"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(overworld);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        service.observeSignals(Map.of(
            "brand", "vanilla", "commands", "commands-b", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "overworld-biomes"
        ));

        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void sameDimensionSpawnChangeUnlocksAndIsolatesNewSubworld() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final SpawnPos lobbySpawn = new SpawnPos(0, 64, 0);
        final SpawnPos survivalSpawn = new SpawnPos(500, 70, -300);
        final Map<String, String> signals = Map.of(
            "brand", "vanilla", "commands", "c", "biomes", "same-biomes"
        );
        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, lobbySpawn);
        service.observeSignals(signals);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty(), DimensionId.OVERWORLD, survivalSpawn);
        service.observeSignals(signals);
        final WorldIdentity second = service.resolve(ADDRESS).orElseThrow();

        assertNotEquals(first.worldId(), second.worldId());
    }

    @Test
    void crossDimensionRespawnWithoutTargetRecordStaysInCurrentSubworld() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos spawn = new SpawnPos(4, 64, 4);
        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, spawn);
        service.observeSignals(Map.of("brand", "vanilla", "commands", "c", "biomes", "a"));
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty(), DimensionId.NETHER, spawn);
        service.observeSignals(Map.of("brand", "paper", "commands", "other", "biomes", "b"));

        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
        assertEquals(1, registry.profiles(first.serverId()).size());
    }

    @Test
    void profileLockDoesNotLeakAcrossServerAddresses() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        service.onGameJoin(11L);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        final WorldIdentity second = service.resolve("other.example.net:25565").orElseThrow();

        assertNotEquals(first.serverId(), second.serverId());
    }

    @Test
    void activeCompanionDoesNotExposeStaleClientAmbiguity() {
        final CompanionSession companion = new CompanionSession();
        final ClientMultiworldService service = service(
            new ClientWorldProfileResolver(new ClientWorldProfileRegistry(), ids()),
            companion
        );
        service.onGameJoin(11L);
        service.resolve(ADDRESS).orElseThrow();
        service.onGameJoin(11L);
        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        assertTrue(service.shouldExposeAmbiguity());

        companion.onHelloSent();
        companion.onPolicy(new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, true, false, false, false, false, false, false),
            "11111111-2222-3333-4444-555555555555",
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 4),
            List.of()
        ));
        service.onRespawn(11L);

        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        assertFalse(service.shouldExposeAmbiguity());
    }

    @Test
    void activeCompanionDoesNotCreateClientProfilesWhenSignalsChange() {
        final CompanionSession companion = new CompanionSession();
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(
            new ClientWorldProfileResolver(registry, ids()), companion
        );

        // Signals settle while the address namespace is still unprimed, like the first
        // second after join; the session tracker never runs the profile machine.
        service.onGameJoin(11L);
        service.observeSignals(Map.of("dimension", "overworld", "brand", "vanilla"));

        companion.onHelloSent();
        companion.onPolicy(policy("11111111-2222-3333-4444-555555555555"));
        service.observeAddress(ADDRESS);

        // A nether portal is a same-seed respawn: signals reset, then re-collect with a
        // different dimension hash.
        service.onRespawn(11L);
        service.observeSignals(Map.of("dimension", "the_nether", "brand", "vanilla"));

        assertTrue(service.profiles().isEmpty());
    }

    @Test
    void resolveWhileCompanionActiveReturnsNoClientIdentity() {
        final CompanionSession companion = new CompanionSession();
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(
            new ClientWorldProfileResolver(registry, ids()), companion
        );

        companion.onHelloSent();
        companion.onPolicy(policy("11111111-2222-3333-4444-555555555555"));
        service.onGameJoin(11L);

        assertTrue(service.resolve(ADDRESS).isEmpty());
        assertTrue(service.profiles().isEmpty());
    }

    @Test
    void companionWorldsAlwaysIncludeTheWorldTheCompanionIsServing() {
        final CompanionSession companion = new CompanionSession();
        final ClientMultiworldService service = service(
            new ClientWorldProfileResolver(new ClientWorldProfileRegistry(), ids()),
            companion
        );
        service.onGameJoin(11L);
        service.observeAddress(ADDRESS);
        assertEquals(List.of(), service.companionWorlds());

        companion.onHelloSent();
        companion.onPolicy(policy("11111111-2222-3333-4444-555555555555"));

        final List<ClientMultiworldService.CompanionWorldView> worlds = service.companionWorlds();
        assertEquals(1, worlds.size());
        assertEquals("11111111-2222-3333-4444-555555555555", worlds.get(0).worldId());
        assertTrue(worlds.get(0).current());
        assertTrue(worlds.get(0).name().isEmpty());
    }

    @Test
    void visitedCompanionWorldsAreListedInFirstSeenOrderAndCanBeRenamed() {
        final String host = "proxy.example.net";
        final String firstWorld = "11111111-2222-3333-4444-555555555555";
        final String secondWorld = "99999999-8888-7777-6666-555555555555";
        final ServerAliasResolver aliases = new ServerAliasResolver(
            new ServerAliasRegistry(), id -> false, () -> { }
        );
        final CompanionSession companion = new CompanionSession();
        final ClientMultiworldService service = service(
            new ClientWorldProfileResolver(new ClientWorldProfileRegistry(), ids()),
            companion,
            aliases
        );

        companion.onHelloSent();
        companion.onPolicy(policy(firstWorld));
        aliases.resolve(host, null, firstWorld);
        service.onGameJoin(11L);
        service.observeAddress(host);

        companion.onPolicy(policy(secondWorld));
        aliases.resolve(host, null, secondWorld);

        final List<ClientMultiworldService.CompanionWorldView> worlds = service.companionWorlds();
        assertEquals(2, worlds.size());
        assertEquals(firstWorld, worlds.get(0).worldId());
        assertFalse(worlds.get(0).current());
        assertEquals(1, worlds.get(0).ordinal());
        assertEquals(secondWorld, worlds.get(1).worldId());
        assertTrue(worlds.get(1).current());
        assertEquals(2, worlds.get(1).ordinal());

        service.renameCompanionWorld(firstWorld, "survival");
        assertEquals(Optional.of("survival"), service.companionWorlds().get(0).name());
    }

    @Test
    void deletingActiveProfileRemovesRecordAndAllWorldData() throws Exception {
        final Path registryFile = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileResolver resolver = persistingResolver(registryFile);
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        service.onGameJoin(11L);
        final WorldIdentity identity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile profile = service.currentProfile().orElseThrow();
        populateWorldData(roots, identity);

        assertTrue(service.deleteProfile(profile.id(), true));

        assertTrue(service.currentProfile().isEmpty());
        assertTrue(resolver.profiles(identity.serverId()).isEmpty());
        assertTrue(allStorePathsMissing(roots, identity));
        assertTrue(new ClientWorldProfileIo(registryFile, LOGGER)
            .load().profiles(identity.serverId()).isEmpty());
    }

    @Test
    void deletingInactiveProfileKeepsSiblingAndLeavesNoBrowseGhost() throws Exception {
        final Path registryFile = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileResolver resolver = persistingResolver(registryFile);
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        service.onGameJoin(11L);
        final WorldIdentity activeIdentity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile activeProfile = service.currentProfile().orElseThrow();
        final String serverId = activeIdentity.serverId();
        final ClientWorldProfile other = resolver.resolve(
            serverId, new ClientWorldObservation(OptionalLong.of(22L), Map.of("brand", "other"))
        ).profile();
        final WorldIdentity otherIdentity = WorldIdentity.multiplayer(ADDRESS, other.storageId());
        Files.createDirectories(roots.cacheRoot().resolve(activeIdentity.serverId())
            .resolve(activeIdentity.worldId()).resolve("minecraft_overworld").resolve("surface"));
        Files.createDirectories(roots.cacheRoot().resolve(otherIdentity.serverId())
            .resolve(otherIdentity.worldId()).resolve("minecraft_overworld").resolve("surface"));
        final Path otherWaypoints = WorldStorageMigration.file(
            roots.waypointRoot(), otherIdentity, ".json", LOGGER
        );
        Files.createDirectories(otherWaypoints.getParent());
        Files.writeString(otherWaypoints, "{}");

        assertTrue(service.deleteProfile(other.id(), true));

        assertEquals(activeProfile.id(), service.currentProfile().orElseThrow().id());
        assertEquals(
            List.of(activeProfile.id()),
            resolver.profiles(serverId).stream().map(ClientWorldProfile::id).toList()
        );
        assertTrue(Files.exists(roots.cacheRoot().resolve(activeIdentity.serverId())
            .resolve(activeIdentity.worldId()).resolve("minecraft_overworld")));
        assertFalse(Files.exists(roots.cacheRoot().resolve(otherIdentity.serverId())
            .resolve(otherIdentity.worldId())));
        assertFalse(Files.exists(otherWaypoints));
        final List<WorldIdentity> browsable = FullscreenMapBrowseService.worlds(
            roots.cacheRoot(),
            new SessionGuard.Session(1L, activeIdentity, DimensionId.OVERWORLD),
            List.of()
        );
        assertTrue(browsable.contains(activeIdentity));
        assertFalse(browsable.contains(otherIdentity));
        assertEquals(1, new ClientWorldProfileIo(registryFile, LOGGER)
            .load().profiles(serverId).size());
    }

    @Test
    void mergeProfilesMergesDataAndDeletesSourceProfile() throws Exception {
        final Path registryFile = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileResolver resolver = persistingResolver(registryFile);
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        service.onGameJoin(11L);
        final WorldIdentity sourceIdentity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile source = service.currentProfile().orElseThrow();
        final String serverId = sourceIdentity.serverId();
        final ClientWorldProfile target = resolver.resolve(
            serverId, new ClientWorldObservation(OptionalLong.of(22L), Map.of("brand", "target"))
        ).profile();
        final WorldIdentity targetIdentity = WorldIdentity.multiplayer(ADDRESS, target.storageId());
        Files.createDirectories(roots.cacheRoot().resolve(sourceIdentity.serverId())
            .resolve(sourceIdentity.worldId()).resolve("minecraft_overworld").resolve("surface"));
        Files.createDirectories(roots.cacheRoot().resolve(targetIdentity.serverId())
            .resolve(targetIdentity.worldId()).resolve("minecraft_overworld").resolve("surface"));

        final Waypoint sourcePoint = Waypoint.create(
            "Source point", DimensionId.OVERWORLD, 1, 64, 2, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
        );
        final Waypoint targetPoint = Waypoint.create(
            "Target point", DimensionId.OVERWORLD, 3, 64, 4, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
        );
        final Path sourceWaypoints = WorldStorageMigration.file(
            roots.waypointRoot(), sourceIdentity, ".json", LOGGER
        );
        final Path targetWaypoints = WorldStorageMigration.file(
            roots.waypointRoot(), targetIdentity, ".json", LOGGER
        );
        assertTrue(WaypointIo.save(sourceWaypoints, List.of(sourcePoint), LOGGER));
        assertTrue(WaypointIo.save(targetWaypoints, List.of(targetPoint), LOGGER));

        final Annotation sourceAnnotation = new Annotation(
            UUID.randomUUID(), DimensionId.OVERWORLD,
            new LineAnnotationGeometry(new AnnotationPoint(0, 0), new AnnotationPoint(2, 2)),
            new AnnotationStyle(0xFFFFFFFF), "source", AnnotationPersistence.PERSISTENT, 1L
        );
        final Annotation targetAnnotation = new Annotation(
            UUID.randomUUID(), DimensionId.OVERWORLD,
            new LineAnnotationGeometry(new AnnotationPoint(5, 5), new AnnotationPoint(7, 7)),
            new AnnotationStyle(0xFFFFFFFF), "target", AnnotationPersistence.PERSISTENT, 2L
        );
        final Path sourceAnnotations = WorldStorageMigration.file(
            roots.annotationRoot(), sourceIdentity, ".json", LOGGER
        );
        final Path targetAnnotations = WorldStorageMigration.file(
            roots.annotationRoot(), targetIdentity, ".json", LOGGER
        );
        assertTrue(AnnotationIo.save(
            sourceAnnotations, new AnnotationStore.State(List.of(sourceAnnotation)), LOGGER
        ));
        assertTrue(AnnotationIo.save(
            targetAnnotations, new AnnotationStore.State(List.of(targetAnnotation)), LOGGER
        ));

        final ClientMultiworldService.ProfileMergeResult result =
            service.mergeProfiles(source.id(), target.id()).join();

        assertTrue(result.applied());
        assertEquals(1, result.migratedWaypoints());
        assertEquals(1, result.migratedAnnotations());
        assertTrue(resolver.profiles(serverId).stream().noneMatch(p -> p.id().equals(source.id())));
        assertEquals(target.id(), service.currentProfile().orElseThrow().id());
        assertFalse(Files.exists(WorldStorageMigration.directory(
            roots.cacheRoot(), sourceIdentity, LOGGER
        )));
        assertFalse(Files.exists(sourceWaypoints));
        assertFalse(Files.exists(sourceAnnotations));
        final List<Waypoint> mergedWaypoints = WaypointIo.load(targetWaypoints, LOGGER);
        assertTrue(mergedWaypoints.stream().anyMatch(w -> w.name.equals("Source point")));
        assertTrue(mergedWaypoints.stream().anyMatch(w -> w.name.equals("Target point")));
        assertEquals(2, AnnotationIo.load(targetAnnotations, LOGGER).annotations().size());
        assertTrue(new ClientWorldProfileIo(registryFile, LOGGER)
            .load().profiles(serverId).stream().noneMatch(p -> p.id().equals(source.id())));
    }

    @Test
    void clearDimensionRemovesOnlySelectedDimensionCacheForProfile() throws Exception {
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        );
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        service.onGameJoin(11L);
        final WorldIdentity identity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile profile = service.currentProfile().orElseThrow();
        final Path worldCache = tempDir.resolve("cache")
            .resolve(identity.serverId()).resolve(identity.worldId());
        Files.createDirectories(worldCache.resolve("minecraft_overworld"));
        assertEquals(
            List.of(DimensionId.OVERWORLD),
            service.cachedDimensions(
                profile.id(), List.of(DimensionId.OVERWORLD, DimensionId.NETHER, DimensionId.END)
            )
        );
        Files.createDirectories(worldCache.resolve("minecraft_the_nether"));

        assertTrue(service.clearDimension(profile.id(), DimensionId.NETHER));

        assertFalse(Files.exists(worldCache.resolve("minecraft_the_nether")));
        assertTrue(Files.exists(worldCache.resolve("minecraft_overworld")));
    }

    @Test
    void cleanupActionsHoldMigrationGateUntilQueuedIoFinishes() throws Exception {
        final java.util.List<Runnable> queued = new java.util.ArrayList<>();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        );
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), queued::add
        );
        service.onGameJoin(11L);
        final WorldIdentity identity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile profile = service.currentProfile().orElseThrow();
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        final Path worldCache = roots.cacheRoot().resolve(identity.serverId()).resolve(identity.worldId());
        Files.createDirectories(worldCache.resolve("minecraft_overworld"));
        Files.createDirectories(worldCache.resolve("minecraft_the_nether"));

        assertTrue(service.clearDimension(profile.id(), DimensionId.NETHER));
        assertTrue(service.migrationInProgress(), "cleanup must gate the session tracker");
        assertTrue(Files.exists(worldCache.resolve("minecraft_the_nether")));
        queued.remove(0).run();
        assertFalse(service.migrationInProgress());
        assertFalse(Files.exists(worldCache.resolve("minecraft_the_nether")));

        assertTrue(service.deleteProfile(profile.id(), true));
        assertTrue(service.migrationInProgress());
        assertTrue(Files.exists(worldCache.resolve("minecraft_overworld")));
        queued.remove(0).run();
        assertFalse(service.migrationInProgress());
        assertFalse(Files.exists(worldCache.resolve("minecraft_overworld")));
    }

    private static ClientWorldProfileResolver persistingResolver(final Path registryFile) {
        final ClientWorldProfileIo io = new ClientWorldProfileIo(registryFile, LOGGER);
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        return new ClientWorldProfileResolver(registry, ids(), () -> io.save(registry));
    }

    private static void populateWorldData(final ClientStoreRoots roots, final WorldIdentity world)
        throws Exception {
        for (final NamespaceAdoption.Store store : roots.adoptableStores()) {
            final Path serverDir = store.root().resolve(world.serverId());
            final Path target = serverDir.resolve(world.worldId() + store.suffix());
            if (store.suffix().isEmpty()) {
                Files.createDirectories(target.resolve("minecraft_overworld").resolve("surface"));
                Files.writeString(
                    target.resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr"),
                    "data"
                );
            } else {
                Files.createDirectories(serverDir);
                Files.writeString(target, "{}");
            }
        }
    }

    private static boolean allStorePathsMissing(
        final ClientStoreRoots roots,
        final WorldIdentity world
    ) {
        for (final NamespaceAdoption.Store store : roots.adoptableStores()) {
            final Path target = store.root().resolve(world.serverId())
                .resolve(world.worldId() + store.suffix());
            if (Files.exists(target)) {
                return false;
            }
        }
        return true;
    }

    private ClientMultiworldService service(final ClientWorldProfileResolver resolver) {
        return service(resolver, new CompanionSession());
    }

    private ClientMultiworldService service(
        final ClientWorldProfileResolver resolver,
        final CompanionSession companion
    ) {
        return new ClientMultiworldService(
            null, companion, resolver, tempDir.resolve("cache"), Runnable::run
        );
    }

    private ClientMultiworldService service(
        final ClientWorldProfileResolver resolver,
        final CompanionSession companion,
        final ServerAliasResolver aliases
    ) {
        return new ClientMultiworldService(
            null, companion, resolver, tempDir.resolve("cache"), Runnable::run, aliases
        );
    }

    private static HelloPolicyS2C policy(final String worldId) {
        return new HelloPolicyS2C(
            new HelloPolicyS2C.Flags(false, true, false, false, false, false, false, false),
            worldId,
            "1.17.1",
            new HelloPolicyS2C.Budgets(65_536, 8, 300, 4),
            List.of()
        );
    }

    private static ClientWorldObservation observation(final long seed, final Map<String, String> signals) {
        return new ClientWorldObservation(OptionalLong.of(seed), signals);
    }

    private static java.util.function.Supplier<UUID> ids() {
        final AtomicLong value = new AtomicLong(1L);
        return () -> new UUID(0L, value.getAndIncrement());
    }

    @Test
    void repeatedResolveDoesNotBypassPendingVelocityAndSelectionKeepsCustomDisplayName() throws Exception {
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        );
        final String serverId = WorldIdentity.multiplayer(ADDRESS).serverId();
        final ClientWorldProfile first = resolver.createAndSelect(
            serverId, "My Custom Base",
            new ClientWorldObservation(OptionalLong.empty(), Map.of("brand", "a"))
        ).profile();
        resolver.createAndSelect(
            serverId, "Second Base",
            new ClientWorldObservation(OptionalLong.empty(), Map.of("brand", "b"))
        );
        final ClientMultiworldService service = service(resolver);

        service.onGameJoin(OptionalLong.empty());
        assertTrue(service.resolve(ADDRESS).isEmpty());
        armPendingVelocity(service, true);
        assertTrue(service.onVelocityServerMessage(Optional.of("survival"), false));

        assertTrue(service.resolve(ADDRESS).isEmpty(), "repeated resolve must not bypass pending Velocity ambiguity");
        assertEquals(ClientWorldResolution.State.AMBIGUOUS, service.resolveProfile(ADDRESS).state());

        service.select(first.id());
        final ClientWorldProfile selected = service.currentProfile().orElseThrow();
        assertEquals(first.id(), selected.id());
        assertEquals("My Custom Base", selected.displayName(), "selection must preserve a custom display name");
        assertEquals("survival", selected.velocityServerName().orElseThrow());
    }

    @Test
    void sameSubworldDimensionTransferWithPluginSeedStaysInOneProfile() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos overworldSpawn = new SpawnPos(0, 64, 0);
        final SpawnPos netherSpawn = new SpawnPos(32, 80, -16);
        service.onGameJoin(OptionalLong.of(11L), DimensionId.OVERWORLD, overworldSpawn);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile profile = service.currentProfile().orElseThrow();

        // Plugins often give each dimension its own seed; this must learn the nether
        // signature on the same sub-world instead of splitting into a second profile.
        service.onRespawn(OptionalLong.of(99L), DimensionId.NETHER, netherSpawn);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
        assertEquals(profile.id(), service.currentProfile().orElseThrow().id());

        service.onRespawn(OptionalLong.of(11L), DimensionId.OVERWORLD, overworldSpawn);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
        service.onRespawn(OptionalLong.of(99L), DimensionId.NETHER, netherSpawn);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
        assertEquals(1, registry.profiles(first.serverId()).size());
    }

    @Test
    void crossSubworldConflictSwitchesToOtherProfileAndKeepsSourceIntact() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        final ClientMultiworldService service = service(resolver);
        final SpawnPos overworldSpawn = new SpawnPos(0, 64, 0);
        final SpawnPos netherSpawn = new SpawnPos(32, 80, -16);
        final SpawnPos otherOverworldSpawn = new SpawnPos(1000, 64, 1000);
        service.onGameJoin(OptionalLong.of(11L), DimensionId.OVERWORLD, overworldSpawn);
        final WorldIdentity sourceWorld = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile source = service.currentProfile().orElseThrow();
        service.onRespawn(OptionalLong.of(99L), DimensionId.NETHER, netherSpawn);
        assertEquals(sourceWorld, service.resolve(ADDRESS).orElseThrow());

        final ClientWorldObservation otherObservation = new ClientWorldObservation(
            OptionalLong.of(22L), Map.of(), otherOverworldSpawn, DimensionId.OVERWORLD
        );
        final ClientWorldProfile other = resolver.resolve(sourceWorld.serverId(), otherObservation).profile();
        final WorldIdentity otherWorld = WorldIdentity.multiplayer(ADDRESS, other.storageId());

        // The initial jump's signature is learned above, so move back to the recorded nether
        // state; then teleport from A's nether to B's overworld.
        final ClientWorldObservation originalOverworld = new ClientWorldObservation(
            OptionalLong.of(11L), Map.of(), overworldSpawn, DimensionId.OVERWORLD
        );
        service.onRespawn(OptionalLong.of(22L), DimensionId.OVERWORLD, otherOverworldSpawn);
        final WorldIdentity switched = service.resolve(ADDRESS).orElseThrow();

        assertEquals(other.id(), service.currentProfile().orElseThrow().id());
        assertEquals(otherWorld, switched);
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.MATCH,
            source.matchDimension(originalOverworld),
            "switching to B must never overwrite A's overworld signature"
        );
    }

    @Test
    void seedlessSpawnPosSeparatesLobbyAndSurvivalStably() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos lobbySpawn = new SpawnPos(12, 64, 80);
        final SpawnPos survivalSpawn = new SpawnPos(2048, 70, -1536);
        final Map<String, String> sameSignals = Map.of(
            "brand", "vanilla", "commands", "same", "biomes", "same"
        );

        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, lobbySpawn);
        service.observeSignals(sameSignals);
        final WorldIdentity lobby = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile lobbyProfile = service.currentProfile().orElseThrow();

        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, survivalSpawn);
        service.observeSignals(sameSignals);
        final WorldIdentity survival = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile survivalProfile = service.currentProfile().orElseThrow();

        assertNotEquals(lobby.worldId(), survival.worldId());
        assertNotEquals(lobbyProfile.id(), survivalProfile.id());

        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, lobbySpawn);
        service.observeSignals(sameSignals);
        assertEquals(lobby, service.resolve(ADDRESS).orElseThrow());
        assertEquals(lobbyProfile.id(), service.currentProfile().orElseThrow().id());

        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, survivalSpawn);
        service.observeSignals(sameSignals);
        assertEquals(survival, service.resolve(ADDRESS).orElseThrow());
        assertEquals(survivalProfile.id(), service.currentProfile().orElseThrow().id());
    }

    @Test
    void gameJoinUnlocksAndReevaluatesSameSeedWithDifferentSpawn() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), UUID::randomUUID
        ));
        final SpawnPos firstSpawn = new SpawnPos(0, 64, 0);
        final SpawnPos secondSpawn = new SpawnPos(200, 64, 200);

        service.onGameJoin(OptionalLong.of(11L), DimensionId.OVERWORLD, firstSpawn);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();
        service.onGameJoin(OptionalLong.of(11L), DimensionId.OVERWORLD, secondSpawn);
        final WorldIdentity second = service.resolve(ADDRESS).orElseThrow();

        assertNotEquals(first.worldId(), second.worldId());
        service.onGameJoin(OptionalLong.of(11L), DimensionId.OVERWORLD, firstSpawn);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void ignoreCurrentSessionStopsPersistenceUntilJoinOrSameDimensionJump() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos spawnA = new SpawnPos(0, 64, 0);
        final SpawnPos spawnB = new SpawnPos(300, 66, -200);
        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, spawnA);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();
        final String serverId = first.serverId();

        service.ignoreCurrentSession();
        assertTrue(service.currentSessionIgnored());
        assertTrue(service.resolve(ADDRESS).isEmpty());
        assertFalse(service.needsSelection());
        assertEquals(1, registry.profiles(serverId).size());

        service.observeSignals(Map.of("brand", "other", "commands", "other", "biomes", "other"));
        assertTrue(service.resolve(ADDRESS).isEmpty());
        assertEquals(1, registry.profiles(serverId).size());

        // A same-dimension spawn feature jump resumes detection and creates the new sub-world.
        service.onRespawn(OptionalLong.empty(), DimensionId.OVERWORLD, spawnB);
        assertFalse(service.currentSessionIgnored());
        final WorldIdentity second = service.resolve(ADDRESS).orElseThrow();
        assertNotEquals(first.worldId(), second.worldId());

        service.ignoreCurrentSession();
        service.onGameJoin(OptionalLong.empty(), DimensionId.OVERWORLD, spawnA);
        assertFalse(service.currentSessionIgnored());
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void mergeProfilesPreservesWaypointLibraryPortalsAndTravelData() throws Exception {
        final Path registryFile = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileResolver resolver = persistingResolver(registryFile);
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        service.onGameJoin(11L);
        final WorldIdentity sourceIdentity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile source = service.currentProfile().orElseThrow();
        final ClientWorldProfile target = resolver.resolve(
            sourceIdentity.serverId(),
            new ClientWorldObservation(OptionalLong.of(22L), Map.of("brand", "target"))
        ).profile();
        final WorldIdentity targetIdentity = WorldIdentity.multiplayer(ADDRESS, target.storageId());

        final Waypoint sourceWp = Waypoint.create(
            "Base", DimensionId.OVERWORLD, 10, 64, 20, 0xFF00AAFF, "", Waypoint.Type.NORMAL
        );
        WaypointIo.save(
            WorldStorageMigration.file(roots.waypointRoot(), sourceIdentity, ".json", LOGGER),
            List.of(sourceWp), LOGGER
        );

        final WaypointCollection collection = new WaypointCollection(
            UUID.randomUUID(), "Bases", 0xFF33AA55, "star"
        );
        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointLibraryService writer = new WaypointLibraryService(
                roots.waypointLibraryRoot(), executors, LOGGER
            );
            writer.onSessionChanged(new SessionGuard.Session(1L, sourceIdentity, DimensionId.OVERWORLD));
            writer.library().putCollection(collection);
            writer.library().put(
                sourceWp.id,
                new WaypointMetadata("Private note", java.util.Set.of("home"), true, java.util.Set.of(collection.id()))
            );
            writer.save();
            writer.flush();

            final PortalMarker sourcePortal = new PortalMarker(
                DimensionId.OVERWORLD, 2, 3, PortalKind.NETHER_PORTAL, 35, 50
            );
            PortalIo.save(
                WorldStorageMigration.file(roots.portalRoot(), sourceIdentity, ".json", LOGGER),
                Map.of(DimensionId.OVERWORLD, List.of(sourcePortal)), LOGGER
            );

            final TravelStore travelWriter = new TravelStore(roots.travelRoot(), Runnable::run, LOGGER);
            travelWriter.onSessionChanged(new SessionGuard.Session(1L, sourceIdentity, DimensionId.OVERWORLD));
            final UUID nodeAId = UUID.randomUUID();
            final UUID nodeBId = UUID.randomUUID();
            final TravelNode nodeA = new TravelNode(
                nodeAId, "Overworld Gate", TravelNode.Kind.PORTAL, DimensionId.OVERWORLD, 80, 64, 80
            );
            final TravelNode nodeB = new TravelNode(
                nodeBId, "Nether Gate", TravelNode.Kind.PORTAL, DimensionId.NETHER, 10, 64, 10
            );
            assertTrue(travelWriter.update(
                sourceIdentity,
                travelWriter.network(),
                TravelNetwork.EMPTY.save(nodeA, null).save(nodeB, nodeAId)
            ));

            final ClientMultiworldService.ProfileMergeResult result = service.mergeProfiles(
                source.id(), target.id()
            ).join();
            assertEquals(ClientMultiworldService.ProfileMergeStatus.APPLIED, result.status());

            // Verify waypoint library metadata & collection survived on target and source was cleaned.
            final WaypointLibraryService reader = new WaypointLibraryService(
                roots.waypointLibraryRoot(), executors, LOGGER
            );
            reader.onSessionChanged(new SessionGuard.Session(2L, targetIdentity, DimensionId.OVERWORLD));
            final WaypointMetadata reloadedMeta = reader.library().get(sourceWp.id);
            assertEquals("Private note", reloadedMeta.note());
            assertTrue(reloadedMeta.tags().contains("home"));
            assertTrue(reloadedMeta.starred());
            assertEquals(java.util.Set.of(collection.id()), reloadedMeta.collections());
            assertEquals(1, reader.library().collections().size());
            assertFalse(Files.exists(
                WorldStorageMigration.file(roots.waypointLibraryRoot(), sourceIdentity, ".json", LOGGER)
            ));

            // Verify portals survived on target.
            final Map<DimensionId, List<PortalMarker>> reloadedPortals = PortalIo.load(
                WorldStorageMigration.file(roots.portalRoot(), targetIdentity, ".json", LOGGER), LOGGER
            );
            assertEquals(List.of(sourcePortal), reloadedPortals.get(DimensionId.OVERWORLD));

            // Verify travel nodes & pairing survived on target.
            final TravelStore travelReader = new TravelStore(roots.travelRoot(), Runnable::run, LOGGER);
            travelReader.onSessionChanged(new SessionGuard.Session(2L, targetIdentity, DimensionId.OVERWORLD));
            assertEquals(nodeA, travelReader.network().nodes().get(nodeAId));
            assertEquals(nodeB, travelReader.network().partner(nodeAId));
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void mergeProfilesAbortsAndPreservesSourceWhenWaypointLibraryIsUnreadable() throws Exception {
        final Path registryFile = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileResolver resolver = persistingResolver(registryFile);
        final ClientMultiworldService service = new ClientMultiworldService(
            null, new CompanionSession(), resolver, tempDir.resolve("cache"), Runnable::run
        );
        final ClientStoreRoots roots = ClientStoreRoots.under(tempDir, tempDir.resolve("cache"));
        service.onGameJoin(11L);
        final WorldIdentity sourceIdentity = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile source = service.currentProfile().orElseThrow();
        final ClientWorldProfile target = resolver.resolve(
            sourceIdentity.serverId(),
            new ClientWorldObservation(OptionalLong.of(22L), Map.of("brand", "target"))
        ).profile();

        final Path sourceLibrary = WorldStorageMigration.file(
            roots.waypointLibraryRoot(), sourceIdentity, ".json", LOGGER
        );
        Files.createDirectories(sourceLibrary.getParent());
        Files.writeString(sourceLibrary, "{\"schemaVersion\": 99, \"waypoints\": {}, \"collections\": []}");

        final ClientMultiworldService.ProfileMergeResult result = service.mergeProfiles(
            source.id(), target.id()
        ).join();
        assertEquals(ClientMultiworldService.ProfileMergeStatus.FAILED, result.status());
        assertTrue(Files.exists(sourceLibrary), "unmigrated source library must not be deleted");
        assertEquals(2, resolver.profiles(sourceIdentity.serverId()).size());
    }

    @Test
    void joinThenSpawnPositionLearnsRealSpawnAndSeparatesSameSeedSubworlds() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos placeholderSpawn = new SpawnPos(8, 64, 8);
        final SpawnPos spawnA = new SpawnPos(100, 64, 100);
        final SpawnPos spawnB = new SpawnPos(500, 70, -300);

        // First sub-world: join arrives before PlayerSpawnPositionS2CPacket.
        service.onGameJoin(11L);
        final WorldIdentity worldA = service.resolve(ADDRESS).orElseThrow();
        final ClientWorldProfile profileA = service.currentProfile().orElseThrow();
        service.onSpawnPosition(spawnA);
        assertEquals(worldA, service.resolve(ADDRESS).orElseThrow());
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.MATCH,
            profileA.matchDimension(new ClientWorldObservation(
                OptionalLong.of(11L), Map.of(), spawnA, DimensionId.OVERWORLD
            ))
        );
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.CONFLICT,
            profileA.matchDimension(new ClientWorldObservation(
                OptionalLong.of(11L), Map.of(), placeholderSpawn, DimensionId.OVERWORLD
            )),
            "placeholder spawn must never be recorded into the profile signature"
        );

        // Second sub-world with the same seed and a different real spawn:
        // even if resolve() runs before the spawn packet arrives, onSpawnPosition separates them.
        service.onGameJoin(11L);
        service.resolve(ADDRESS);
        service.onSpawnPosition(spawnB);
        final WorldIdentity worldB = service.resolve(ADDRESS).orElseThrow();
        assertNotEquals(worldA.worldId(), worldB.worldId());
        assertEquals(2, registry.profiles(worldA.serverId()).size());

        // Returning to sub-world A with join-then-spawn resolves back to A.
        service.onGameJoin(11L);
        service.onSpawnPosition(spawnA);
        assertEquals(worldA, service.resolve(ADDRESS).orElseThrow());
    }

    @Test
    void seedlessJoinThenSpawnPositionResolvesWithoutPlaceholder() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        ));
        final SpawnPos lobbySpawn = new SpawnPos(12, 64, 80);
        final SpawnPos survivalSpawn = new SpawnPos(2048, 70, -1536);

        service.onGameJoin(OptionalLong.empty());
        service.onSpawnPosition(lobbySpawn);
        final WorldIdentity lobby = service.resolve(ADDRESS).orElseThrow();

        service.onGameJoin(OptionalLong.empty());
        service.onSpawnPosition(survivalSpawn);
        final WorldIdentity survival = service.resolve(ADDRESS).orElseThrow();

        assertNotEquals(lobby.worldId(), survival.worldId());
        assertEquals(2, registry.profiles(lobby.serverId()).size());
    }

    private static void armPendingVelocity(final ClientMultiworldService service, final boolean mayAdopt)
        throws Exception {
        final java.lang.reflect.Field queryField = ClientMultiworldService.class.getDeclaredField("velocityQuery");
        queryField.setAccessible(true);
        final Object query = queryField.get(service);
        final Class<?> queryType = query.getClass();
        final java.lang.reflect.Field state = queryType.getDeclaredField("state");
        state.setAccessible(true);
        state.set(query, Enum.valueOf((Class) state.getType(), "PENDING"));
        final java.lang.reflect.Field adopt = queryType.getDeclaredField("mayAdoptLegacyProfile");
        adopt.setAccessible(true);
        adopt.setBoolean(query, mayAdopt);
        final java.lang.reflect.Field deadline = queryType.getDeclaredField("deadlineTick");
        deadline.setAccessible(true);
        deadline.setLong(query, 1_000L);
    }

}
