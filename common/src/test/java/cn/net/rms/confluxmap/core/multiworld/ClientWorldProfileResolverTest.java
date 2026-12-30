package cn.net.rms.confluxmap.core.multiworld;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClientWorldProfileResolverTest {
    private static final String SERVER = "proxy.example.net_25565";

    @Test
    void firstObservationKeepsTheLegacyWorldAndNewSeedsGetIsolatedStorage() {
        final ClientWorldProfileResolver resolver = resolver();

        final ClientWorldResolution first = resolver.resolve(SERVER, observation(11L, "survival"));
        final ClientWorldResolution second = resolver.resolve(SERVER, observation(22L, "creative"));

        assertEquals(ClientWorldResolution.State.RESOLVED, first.state());
        assertEquals("world", first.profile().storageId());
        assertEquals(ClientWorldResolution.State.RESOLVED, second.state());
        assertTrue(second.profile().storageId().startsWith("client-"));
        assertNotEquals(first.profile().storageId(), second.profile().storageId());
        assertEquals(first.profile().id(), resolver.resolve(SERVER, observation(11L, "survival")).profile().id());
    }

    @Test
    void spawnPositionSeparatesSameSeedProfilesAndTracksDimensionsIndependently() {
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), UUID::randomUUID
        );
        final SpawnPos firstSpawn = new SpawnPos(0, 64, 0);
        final SpawnPos secondSpawn = new SpawnPos(500, 70, -300);
        final ClientWorldObservation first = new ClientWorldObservation(
            OptionalLong.of(11L), Map.of("brand", "same"),
            firstSpawn, DimensionId.OVERWORLD
        );
        final ClientWorldObservation second = new ClientWorldObservation(
            OptionalLong.of(11L), Map.of("brand", "same"),
            secondSpawn, DimensionId.OVERWORLD
        );

        final ClientWorldProfile firstProfile = resolver.resolve(SERVER, first).profile();
        final ClientWorldProfile secondProfile = resolver.resolve(SERVER, second).profile();

        assertNotEquals(firstProfile.id(), secondProfile.id());
        assertEquals(firstProfile.id(), resolver.resolve(SERVER, first).profile().id());
        // The same profile can own a different signature for another dimension.
        final ClientWorldObservation nether = new ClientWorldObservation(
            OptionalLong.of(99L), Map.of(), new SpawnPos(32, 80, 0), DimensionId.NETHER
        );
        assertEquals(0, resolver.dimensionMatches(SERVER, nether).size());
        assertTrue(resolver.learnDimension(SERVER, firstProfile.id(), nether));
        assertEquals(firstProfile.id(), resolver.dimensionMatches(SERVER, nether).get(0).id());
    }

    @Test
    void seedlessSpawnPositionResolvesAndDistinguishesWorldsWhenNoSeedHashExists() {
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), UUID::randomUUID
        );
        final ClientWorldObservation lobby = new ClientWorldObservation(
            OptionalLong.empty(), Map.of("brand", "same"),
            new SpawnPos(10, 64, 20), DimensionId.OVERWORLD
        );
        final ClientWorldObservation survival = new ClientWorldObservation(
            OptionalLong.empty(), Map.of("brand", "same"),
            new SpawnPos(1200, 68, -900), DimensionId.OVERWORLD
        );

        final ClientWorldProfile lobbyProfile = resolver.resolve(SERVER, lobby).profile();
        final ClientWorldProfile survivalProfile = resolver.resolve(SERVER, survival).profile();

        assertNotEquals(lobbyProfile.id(), survivalProfile.id());
        assertEquals(lobbyProfile.id(), resolver.resolve(SERVER, lobby).profile().id());
        assertEquals(survivalProfile.id(), resolver.resolve(SERVER, survival).profile().id());
    }

    @Test
    void proxyJoinWithThePreviousSeedStaysSuspendedUntilTheRealSeedArrives() {
        final ClientWorldProfileResolver resolver = resolver();
        resolver.resolve(SERVER, observation(11L, "survival"));

        final ClientWorldResolution transitional = resolver.resolveAfterProxyWorldJoin(
            SERVER, OptionalLong.of(11L), observation(11L, "survival")
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, transitional.state());
    }

    @Test
    void proxyJoinWithADifferentSeedStillSeparatesAutomatically() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldProfile first = resolver.resolve(SERVER, observation(11L, "survival")).profile();

        final ClientWorldResolution second = resolver.resolveAfterProxyWorldJoin(
            SERVER, OptionalLong.of(11L), observation(22L, "creative")
        );

        assertEquals(ClientWorldResolution.State.RESOLVED, second.state());
        assertNotEquals(first.id(), second.profile().id());
    }

    @Test
    void proxyJoinDoesNotGuessBetweenProfilesAlreadyBoundToTheNewSeed() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfile previous = new ClientWorldProfile("previous", "world", "Previous");
        final ClientWorldProfile first = new ClientWorldProfile("first", "client-first", "First");
        final ClientWorldProfile competing = new ClientWorldProfile("competing", "client-competing", "Competing");
        final ClientWorldObservation firstObservation = seededSignals(22L, "a");
        final ClientWorldObservation competingObservation = seededSignals(22L, "b");
        previous.bind(observation(11L, "survival"));
        first.bind(firstObservation);
        competing.bind(competingObservation);
        registry.mutableProfiles(SERVER).addAll(List.of(previous, first, competing));
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(registry, UUID::randomUUID);

        final ClientWorldResolution collision = resolver.resolveAfterProxyWorldJoin(
            SERVER, OptionalLong.of(11L), competingObservation
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, collision.state());
    }

    @Test
    void proxyJoinWithoutASeedHashStaysAmbiguousInsteadOfMatchingTheDepartedWorld() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation shared = noSeed("vanilla", "commands-a", "dimensions-a");
        resolver.resolve(SERVER, shared);

        final ClientWorldResolution switched = resolver.resolveAfterProxyWorldJoin(
            SERVER, OptionalLong.empty(), shared
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, switched.state());
    }

    @Test
    void manualCorrectionMovesTheObservationToTheSelectedProfile() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation firstWorld = observation(11L, "survival");
        resolver.resolve(SERVER, firstWorld);
        final ClientWorldProfile selected = resolver.resolve(SERVER, observation(22L, "creative")).profile();

        resolver.select(SERVER, selected.id(), firstWorld);
        final ClientWorldResolution revisited = resolver.resolve(SERVER, firstWorld);

        assertEquals(ClientWorldResolution.State.RESOLVED, revisited.state());
        assertEquals(selected.id(), revisited.profile().id());
    }

    @Test
    void manualCreationMovesTheObservationToTheNewProfile() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = observation(11L, "survival");
        resolver.resolve(SERVER, observation);

        final ClientWorldProfile created = resolver.createAndSelect(SERVER, "Correct world", observation).profile();
        final ClientWorldResolution revisited = resolver.resolve(SERVER, observation);

        assertEquals(ClientWorldResolution.State.RESOLVED, revisited.state());
        assertEquals(created.id(), revisited.profile().id());
    }

    @Test
    void threeLearnedSupportingSignalsCanResolveWhenTheSeedIsUnavailable() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldProfile first = resolver.resolve(SERVER, observation(11L, "survival")).profile();
        resolver.resolve(SERVER, observation(22L, "creative"));
        final ClientWorldObservation learned = noSeed("vanilla", "commands-a", "dimensions-a");

        resolver.select(SERVER, first.id(), learned);

        assertEquals(first.id(), resolver.resolve(SERVER, learned).profile().id());
    }

    @Test
    void weakOrNonUniqueEvidenceRemainsAmbiguous() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldProfile first = resolver.resolve(SERVER, observation(11L, "survival")).profile();
        final ClientWorldProfile second = resolver.resolve(SERVER, observation(22L, "creative")).profile();
        final ClientWorldObservation twoSignals = new ClientWorldObservation(
            OptionalLong.empty(), Map.of("brand", "same", "commands", "same")
        );
        final ClientWorldObservation threeSignals = noSeed("same", "same", "same");

        resolver.select(SERVER, first.id(), threeSignals);
        resolver.select(SERVER, second.id(), threeSignals);

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, resolver.resolve(SERVER, twoSignals).state());
        assertEquals(ClientWorldResolution.State.AMBIGUOUS, resolver.resolve(SERVER, threeSignals).state());
    }

    @Test
    void oneExistingProfileIsNotAssumedWhenStrongEvidenceIsMissing() {
        final ClientWorldProfileResolver resolver = resolver();
        resolver.resolve(SERVER, observation(11L, "survival"));

        final ClientWorldResolution result = resolver.resolve(
            SERVER, noSeed("unknown", "unknown", "unknown")
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, result.state());
    }

    @Test
    void velocityQueryWaitsForUserConfirmationBeforeAdoptingAnUnboundLegacyProfileWithoutASeedHash() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = noSeed("vanilla", "commands-a", "dimensions-a");
        final ClientWorldProfile legacy = resolver.resolve(SERVER, observation).profile();

        final ClientWorldResolution resolved = resolver.resolveVelocityServer(
            SERVER, "survival", observation, null, true
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, resolved.state());
        assertEquals(1, resolver.profiles(SERVER).size());
        final ClientWorldResolution selected = resolver.selectVelocityServer(
            SERVER, legacy.id(), "survival", observation
        );
        assertEquals(legacy.id(), selected.profile().id());
        assertEquals("survival", selected.profile().velocityServerName().orElseThrow());
        assertEquals(legacy.id(), resolver.resolveVelocityServer(
            SERVER, "SURVIVAL", observation, null, false
        ).profile().id());
    }

    @Test
    void velocityQueryStaysAmbiguousBetweenMultipleUnboundLegacyProfilesWithoutASeedHash() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfile first = new ClientWorldProfile("first", "world", "First");
        final ClientWorldProfile second = new ClientWorldProfile("second", "client-second", "Second");
        registry.mutableProfiles(SERVER).addAll(List.of(first, second));
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(registry, UUID::randomUUID);

        final ClientWorldResolution resolution = resolver.resolveVelocityServer(
            SERVER, "survival", noSeed("vanilla", "c", "d"), null, true
        );

        assertEquals(ClientWorldResolution.State.AMBIGUOUS, resolution.state());
    }

    @Test
    void velocityQueryStillSeparatesANewNameWhenNoLegacyProfileIsUnbound() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = noSeed("vanilla", "commands-a", "dimensions-a");
        final ClientWorldProfile survival = resolver.resolveVelocityServer(
            SERVER, "survival", observation, null, false
        ).profile();

        final ClientWorldProfile creative = resolver.resolveVelocityServer(
            SERVER, "creative", observation, null, true
        ).profile();

        assertNotEquals(survival.id(), creative.id());
        assertEquals("creative", creative.velocityServerName().orElseThrow());
    }

    @Test
    void emptySignalsWithoutASeedStayCollectingUntilASignalSampleArrives() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation seeded = observation(11L, "survival");
        resolver.resolve(SERVER, seeded);
        final ClientWorldObservation emptySignals = new ClientWorldObservation(OptionalLong.empty(), Map.of());

        assertEquals(
            ClientWorldResolution.State.COLLECTING,
            resolver.resolve(SERVER, emptySignals).state()
        );
        assertEquals(
            ClientWorldResolution.State.AMBIGUOUS,
            resolver.resolve(SERVER, noSeed("unknown", "unknown", "unknown")).state()
        );
    }

    @Test
    void velocityServerNameSeparatesAndRevisitsSameSeedBackends() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation shared = observation(11L, "velocity");

        final ClientWorldProfile survival = resolver.resolveVelocityServer(
            SERVER, "Survival", shared, null, false
        ).profile();
        final ClientWorldProfile creative = resolver.resolveVelocityServer(
            SERVER, "Creative", shared, null, false
        ).profile();

        assertNotEquals(survival.id(), creative.id());
        assertEquals("survival", survival.velocityServerName().orElseThrow());
        assertEquals("creative", creative.velocityServerName().orElseThrow());
        assertEquals(survival.id(), resolver.resolveVelocityServer(
            SERVER, "SURVIVAL", shared, null, false
        ).profile().id());
    }

    @Test
    void firstVelocityQueryCanAttachToTheUniqueSeedBoundLegacyProfile() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = observation(11L, "velocity");
        final ClientWorldProfile legacy = resolver.resolve(SERVER, observation).profile();

        final ClientWorldResolution resolved = resolver.resolveVelocityServer(
            SERVER, "survival", observation, null, true
        );

        assertEquals(legacy.id(), resolved.profile().id());
        assertEquals("survival", resolved.profile().velocityServerName().orElseThrow());
        assertEquals("survival", resolved.profile().displayName());
        assertEquals(1, resolver.profiles(SERVER).size());
    }

    @Test
    void velocityServerNameBecomesTheManagedWorldName() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = observation(11L, "velocity");

        final ClientWorldProfile profile = resolver.resolveVelocityServer(
            SERVER, "survival", observation, null, false
        ).profile();

        assertEquals("survival", profile.displayName());
    }

    @Test
    void manualProfilesCanBeRenamedAndUnboundWithoutDeletingStorage() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = observation(11L, "survival");
        final ClientWorldProfile profile = resolver.resolve(SERVER, observation).profile();

        resolver.rename(SERVER, profile.id(), "Survival");
        resolver.clearBindings(SERVER, profile.id());

        final List<ClientWorldProfile> profiles = resolver.profiles(SERVER);
        assertEquals("Survival", profiles.get(0).displayName());
        assertEquals(0, profiles.get(0).bindingCount());
        assertEquals("world", profiles.get(0).storageId());
        // Forget only clears this profile's bindings; another observation is free to create
        // its own profile instead of being blocked by a server-wide disabled flag.
        final ClientWorldResolution resolved = resolver.resolve(SERVER, observation);
        assertEquals(ClientWorldResolution.State.RESOLVED, resolved.state());
        assertNotEquals(profile.id(), resolved.profile().id());
        assertEquals(profile.id(), resolver.select(SERVER, profile.id(), observation).profile().id());
        assertEquals(profile.id(), resolver.resolve(SERVER, observation).profile().id());
    }

    @Test
    void clearingOneProfileDoesNotDisableRecognitionForOtherProfiles() {
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            new ClientWorldProfileRegistry(), UUID::randomUUID
        );
        final ClientWorldProfile first = resolver.resolve(SERVER, observation(11L, "survival")).profile();
        final ClientWorldProfile second = resolver.resolve(SERVER, observation(22L, "creative")).profile();

        resolver.clearBindings(SERVER, first.id());

        assertEquals(
            second.id(),
            resolver.resolve(SERVER, observation(22L, "creative")).profile().id()
        );
        final ClientWorldResolution fresh = resolver.resolve(SERVER, observation(33L, "fresh"));
        assertEquals(ClientWorldResolution.State.RESOLVED, fresh.state());
        assertNotEquals(first.id(), fresh.profile().id());
        assertNotEquals(second.id(), fresh.profile().id());
    }

    @Test
    void deleteRemovesOnlyOneProfileFromTheServer() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldProfile first = resolver.resolve(SERVER, observation(11L, "survival")).profile();
        final ClientWorldProfile second = resolver.resolve(SERVER, observation(22L, "creative")).profile();

        assertTrue(resolver.delete(SERVER, first.id()));
        assertFalse(resolver.delete(SERVER, first.id()));

        assertEquals(1, resolver.profiles(SERVER).size());
        assertEquals(second.id(), resolver.profiles(SERVER).get(0).id());
        assertEquals(
            second.id(),
            resolver.resolve(SERVER, observation(22L, "creative")).profile().id()
        );
    }

    private static ClientWorldProfileResolver resolver() {
        final List<UUID> ids = List.of(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            UUID.fromString("00000000-0000-0000-0000-000000000003")
        );
        final int[] index = {0};
        return new ClientWorldProfileResolver(new ClientWorldProfileRegistry(), () -> ids.get(index[0]++));
    }

    private static ClientWorldObservation observation(final long seed, final String brand) {
        return new ClientWorldObservation(OptionalLong.of(seed), Map.of("brand", brand));
    }

    private static ClientWorldObservation seededSignals(final long seed, final String suffix) {
        return new ClientWorldObservation(
            OptionalLong.of(seed),
            Map.of("brand", "brand-" + suffix, "commands", "commands-" + suffix,
                "dimensions", "dimensions-" + suffix)
        );
    }

    private static ClientWorldObservation noSeed(
        final String brand,
        final String commands,
        final String dimensions
    ) {
        return new ClientWorldObservation(
            OptionalLong.empty(),
            Map.of("brand", brand, "commands", commands, "dimensions", dimensions)
        );
    }

    @Test
    void selectVelocityServerPreservesACustomDisplayName() {
        final ClientWorldProfileResolver resolver = resolver();
        final ClientWorldObservation observation = observation(11L, "survival");
        final ClientWorldProfile profile = resolver.resolve(SERVER, observation).profile();
        resolver.rename(SERVER, profile.id(), "Custom Home");

        final ClientWorldResolution selected = resolver.selectVelocityServer(
            SERVER, profile.id(), "survival", observation
        );

        assertEquals(profile.id(), selected.profile().id());
        assertEquals("Custom Home", selected.profile().displayName());
        assertEquals("survival", selected.profile().velocityServerName().orElseThrow());
    }
}
