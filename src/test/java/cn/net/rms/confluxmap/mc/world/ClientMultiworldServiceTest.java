package cn.net.rms.confluxmap.mc.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldObservation;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileRegistry;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileResolver;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldResolution;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasRegistry;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasResolver;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientMultiworldServiceTest {
    private static final String ADDRESS = "proxy.example.net:25565";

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
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "overworld-biomes"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(overworld);
        final WorldIdentity first = service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        assertTrue(service.resolve(ADDRESS).isEmpty(), "writes must wait until respawn signals settle");
        service.observeSignals(overworld);
        assertEquals(first, service.resolve(ADDRESS).orElseThrow());

        final Map<String, String> nether = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "the_nether",
            "dimension_type", "nether", "biomes", "nether-biomes"
        );
        service.onRespawn(OptionalLong.empty());
        assertTrue(service.resolve(ADDRESS).isEmpty(), "writes must wait until respawn signals settle");
        service.observeSignals(nether);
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
    void emptySeedRespawnStopsUsingOldProfileWhenSignalsShowAnotherWorld() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "biomes-a"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(overworld);
        service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        service.observeSignals(Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "biomes-b"
        ));

        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        assertTrue(service.resolve(ADDRESS).isEmpty());
    }

    @Test
    void emptySeedRespawnStopsUsingOldProfileWhenServerSignalsChangeAcrossDimensions() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "biomes-a"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(overworld);
        service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        service.observeSignals(Map.of(
            "brand", "paper", "commands", "other", "dimension", "the_nether",
            "dimension_type", "nether", "biomes", "biomes-b"
        ));

        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state()
        );
        assertTrue(service.resolve(ADDRESS).isEmpty());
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
    void secondSeedlessRespawnBeforeSignalSamplePreservesFirstRespawnBaseline() {
        final ClientMultiworldService service = service(new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), ids()
        ));
        final Map<String, String> overworld = Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "biomes-a"
        );
        service.onGameJoin(OptionalLong.empty());
        service.observeSignals(overworld);
        service.resolve(ADDRESS).orElseThrow();

        service.onRespawn(OptionalLong.empty());
        service.onRespawn(OptionalLong.empty());
        service.observeSignals(Map.of(
            "brand", "vanilla", "commands", "c", "dimension", "overworld",
            "dimension_type", "overworld", "biomes", "biomes-b"
        ));

        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            service.resolveProfile(ADDRESS).state(),
            "the first respawn's signal sample must survive a consecutive seedless respawn"
        );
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
