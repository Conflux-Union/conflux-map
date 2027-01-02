package cn.net.rms.confluxmap.mc.world;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.WorldSpawn;
import cn.net.rms.confluxmap.core.annotation.Annotation;
import cn.net.rms.confluxmap.core.annotation.AnnotationIo;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.cache.MapCacheMigration;
import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldObservation;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileResolver;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldResolution;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldSignalHasher;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasResolver;
import cn.net.rms.confluxmap.core.multiworld.SpawnPos;
import cn.net.rms.confluxmap.core.multiworld.TerrainFingerprintMatcher;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.portal.PortalIo;
import cn.net.rms.confluxmap.core.portal.PortalMarker;
import cn.net.rms.confluxmap.core.portal.PortalRegistry;
import cn.net.rms.confluxmap.core.store.ClientStoreRoots;
import cn.net.rms.confluxmap.core.store.WorldDataCleaner;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointIo;
import cn.net.rms.confluxmap.core.waypoint.WaypointSet;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import cn.net.rms.confluxmap.core.waypoint.library.MapScreenshotIndex;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointLibraryService;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import cn.net.rms.confluxmap.mc.snapshot.ChunkCaptureService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.util.Identifier;
import net.minecraft.util.Formatting;

/**
 * Client-only upstream world resolver for proxy addresses. A structurally verified Velocity
 * /server response provides an exact registered-server identity. Otherwise, the seed hash,
 * hashed registry/command/brand metadata and existing terrain cache form a conservative fallback.
 * Ambiguous observations intentionally return no identity so the normal session lifecycle
 * suspends every map writer until the user makes a choice.
 */
public final class ClientMultiworldService {
    private static final int SIGNAL_REFRESH_TICKS = 20;
    private static final int VELOCITY_QUERY_TIMEOUT_TICKS = 40;

    private final MinecraftClient client;
    private final CompanionSession companion;
    private final ClientWorldProfileResolver resolver;
    private final Path cacheRoot;
    private final Executor io;
    private final ServerAliasResolver aliases;
    private final VelocityServerIdentityQuery velocityQuery = new VelocityServerIdentityQuery(
        VELOCITY_QUERY_TIMEOUT_TICKS
    );

    private OptionalLong seedHash = OptionalLong.empty();
    private OptionalLong previousSeedHash = OptionalLong.empty();
    private Optional<SpawnPos> previousSpawnPos = Optional.empty();
    private Map<String, String> signals = Map.of();
    private ClientWorldResolution resolution = ClientWorldResolution.collecting();
    private String address;
    private String serverId;
    private String lockedProfileId;
    private OptionalLong lockedSeedHash = OptionalLong.empty();
    private Optional<SpawnPos> lockedSpawnPos = Optional.empty();
    private DimensionId lockedDimension = DimensionId.OVERWORLD;
    private boolean lockedByVelocity;
    private DimensionId currentDimension = DimensionId.OVERWORLD;
    private Optional<SpawnPos> currentSpawnPos = Optional.empty();
    private Optional<SpawnPos> lastConfirmedSpawnPos = Optional.empty();
    private boolean awaitingSpawnPos;
    private boolean pendingCrossDimensionSpawn;
    private boolean currentSessionIgnored;
    private String velocityLegacyProfileId;
    private String pendingVelocityServerName;
    private boolean gameJoinObserved;
    private boolean proxyWorldJoin;
    private int signalTicks;
    private long clientTick;
    private long observationGeneration;
    private boolean terrainAttempted;
    private boolean ambiguityNotified;
    private volatile boolean migrationInProgress;
    private ChunkCaptureService chunkCapture;
    private Supplier<String> openMapKeyDisplayName;

    public ClientMultiworldService(
        final MinecraftClient client,
        final CompanionSession companion,
        final ClientWorldProfileResolver resolver,
        final Path cacheRoot,
        final Executor io
    ) {
        this(client, companion, resolver, cacheRoot, io, null);
    }

    /**
     * @param aliases maps the typed address onto the namespace owning its data, so profiles are
     *                listed under the same server id the session stores under; null keeps the
     *                raw address
     */
    public ClientMultiworldService(
        final MinecraftClient client,
        final CompanionSession companion,
        final ClientWorldProfileResolver resolver,
        final Path cacheRoot,
        final Executor io,
        final ServerAliasResolver aliases
    ) {
        this.client = client;
        this.companion = companion;
        this.resolver = resolver;
        this.cacheRoot = cacheRoot;
        this.io = io;
        this.aliases = aliases;
    }

    public void register() {
        ClientWorldIdentityHandler.bind(this);
        ClientTickEvents.END_CLIENT_TICK.register(ignored -> tickSignals());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, ignored) -> onDisconnect(handler));
    }

    public void bindChunkCapture(final ChunkCaptureService service) {
        chunkCapture = service;
    }

    public void bindOpenMapKeyDisplayName(final Supplier<String> supplier) {
        openMapKeyDisplayName = Objects.requireNonNull(supplier, "supplier");
    }

    public void onGameJoin(final long observedSeedHash) {
        onGameJoin(OptionalLong.of(observedSeedHash));
    }

    public void onGameJoin(final OptionalLong observedSeedHash) {
        // ClientWorld is constructed with a placeholder spawn (e.g. 8,64,8) at onGameJoin TAIL
        // before PlayerSpawnPositionS2CPacket arrives; wait for onSpawnPositionUpdated().
        onGameJoin(observedSeedHash, observedDimension(), null);
    }

    public void onGameJoin(
        final long observedSeedHash,
        final DimensionId dimension,
        final SpawnPos spawnPos
    ) {
        onGameJoin(OptionalLong.of(observedSeedHash), dimension, spawnPos);
    }

    public void onGameJoin(
        final OptionalLong observedSeedHash,
        final DimensionId dimension,
        final SpawnPos spawnPos
    ) {
        Objects.requireNonNull(observedSeedHash, "observedSeedHash");
        final DimensionId targetDimension = dimension == null ? currentDimension : dimension;
        final Optional<SpawnPos> targetSpawn = Optional.ofNullable(spawnPos);
        final OptionalLong departedSeedHash = seedHash;
        final Optional<SpawnPos> departedSpawnPos = currentSpawnPos.isPresent()
            ? currentSpawnPos
            : lastConfirmedSpawnPos;
        final boolean switchedUpstreamWorld = gameJoinObserved;
        resetObservation();
        gameJoinObserved = true;
        previousSeedHash = switchedUpstreamWorld ? departedSeedHash : OptionalLong.empty();
        previousSpawnPos = switchedUpstreamWorld ? departedSpawnPos : Optional.empty();
        proxyWorldJoin = switchedUpstreamWorld;
        seedHash = observedSeedHash;
        currentDimension = targetDimension;
        currentSpawnPos = targetSpawn;
        lastConfirmedSpawnPos = targetSpawn;
        awaitingSpawnPos = targetSpawn.isEmpty();
        pendingCrossDimensionSpawn = false;
        velocityQuery.arm(!switchedUpstreamWorld);
        if (switchedUpstreamWorld) {
            ConfluxMapMod.LOGGER.info(
                "Client proxy world transition observed (seedChanged={})",
                departedSeedHash.isEmpty() || observedSeedHash.isEmpty()
                    || departedSeedHash.getAsLong() != observedSeedHash.getAsLong()
            );
        }
    }

    public void onRespawn(final long observedSeedHash) {
        onRespawn(OptionalLong.of(observedSeedHash));
    }

    public void onRespawn(final OptionalLong observedSeedHash) {
        // A respawn creates a fresh ClientWorld before any new spawn packet arrives; leave
        // spawn empty here so onSpawnPositionUpdated() supplies the real server coordinate.
        onRespawn(observedSeedHash, observedDimension(), null);
    }

    public void onRespawn(
        final long observedSeedHash,
        final DimensionId dimension,
        final SpawnPos spawnPos
    ) {
        onRespawn(OptionalLong.of(observedSeedHash), dimension, spawnPos);
    }

    public void onRespawn(
        final OptionalLong observedSeedHash,
        final DimensionId dimension,
        final SpawnPos spawnPos
    ) {
        Objects.requireNonNull(observedSeedHash, "observedSeedHash");
        final DimensionId previousDimension = currentDimension;
        final OptionalLong previousSeed = seedHash;
        final Optional<SpawnPos> previousSpawn = currentSpawnPos;
        final Optional<SpawnPos> priorConfirmedSpawn = previousSpawn.isPresent()
            ? previousSpawn
            : lastConfirmedSpawnPos;
        final DimensionId targetDimension = dimension == null ? previousDimension : dimension;
        final Optional<SpawnPos> targetSpawn = Optional.ofNullable(spawnPos);
        final boolean sameDimension = previousDimension.equals(targetDimension);
        final boolean seedChanged = !previousSeed.equals(observedSeedHash);
        final boolean spawnChanged = targetSpawn.isPresent()
            && priorConfirmedSpawn.isPresent()
            && !priorConfirmedSpawn.equals(targetSpawn);
        if (sameDimension) {
            if (seedChanged || spawnChanged) {
                currentSessionIgnored = false;
                previousSeedHash = previousSeed;
                previousSpawnPos = priorConfirmedSpawn;
                proxyWorldJoin = false;
                clearProfileLock();
                resolution = ClientWorldResolution.collecting();
                pendingVelocityServerName = null;
                velocityLegacyProfileId = null;
            }
        } else if (!currentSessionIgnored) {
            handleCrossDimensionRespawn(targetDimension, observedSeedHash, targetSpawn);
        }
        seedHash = observedSeedHash;
        currentDimension = targetDimension;
        currentSpawnPos = targetSpawn;
        if (targetSpawn.isPresent()) {
            lastConfirmedSpawnPos = targetSpawn;
        }
        awaitingSpawnPos = targetSpawn.isEmpty();
        pendingCrossDimensionSpawn = !sameDimension;
        signals = Map.of();
        signalTicks = 0;
        terrainAttempted = false;
        ambiguityNotified = false;
        observationGeneration++;
        if (resolution.state() == ClientWorldResolution.State.RESOLVED && !currentSessionIgnored) {
            lockProfile(resolution.profile(), lockedByVelocity);
        }
    }

    /** Called after {@code PlayerSpawnPositionS2CPacket} updates the client world's spawn. */
    public void onSpawnPositionUpdated() {
        onSpawnPosition(observedSpawnPos());
    }

    /**
     * Applies the server-sent world spawn position to the current visit. Only the first spawn
     * packet expected after a join or respawn may trigger conflict/re-resolution; mid-session
     * {@code /setworldspawn} updates and Velocity-authoritative sessions keep their lock and
     * simply learn the new spawn.
     */
    public void onSpawnPosition(final SpawnPos spawnPos) {
        if (spawnPos == null) {
            return;
        }
        final Optional<SpawnPos> nextSpawn = Optional.of(spawnPos);
        final Optional<SpawnPos> previousSpawn = currentSpawnPos;
        final Optional<SpawnPos> priorConfirmedSpawn = previousSpawn.isPresent()
            ? previousSpawn
            : lastConfirmedSpawnPos;
        final boolean expectedPacket = awaitingSpawnPos;
        final boolean crossDim = pendingCrossDimensionSpawn;
        awaitingSpawnPos = false;
        pendingCrossDimensionSpawn = false;
        if (nextSpawn.equals(previousSpawn) && !expectedPacket) {
            return;
        }
        currentSpawnPos = nextSpawn;
        lastConfirmedSpawnPos = nextSpawn;
        if (currentSessionIgnored) {
            if (priorConfirmedSpawn.isPresent() && !priorConfirmedSpawn.equals(nextSpawn)) {
                currentSessionIgnored = false;
            } else {
                return;
            }
        }
        terrainAttempted = false;
        ambiguityNotified = false;
        observationGeneration++;
        if (serverId == null || companionWorldIdentityAuthoritative()) {
            return;
        }
        final ClientWorldProfile active = lockedProfileId != null
            ? profileById(lockedProfileId)
            : resolution.state() == ClientWorldResolution.State.RESOLVED
                ? resolution.profile()
                : null;
        if (active != null) {
            final ClientWorldObservation obs = observation();
            if (lockedByVelocity || !expectedPacket) {
                resolver.learnDimension(serverId, active.id(), obs);
                lockProfile(active, lockedByVelocity);
                return;
            }
            switch (active.matchDimension(obs)) {
                case MATCH -> {
                    resolver.learnDimension(serverId, active.id(), obs);
                    lockProfile(active, false);
                }
                case ABSENT -> {
                    if (crossDim && obs.seedHash().isEmpty()) {
                        resolver.learnDimension(serverId, active.id(), obs);
                        lockProfile(active, false);
                        return;
                    }
                    final List<ClientWorldProfile> others = resolver.dimensionMatches(
                        serverId, obs
                    ).stream().filter(profile -> !profile.id().equals(active.id())).toList();
                    if (others.isEmpty()) {
                        resolver.learnDimension(serverId, active.id(), obs);
                        lockProfile(active, false);
                    } else {
                        endActiveSession();
                        advanceResolution(false);
                        notifyAmbiguity();
                        tryTerrainMatch();
                    }
                }
                case CONFLICT -> {
                    endActiveSession();
                    advanceResolution(false);
                    notifyAmbiguity();
                    tryTerrainMatch();
                }
            }
            return;
        }
        advanceResolution(true);
        notifyAmbiguity();
        tryTerrainMatch();
    }

    private void handleCrossDimensionRespawn(
        final DimensionId targetDimension,
        final OptionalLong targetSeed,
        final Optional<SpawnPos> targetSpawn
    ) {
        if (serverId == null || companionWorldIdentityAuthoritative()) {
            return;
        }
        final ClientWorldProfile active = lockedProfileId != null
            ? profileById(lockedProfileId)
            : resolution.state() == ClientWorldResolution.State.RESOLVED
                ? resolution.profile()
                : null;
        if (active == null) {
            clearProfileLock();
            resolution = ClientWorldResolution.collecting();
            return;
        }
        final ClientWorldObservation targetObservation = new ClientWorldObservation(
            targetSeed, Map.of(), targetSpawn, targetDimension
        );
        switch (active.matchDimension(targetObservation)) {
            case MATCH -> {
                resolver.learnDimension(serverId, active.id(), targetObservation);
                resolution = ClientWorldResolution.resolved(active);
            }
            case CONFLICT -> {
                previousSeedHash = seedHash;
                proxyWorldJoin = false;
                clearProfileLock();
                resolution = ClientWorldResolution.collecting();
                pendingVelocityServerName = null;
            }
            case ABSENT -> {
                final List<ClientWorldProfile> others = resolver.dimensionMatches(
                    serverId, targetObservation
                ).stream().filter(profile -> !profile.id().equals(active.id())).toList();
                if (others.size() == 1) {
                    clearProfileLock();
                    resolution = ClientWorldResolution.collecting();
                    pendingVelocityServerName = null;
                } else if (others.isEmpty()) {
                    if (targetObservation.hasSignature()) {
                        resolver.learnDimension(serverId, active.id(), targetObservation);
                    }
                    resolution = ClientWorldResolution.resolved(active);
                } else {
                    clearProfileLock();
                    resolution = ClientWorldResolution.collecting();
                    pendingVelocityServerName = null;
                }
            }
        }
    }

    private DimensionId observedDimension() {
        if (client != null && client.world != null) {
            return Dimensions.of(client.world);
        }
        return currentDimension;
    }

    private SpawnPos observedSpawnPos() {
        if (client == null || client.world == null) {
            return currentSpawnPos.orElse(null);
        }
        return WorldSpawn.spawnPos(client);
    }

    /** Has the player chosen to ignore the current unresolved visit until the next world event? */
    public boolean currentSessionIgnored() {
        return currentSessionIgnored;
    }

    /**
     * Silently stops writing map data for the current visit without creating or changing any
     * profile. Detection resumes on the next join or same-dimension world signature change.
     */
    public void ignoreCurrentSession() {
        if (resolution.state() == ClientWorldResolution.State.RESOLVED || lockedProfileId != null) {
            endActiveSession();
        }
        currentSessionIgnored = true;
        clearProfileLock();
        resolution = ClientWorldResolution.collecting();
        pendingVelocityServerName = null;
        velocityLegacyProfileId = null;
        velocityQuery.disarm();
        ambiguityNotified = false;
        observationGeneration++;
    }

    /** Resolves only the client-owned fallback. Companion world UUIDs remain authoritative. */
    public Optional<WorldIdentity> resolve(final String currentAddress) {
        observeAddress(currentAddress);
        if (currentSessionIgnored) {
            return Optional.empty();
        }
        if (shouldAwaitVelocityIdentity()) {
            return Optional.empty();
        }
        final ClientWorldResolution currentResolution = resolveProfile(currentAddress);
        if (currentResolution.state() != ClientWorldResolution.State.RESOLVED) {
            notifyAmbiguity();
            tryTerrainMatch();
            return Optional.empty();
        }
        return Optional.of(WorldIdentity.multiplayer(
            currentAddress, currentResolution.profile().storageId()
        ));
    }

    /** Applies the profile state machine without triggering UI or terrain fallback side effects. */
    ClientWorldResolution resolveProfile(final String currentAddress) {
        observeAddress(currentAddress);
        return advanceResolution(false);
    }

    public boolean canManageProfiles() {
        if (client == null || client.world == null || client.isInSingleplayer()) {
            return false;
        }
        // The companion owns the active cache identity, but the client profile list is still the
        // recovery path for data created before the companion was installed. Prime the address
        // namespace here because the normal session tracker intentionally bypasses this service
        // while the companion is active.
        if (companionWorldIdentityAuthoritative()) {
            ensureAddressObserved();
        }
        return true;
    }

    /**
     * Storage namespace the current connection reads and writes under, empty when not connected to
     * a server. This is the alias-resolved id, not the typed address.
     */
    public Optional<String> currentServerId() {
        if (client == null || client.world == null || client.isInSingleplayer()) {
            return Optional.empty();
        }
        ensureAddressObserved();
        return Optional.ofNullable(serverId);
    }

    public boolean needsSelection() {
        return canManageProfiles() && shouldExposeAmbiguity();
    }

    boolean shouldExposeAmbiguity() {
        return !companionWorldIdentityAuthoritative()
            && resolution.state() == ClientWorldResolution.State.AMBIGUOUS;
    }

    public List<ClientWorldProfile> profiles() {
        ensureAddressObserved();
        return serverId == null ? List.of() : resolver.profiles(serverId);
    }

    /** The companion's UUID is authoritative for active map storage while this flag is true. */
    public boolean companionWorldIdentityAuthoritative() {
        return companion.state() == CompanionSession.State.ACTIVE;
    }

    /** Hashed seed of the world the client is currently in; empty until the first join packet. */
    public OptionalLong currentSeedHash() {
        return seedHash;
    }

    /**
     * Name the player gave the world the companion is currently serving. Empty when unnamed, when
     * no companion is active, or when there is no server connection; callers fall back to the
     * unnamed-world ordinal label. The raw world UUID is an implementation detail players
     * have no use for, so it never reaches the UI.
     */
    public Optional<String> companionWorldName() {
        final String worldId = companion.companionWorldId();
        if (worldId == null) {
            return Optional.empty();
        }
        return currentServerId().flatMap(serverId -> resolver.serverWorldName(serverId, worldId));
    }

    /** One server-owned world recorded under the current namespace. */
    public record CompanionWorldView(
        String worldId, Optional<String> name, int ordinal, boolean current
    ) {
    }

    /**
     * Server-determined worlds recorded under the current namespace, in first-seen order. The
     * world the companion is serving now is always present even when the alias registry has not
     * recorded it yet. Empty when no companion is active or no address has been observed.
     */
    public List<CompanionWorldView> companionWorlds() {
        final String currentWorldId = companion.companionWorldId();
        if (currentWorldId == null) {
            return List.of();
        }
        ensureAddressObserved();
        final String server = serverId;
        if (server == null) {
            return List.of();
        }
        final List<String> worldIds = new ArrayList<>(
            aliases == null ? List.of() : aliases.companionWorlds(server)
        );
        if (!worldIds.contains(currentWorldId)) {
            worldIds.add(currentWorldId);
        }
        final List<CompanionWorldView> views = new ArrayList<>(worldIds.size());
        for (final String worldId : worldIds) {
            views.add(new CompanionWorldView(
                worldId,
                resolver.serverWorldName(server, worldId),
                Math.max(1, aliases == null ? 1 : aliases.worldOrdinal(server, worldId)),
                worldId.equals(currentWorldId)
            ));
        }
        return views;
    }

    /**
     * Renames a server-owned world recorded on this server, or clears the name when {@code name}
     * is blank. Worlds the companion is not currently serving may be named too: the record
     * outlives the visit.
     */
    public void renameCompanionWorld(final String worldId, final String name) {
        Objects.requireNonNull(worldId, "worldId");
        ensureAddressObserved();
        if (serverId == null) {
            return;
        }
        resolver.nameServerWorld(serverId, worldId, name);
    }

    /** Session writes stay suspended while an explicit cache migration drains the old cache. */
    public boolean migrationInProgress() {
        return migrationInProgress;
    }

    public enum ProfileMigrationStatus {
        READY,
        NOT_CONNECTED,
        COMPANION_REQUIRED,
        SEED_UNKNOWN,
        SEED_MISMATCH,
        SOURCE_IS_TARGET,
        ALREADY_RUNNING
    }

    public record ProfileMigrationPreparation(
        ProfileMigrationStatus status,
        String profileId,
        WorldIdentity source,
        WorldIdentity target
    ) {
        public boolean ready() {
            return status == ProfileMigrationStatus.READY;
        }
    }

    /** Validates an explicit source selection without moving any data. */
    public ProfileMigrationPreparation prepareProfileMigration(final String profileId) {
        if (migrationInProgress) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.ALREADY_RUNNING, profileId, null, null
            );
        }
        if (client == null || client.world == null || client.isInSingleplayer() || serverId == null) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.NOT_CONNECTED, profileId, null, null
            );
        }
        if (!companionWorldIdentityAuthoritative()) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.COMPANION_REQUIRED, profileId, null, null
            );
        }
        final ClientWorldProfile profile = profiles().stream()
            .filter(candidate -> candidate.id().equals(profileId))
            .findFirst()
            .orElse(null);
        if (profile == null) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.NOT_CONNECTED, profileId, null, null
            );
        }
        if (seedHash.isPresent() && !profile.matchesSeed(seedHash.getAsLong())) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.SEED_MISMATCH, profileId, null, null
            );
        }
        // Without a seed hash auxiliary signals cannot prove two sub-servers are the same
        // world; this is an explicit user-selected migration confirmed in the UI.
        final WorldIdentity source = WorldIdentity.multiplayer(address, profile.storageId());
        final WorldIdentity target = companion.resolveWorldIdentity(address).orElse(null);
        if (target == null) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.COMPANION_REQUIRED, profileId, null, null
            );
        }
        if (source.equals(target)) {
            return new ProfileMigrationPreparation(
                ProfileMigrationStatus.SOURCE_IS_TARGET, profileId, source, target
            );
        }
        migrationInProgress = true;
        return new ProfileMigrationPreparation(
            ProfileMigrationStatus.READY, profileId, source, target
        );
    }

    /** Executes a previously validated, user-confirmed cache migration on the map IO executor. */
    public CompletableFuture<MapCacheMigration.Result> executeProfileMigration(
        final ProfileMigrationPreparation preparation
    ) {
        if (preparation == null || !preparation.ready()) {
            throw new IllegalArgumentException("profile migration was not prepared");
        }
        try {
            return CompletableFuture.supplyAsync(
                () -> MapCacheMigration.merge(
                    cacheRoot, preparation.source(), preparation.target(), ConfluxMapMod.LOGGER
                ),
                io
            ).whenComplete((ignored, error) -> migrationInProgress = false);
        } catch (final RuntimeException error) {
            migrationInProgress = false;
            throw error;
        }
    }

    /** Storage identity owned by one profile shown in the current server's profile manager. */
    public WorldIdentity worldIdentity(final ClientWorldProfile profile) {
        requireConnection();
        if (profiles().stream().noneMatch(candidate -> candidate.id().equals(profile.id()))) {
            throw new IllegalArgumentException("profile does not belong to the current server");
        }
        return WorldIdentity.multiplayer(address, profile.storageId());
    }

    public Optional<ClientWorldProfile> currentProfile() {
        return resolution.state() == ClientWorldResolution.State.RESOLVED
            ? Optional.of(resolution.profile())
            : Optional.empty();
    }

    public void select(final String profileId) {
        requireConnection();
        final boolean viaVelocity = pendingVelocityServerName != null;
        resolution = !viaVelocity
            ? resolver.select(serverId, profileId, observation())
            : resolver.selectVelocityServer(
                serverId, profileId, pendingVelocityServerName, observation()
            );
        pendingVelocityServerName = null;
        lockProfile(resolution.profile(), viaVelocity);
        observationGeneration++;
    }

    public void createAndSelect(final String displayName) {
        requireConnection();
        final boolean viaVelocity = pendingVelocityServerName != null;
        resolution = resolver.createAndSelect(serverId, displayName, observation());
        if (viaVelocity) {
            resolution = resolver.selectVelocityServer(
                serverId, resolution.profile().id(), pendingVelocityServerName, observation()
            );
            pendingVelocityServerName = null;
        }
        lockProfile(resolution.profile(), viaVelocity);
        observationGeneration++;
    }

    public void rename(final String profileId, final String displayName) {
        requireConnection();
        resolver.rename(serverId, profileId, displayName);
    }

    public void clearBindings(final String profileId) {
        requireConnection();
        resolver.clearBindings(serverId, profileId);
        pendingVelocityServerName = null;
        if (currentProfile().map(ClientWorldProfile::id).filter(profileId::equals).isPresent()) {
            clearProfileLock();
            resolution = ClientWorldResolution.ambiguous();
            terrainAttempted = false;
            ambiguityNotified = false;
            observationGeneration++;
            notifyAmbiguity();
        }
    }

    /** Removes one client-owned profile; optionally deletes its world-scoped data on the IO executor. */
    public boolean deleteProfile(final String profileId, final boolean deleteData) {
        Objects.requireNonNull(profileId, "profileId");
        if (serverId == null || address == null || migrationInProgress) {
            return false;
        }
        final ClientWorldProfile profile = profileById(profileId);
        if (profile == null) {
            return false;
        }
        final WorldIdentity identity = WorldIdentity.multiplayer(address, profile.storageId());
        if (isActiveProfile(profileId, identity)) {
            endActiveSession();
        }
        final boolean removed = resolver.delete(serverId, profileId);
        if (removed && deleteData) {
            final ClientStoreRoots roots = storeRoots();
            submitWorldDataCleanup(() -> WorldDataCleaner.deleteWorld(roots, identity));
        }
        return removed;
    }

    /** Cached dimensions of one local profile among known candidates plus any custom dimension folders on disk. */
    public List<DimensionId> cachedDimensions(final String profileId, final List<DimensionId> candidates) {
        if (serverId == null || address == null) {
            return List.of();
        }
        final ClientWorldProfile profile = profileById(profileId);
        if (profile == null) {
            return List.of();
        }
        final Path worldRoot = cacheRoot.resolve(serverId).resolve(profile.storageId());
        if (!Files.isDirectory(worldRoot)) {
            return List.of();
        }
        final List<DimensionId> cached = new ArrayList<>();
        final java.util.Set<String> matchedFolders = new java.util.HashSet<>();
        if (candidates != null) {
            for (final DimensionId candidate : candidates) {
                if (candidate != null && Files.isDirectory(worldRoot.resolve(candidate.fileName()))
                    && !cached.contains(candidate)) {
                    cached.add(candidate);
                    matchedFolders.add(candidate.fileName());
                }
            }
        }
        try (java.util.stream.Stream<Path> dirs = Files.list(worldRoot)) {
            for (final Path dir : dirs.toList()) {
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                final String folder = dir.getFileName().toString();
                if (matchedFolders.contains(folder)) {
                    continue;
                }
                final int sep = folder.indexOf('_');
                if (sep > 0 && sep < folder.length() - 1) {
                    final DimensionId discovered = DimensionId.of(
                        folder.substring(0, sep), folder.substring(sep + 1)
                    );
                    if (discovered.fileName().equals(folder) && !cached.contains(discovered)) {
                        cached.add(discovered);
                        matchedFolders.add(folder);
                    }
                }
            }
        } catch (final IOException ignored) {
            // Best-effort discovery of custom dimension folders.
        }
        return cached;
    }

    /** Clears one dimension's cached terrain, predictions and structure index for a local profile. */
    public boolean clearDimension(final String profileId, final DimensionId dimension) {
        return clearDimensionAsync(profileId, dimension).getNow(Boolean.TRUE);
    }

    /**
     * Async variant of {@link #clearDimension} so callers can refresh UI after disk cleanup
     * completes. Ends the active session whenever the target belongs to the active world so
     * in-memory caches (including {@code CorrectionStore}) do not re-flush cleared dimensions.
     */
    public CompletableFuture<Boolean> clearDimensionAsync(
        final String profileId,
        final DimensionId dimension
    ) {
        Objects.requireNonNull(profileId, "profileId");
        Objects.requireNonNull(dimension, "dimension");
        if (serverId == null || address == null || migrationInProgress) {
            return CompletableFuture.completedFuture(false);
        }
        final ClientWorldProfile profile = profileById(profileId);
        if (profile == null) {
            return CompletableFuture.completedFuture(false);
        }
        final WorldIdentity identity = WorldIdentity.multiplayer(address, profile.storageId());
        if (isActiveProfile(profileId, identity) || isLiveSessionDimension(identity, dimension)) {
            endActiveSession();
        }
        final ClientStoreRoots roots = storeRoots();
        migrationInProgress = true;
        final CompletableFuture<Boolean> completion = new CompletableFuture<>();
        try {
            CompletableFuture.supplyAsync(() -> WorldDataCleaner.clearDimension(roots, identity, dimension), io)
                .whenComplete((result, error) -> {
                    migrationInProgress = false;
                    completion.complete(error == null && Boolean.TRUE.equals(result));
                });
        } catch (final RuntimeException error) {
            migrationInProgress = false;
            ConfluxMapMod.LOGGER.warn("Could not schedule dimension cache cleanup", error);
            completion.complete(false);
        }
        return completion;
    }

    public enum ProfileMergeStatus {
        APPLIED,
        NOT_CONNECTED,
        SOURCE_NOT_FOUND,
        TARGET_NOT_FOUND,
        SOURCE_IS_TARGET,
        ALREADY_RUNNING,
        FAILED
    }

    public record ProfileMergeResult(
        ProfileMergeStatus status,
        int copiedRegions,
        int mergedRegions,
        int migratedChunks,
        int migratedWaypoints,
        int migratedAnnotations,
        String error
    ) {
        public boolean applied() {
            return status == ProfileMergeStatus.APPLIED;
        }
    }

    /**
     * Merges one local client profile's map cache, waypoints and annotations into another local
     * profile, then removes the source record and its world-scoped data.
     */
    public CompletableFuture<ProfileMergeResult> mergeProfiles(
        final String sourceProfileId,
        final String targetProfileId
    ) {
        Objects.requireNonNull(sourceProfileId, "sourceProfileId");
        Objects.requireNonNull(targetProfileId, "targetProfileId");
        if (serverId == null || address == null) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.NOT_CONNECTED));
        }
        if (migrationInProgress) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.ALREADY_RUNNING));
        }
        if (sourceProfileId.equals(targetProfileId)) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.SOURCE_IS_TARGET));
        }
        final ClientWorldProfile sourceProfile = profileById(sourceProfileId);
        if (sourceProfile == null) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.SOURCE_NOT_FOUND));
        }
        final ClientWorldProfile targetProfile = profileById(targetProfileId);
        if (targetProfile == null) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.TARGET_NOT_FOUND));
        }
        final String boundServerId = serverId;
        final String boundAddress = address;
        final WorldIdentity source = WorldIdentity.multiplayer(boundAddress, sourceProfile.storageId());
        final WorldIdentity target = WorldIdentity.multiplayer(boundAddress, targetProfile.storageId());
        if (source.equals(target)) {
            return CompletableFuture.completedFuture(profileMergeResult(ProfileMergeStatus.SOURCE_IS_TARGET));
        }
        final boolean sourceActive = isActiveProfile(sourceProfileId, source);
        final boolean targetActive = isActiveProfile(targetProfileId, target);
        if (sourceActive || targetActive) {
            endActiveSession();
        }
        migrationInProgress = true;
        final ClientStoreRoots roots = storeRoots();
        final ConfluxMapClient app = ConfluxMapClient.get();
        final MapScreenshotIndex liveScreenshotIndex = app == null ? null : app.mapScreenshotIndex();
        final CompletableFuture<ProfileMergeResult> completion = new CompletableFuture<>();
        try {
            CompletableFuture.supplyAsync(
                    () -> mergePrimaryDataOnIo(roots, source, target, liveScreenshotIndex == null), io
                )
                .thenCompose(partial -> {
                    if (partial.error() != null || liveScreenshotIndex == null) {
                        return CompletableFuture.completedFuture(partial);
                    }
                    return liveScreenshotIndex.mergeWorldAsync(source, target)
                        .handle((ignored, error) -> error == null ? partial : partial.withError(error.toString()));
                })
                .thenApplyAsync(partial -> finalizeProfileMergeOnIo(roots, source, target, partial), io)
                .whenComplete((result, error) -> {
                    final ProfileMergeResult finalResult = error != null
                        ? profileMergeResult(ProfileMergeStatus.FAILED, error.toString())
                        : (result == null ? profileMergeResult(ProfileMergeStatus.FAILED) : result);
                    final Runnable finish = () -> {
                        migrationInProgress = false;
                        if (finalResult.applied()) {
                            resolver.delete(boundServerId, sourceProfileId);
                        }
                        if (boundServerId.equals(serverId) && boundAddress.equals(address)) {
                            final String restoreId = finalResult.applied()
                                ? ((sourceActive || targetActive) ? targetProfileId : null)
                                : ((sourceActive || targetActive)
                                    ? (sourceActive ? sourceProfileId : targetProfileId) : null);
                            if (restoreId != null && profileById(restoreId) != null) {
                                try {
                                    select(restoreId);
                                } catch (final RuntimeException ignored) {
                                    // The next resolve pass retries if the connection is in flux.
                                }
                            }
                        }
                        completion.complete(finalResult);
                    };
                    if (client != null) {
                        try {
                            client.execute(finish);
                            return;
                        } catch (final RuntimeException ignored) {
                            // Fall back to completing on this thread if the client is shutting down.
                        }
                    }
                    finish.run();
                });
        } catch (final RuntimeException error) {
            migrationInProgress = false;
            completion.complete(profileMergeResult(ProfileMergeStatus.FAILED, error.toString()));
        }
        return completion;
    }

    private record PartialProfileMerge(
        MapCacheMigration.Result cache,
        int migratedWaypoints,
        int migratedAnnotations,
        String error
    ) {
        PartialProfileMerge withError(final String nextError) {
            return new PartialProfileMerge(cache, migratedWaypoints, migratedAnnotations, nextError);
        }
    }

    private PartialProfileMerge mergePrimaryDataOnIo(
        final ClientStoreRoots roots,
        final WorldIdentity source,
        final WorldIdentity target,
        final boolean mergeScreenshotFile
    ) {
        final MapCacheMigration.Result cache = MapCacheMigration.merge(
            roots.cacheRoot(), source, target, ConfluxMapMod.LOGGER
        );
        if (cache.status() == MapCacheMigration.Status.FAILED) {
            return new PartialProfileMerge(cache, 0, 0, "map cache merge failed");
        }
        int migratedWaypoints = 0;
        int migratedAnnotations = 0;
        try {
            migratedWaypoints = mergeWaypointFiles(
                WorldStorageMigration.file(roots.waypointRoot(), source, ".json", ConfluxMapMod.LOGGER),
                WorldStorageMigration.file(roots.waypointRoot(), target, ".json", ConfluxMapMod.LOGGER)
            );
            WaypointLibraryService.mergeFiles(
                WorldStorageMigration.file(roots.waypointLibraryRoot(), source, ".json", ConfluxMapMod.LOGGER),
                WorldStorageMigration.file(roots.waypointLibraryRoot(), target, ".json", ConfluxMapMod.LOGGER),
                ConfluxMapMod.LOGGER
            );
            WaypointMediaService.mergeWorlds(
                roots.confluxRoot().resolve("waypoint-media"), source, target
            );
            if (mergeScreenshotFile) {
                MapScreenshotIndex.mergeWorldFiles(
                    roots.confluxRoot().resolve("map-screenshots.json"), source, target
                );
            }
            mergePortalFiles(
                WorldStorageMigration.file(roots.portalRoot(), source, ".json", ConfluxMapMod.LOGGER),
                WorldStorageMigration.file(roots.portalRoot(), target, ".json", ConfluxMapMod.LOGGER)
            );
            TravelStore.mergeFiles(
                WorldStorageMigration.file(roots.travelRoot(), source, ".json", ConfluxMapMod.LOGGER),
                WorldStorageMigration.file(roots.travelRoot(), target, ".json", ConfluxMapMod.LOGGER),
                ConfluxMapMod.LOGGER
            );
            migratedAnnotations = mergeAnnotationFiles(
                WorldStorageMigration.file(roots.annotationRoot(), source, ".json", ConfluxMapMod.LOGGER),
                WorldStorageMigration.file(roots.annotationRoot(), target, ".json", ConfluxMapMod.LOGGER)
            );
            return new PartialProfileMerge(cache, migratedWaypoints, migratedAnnotations, null);
        } catch (final IOException | RuntimeException error) {
            ConfluxMapMod.LOGGER.warn(
                "Could not merge local profile data from {} to {}", source, target, error
            );
            return new PartialProfileMerge(cache, migratedWaypoints, migratedAnnotations, error.toString());
        }
    }

    private ProfileMergeResult finalizeProfileMergeOnIo(
        final ClientStoreRoots roots,
        final WorldIdentity source,
        final WorldIdentity target,
        final PartialProfileMerge partial
    ) {
        final MapCacheMigration.Result cache = partial.cache();
        if (partial.error() != null) {
            return new ProfileMergeResult(
                ProfileMergeStatus.FAILED, cache.copiedRegions(), cache.mergedRegions(),
                cache.migratedChunks(), partial.migratedWaypoints(), partial.migratedAnnotations(),
                partial.error()
            );
        }
        try {
            // Move snapshots only after all fallible JSON/media/screenshot merges succeed so a
            // failure leaves source snapshots intact.
            WorldDataCleaner.mergeSnapshots(roots.snapshotsRoot(), source, target);
        } catch (final IOException | RuntimeException error) {
            ConfluxMapMod.LOGGER.warn(
                "Could not merge local profile snapshots from {} to {}", source, target, error
            );
            return new ProfileMergeResult(
                ProfileMergeStatus.FAILED, cache.copiedRegions(), cache.mergedRegions(),
                cache.migratedChunks(), partial.migratedWaypoints(), partial.migratedAnnotations(),
                error.toString()
            );
        }
        final boolean cleaned = WorldDataCleaner.deleteWorld(roots, source);
        return new ProfileMergeResult(
            ProfileMergeStatus.APPLIED, cache.copiedRegions(), cache.mergedRegions(),
            cache.migratedChunks(), partial.migratedWaypoints(), partial.migratedAnnotations(),
            cleaned ? null : "source data cleanup incomplete"
        );
    }

    private static int mergeWaypointFiles(final Path sourceFile, final Path targetFile)
        throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            return 0;
        }
        final WaypointStore.State sourceState = WaypointIo.loadStateStrict(sourceFile, ConfluxMapMod.LOGGER);
        if (!sourceState.persistenceWritable()) {
            throw new IOException("source waypoint file is read-only");
        }
        final WaypointStore.State targetState = Files.isRegularFile(targetFile)
            ? WaypointIo.loadStateStrict(targetFile, ConfluxMapMod.LOGGER)
            : new WaypointStore.State(List.of(), List.of());
        if (!targetState.persistenceWritable()) {
            throw new IOException("target waypoint file is read-only");
        }
        // Put source sets before target sets so WaypointStore.State keeps target's collapsed flags.
        final List<WaypointSet> sets = new ArrayList<>(sourceState.sets());
        sets.addAll(targetState.sets());
        final Map<UUID, Waypoint> byId = new LinkedHashMap<>();
        for (final Waypoint waypoint : targetState.waypoints()) {
            byId.put(waypoint.id, waypoint);
        }
        int migrated = 0;
        for (final Waypoint waypoint : sourceState.waypoints()) {
            if (byId.putIfAbsent(waypoint.id, waypoint.copy()) == null) {
                migrated++;
            }
        }
        if (!WaypointIo.save(
            targetFile, new WaypointStore.State(sets, List.copyOf(byId.values())), ConfluxMapMod.LOGGER
        )) {
            throw new IOException("could not write merged waypoint file " + targetFile);
        }
        return migrated;
    }

    private static int mergeAnnotationFiles(final Path sourceFile, final Path targetFile)
        throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            return 0;
        }
        final AnnotationStore.State sourceState = AnnotationIo.loadStrict(sourceFile, ConfluxMapMod.LOGGER);
        if (!sourceState.persistenceWritable()) {
            throw new IOException("source annotation file is read-only");
        }
        final AnnotationStore.State targetState = Files.isRegularFile(targetFile)
            ? AnnotationIo.loadStrict(targetFile, ConfluxMapMod.LOGGER)
            : new AnnotationStore.State(List.of());
        if (!targetState.persistenceWritable()) {
            throw new IOException("target annotation file is read-only");
        }
        final Map<UUID, Annotation> byId = new LinkedHashMap<>();
        for (final Annotation annotation : targetState.annotations()) {
            byId.put(annotation.id(), annotation);
        }
        int migrated = 0;
        for (final Annotation annotation : sourceState.annotations()) {
            if (byId.putIfAbsent(annotation.id(), annotation) == null) {
                migrated++;
            }
        }
        if (migrated > 0 && !AnnotationIo.save(
            targetFile, new AnnotationStore.State(List.copyOf(byId.values())), ConfluxMapMod.LOGGER
        )) {
            throw new IOException("could not write merged annotation file " + targetFile);
        }
        return migrated;
    }

    private static void mergePortalFiles(final Path sourceFile, final Path targetFile)
        throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            return;
        }
        final PortalIo.LoadResult sourceState = PortalIo.loadStateStrict(sourceFile, ConfluxMapMod.LOGGER);
        if (!sourceState.persistenceWritable()) {
            throw new IOException("source portal file is read-only");
        }
        final PortalIo.LoadResult targetState = Files.isRegularFile(targetFile)
            ? PortalIo.loadStateStrict(targetFile, ConfluxMapMod.LOGGER)
            : new PortalIo.LoadResult(Map.of(), true);
        if (!targetState.persistenceWritable()) {
            throw new IOException("target portal file is read-only");
        }
        final PortalRegistry merged = new PortalRegistry();
        merged.load(sourceState.markers());
        for (final List<PortalMarker> markers : targetState.markers().values()) {
            for (final PortalMarker marker : markers) {
                merged.apply(marker);
            }
        }
        if (!PortalIo.save(targetFile, merged.snapshot(), ConfluxMapMod.LOGGER)) {
            throw new IOException("could not write merged portal file " + targetFile);
        }
    }

    private ClientWorldProfile profileById(final String profileId) {
        if (serverId == null) {
            return null;
        }
        return resolver.profiles(serverId).stream()
            .filter(profile -> profile.id().equals(profileId))
            .findFirst()
            .orElse(null);
    }

    private boolean isActiveProfile(final String profileId, final WorldIdentity identity) {
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (app != null) {
            final SessionGuard.Session session = app.sessionGuard().current();
            if (session.active()) {
                return session.world().equals(identity);
            }
        }
        if (profileId.equals(lockedProfileId)) {
            return true;
        }
        return resolution.state() == ClientWorldResolution.State.RESOLVED
            && resolution.profile().id().equals(profileId);
    }

    private boolean isLiveSessionDimension(final WorldIdentity identity, final DimensionId dimension) {
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (app == null) {
            return false;
        }
        final SessionGuard.Session session = app.sessionGuard().current();
        return session.active() && session.world().equals(identity)
            && session.dimension().equals(dimension);
    }

    private void endActiveSession() {
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (app != null) {
            app.sessionTracker().endSession();
        }
        clearProfileLock();
        if (resolution.state() == ClientWorldResolution.State.RESOLVED) {
            resolution = ClientWorldResolution.collecting();
        }
        pendingVelocityServerName = null;
        observationGeneration++;
    }

    /**
     * Runs a world-data cleanup on the IO executor while holding the migration gate so the
     * session tracker cannot restart a session against the directory before cleanup finishes.
     * The gate is cleared in {@code whenComplete} for success, failure and cancellation alike.
     */
    private boolean submitWorldDataCleanup(final Runnable task) {
        migrationInProgress = true;
        try {
            CompletableFuture.runAsync(task, io).whenComplete((ignored, error) -> migrationInProgress = false);
            return true;
        } catch (final RuntimeException error) {
            migrationInProgress = false;
            ConfluxMapMod.LOGGER.warn("Could not schedule world data cleanup", error);
            return false;
        }
    }

    private ClientStoreRoots storeRoots() {
        final Path normalized = cacheRoot.toAbsolutePath().normalize();
        final Path root = normalized.getParent() == null ? normalized : normalized.getParent();
        return ClientStoreRoots.under(root, cacheRoot);
    }

    private static ProfileMergeResult profileMergeResult(final ProfileMergeStatus status) {
        return profileMergeResult(status, null);
    }

    private static ProfileMergeResult profileMergeResult(
        final ProfileMergeStatus status,
        final String error
    ) {
        return new ProfileMergeResult(status, 0, 0, 0, 0, 0, error);
    }

    private void tickSignals() {
        clientTick++;
        if (client.world == null || client.player == null || client.getNetworkHandler() == null || client.isInSingleplayer()) {
            return;
        }
        if (++signalTicks < SIGNAL_REFRESH_TICKS) {
            return;
        }
        signalTicks = 0;
        if (awaitingSpawnPos) {
            // Vanilla dimension changes do not always send a new PlayerSpawnPositionS2CPacket;
            // once the initial post-respawn window elapses, treat later updates as mid-session
            // /setworldspawn changes rather than expected respawn packets.
            awaitingSpawnPos = false;
            pendingCrossDimensionSpawn = false;
        }
        final Map<String, String> observed = collectSignals();
        observeSignals(observed);
    }

    /** Applies one completed client-signal sample without changing an already locked visit. */
    void observeSignals(final Map<String, String> observed) {
        if (observed.equals(signals)) {
            return;
        }
        signals = observed;
        terrainAttempted = false;
        observationGeneration++;
        if (serverId == null || companionWorldIdentityAuthoritative() || currentSessionIgnored) {
            return;
        }
        advanceResolution(true);
        notifyAmbiguity();
        tryTerrainMatch();
    }

    /**
     * Single driver of the client fallback machine, shared by the tracker resolve and the
     * signal refresh. The companion owning the storage identity is decided here once, so no
     * entry can resolve, select, or create profiles beside the server's worlds. A stable-seed
     * lock is only re-selected to learn new signals when {@code refreshStableLock} is set;
     * the per-tick tracker path must skip that to avoid saving on every call.
     */
    private ClientWorldResolution advanceResolution(final boolean refreshStableLock) {
        if (currentSessionIgnored || companionWorldIdentityAuthoritative()) {
            return resolution;
        }
        if (pendingVelocityServerName != null) {
            return resolution;
        }
        if (velocityQuery.blocksFallback() && supportsVelocityServerQuery()) {
            return resolution = ClientWorldResolution.collecting();
        }
        if (serverId != null) {
            if (lockedProfileId != null && (refreshStableLock
                ? lockedMatchesCurrent()
                : resolution.state() != ClientWorldResolution.State.RESOLVED)) {
                resolution = resolver.learn(serverId, lockedProfileId, observation());
            } else if (resolution.state() != ClientWorldResolution.State.RESOLVED) {
                resolution = proxyWorldJoin
                    ? resolver.resolveAfterProxyWorldJoin(
                        serverId, previousSeedHash, previousSpawnPos, observation()
                    )
                    : resolver.resolve(serverId, observation());
            }
            if (resolution.state() == ClientWorldResolution.State.RESOLVED) {
                lockProfile(resolution.profile(), lockedByVelocity);
            }
        }
        return resolution;
    }

    /** Consumes only the response sequence from the currently pending client-issued query. */
    boolean onVelocityServerMessage(
        final Optional<String> velocityServerName,
        final boolean currentServerNotice
    ) {
        final VelocityServerIdentityQuery.Response response = velocityQuery.observe(
            velocityServerName,
            currentServerNotice
        );
        response.match().ifPresent(match -> {
            if (serverId == null || companionWorldIdentityAuthoritative() || currentSessionIgnored) {
                return;
            }
            resolution = resolver.resolveVelocityServer(
                serverId,
                match.serverName(),
                observation(),
                velocityLegacyProfileId,
                match.mayAdoptLegacyProfile()
            );
            pendingVelocityServerName = resolution.state() == ClientWorldResolution.State.RESOLVED
                ? null
                : match.serverName();
            velocityLegacyProfileId = null;
            terrainAttempted = false;
            ambiguityNotified = false;
            observationGeneration++;
            if (resolution.state() == ClientWorldResolution.State.RESOLVED) {
                lockProfile(resolution.profile(), true);
            } else {
                notifyAmbiguity();
                tryTerrainMatch();
            }
        });
        return response.consumed();
    }

    private Map<String, String> collectSignals() {
        final Map<String, String> observed = new LinkedHashMap<>();
        //#if MC>=260100
        //$$ final String brand = client.getConnection().serverBrand();
        //#elseif MC>=12002
        //$$ final String brand = client.getNetworkHandler().getBrand();
        //#else
        final String brand = client.player.getServerBrand();
        //#endif
        if (brand != null && !brand.isBlank()) {
            observed.put("brand", ClientWorldSignalHasher.hash(brand));
        }

        final List<String> commands = MinecraftAccess.rootCommandNames(client);
        if (!commands.isEmpty()) {
            observed.put("commands", ClientWorldSignalHasher.hashSorted(commands));
        }

        final List<String> biomes = Regs.biomes(client.world).getIds().stream()
            .map(Identifier::toString)
            .toList();
        if (!biomes.isEmpty()) {
            observed.put("biomes", ClientWorldSignalHasher.hashSorted(biomes));
        }

        return Map.copyOf(observed);
    }

    private void tryTerrainMatch() {
        final ChunkCaptureService capture = chunkCapture;
        if (terrainAttempted || capture == null
            || serverId == null || resolution.state() != ClientWorldResolution.State.AMBIGUOUS) {
            return;
        }
        final List<ClientWorldProfile> profiles = resolver.profiles(serverId);
        if (profiles.size() < 2 || client == null || client.world == null) {
            return;
        }
        final MapLayer layer = terrainProbeLayer();
        final List<ChunkSnapshot> probes = capture.probeNearest(layer, TerrainFingerprintMatcher.MIN_CHUNKS);
        if (probes.size() < TerrainFingerprintMatcher.MIN_CHUNKS) {
            return;
        }
        terrainAttempted = true;
        final long generation = observationGeneration;
        final String expectedServer = serverId;
        final String dimension = Dimensions.of(client.world).fileName();
        io.execute(() -> {
            final List<TerrainFingerprintMatcher.Candidate> candidates = loadTerrainCandidates(
                expectedServer, dimension, layer, probes, profiles
            );
            final TerrainFingerprintMatcher.Result result = TerrainFingerprintMatcher.match(probes, candidates);
            result.profileId().ifPresent(profileId -> client.execute(() -> {
                if (generation != observationGeneration || !expectedServer.equals(serverId)
                    || resolution.state() != ClientWorldResolution.State.AMBIGUOUS) {
                    return;
                }
                final String velocityName = pendingVelocityServerName;
                resolution = velocityName == null
                    ? resolver.select(serverId, profileId, observation())
                    : resolver.selectVelocityServer(serverId, profileId, velocityName, observation());
                pendingVelocityServerName = null;
                lockProfile(resolution.profile(), velocityName != null);
                observationGeneration++;
                ConfluxMapMod.LOGGER.info(
                    "Matched client world profile {} from cached terrain (score={}, gap={})",
                    profileId, result.bestScore(), result.bestScore() - result.runnerUpScore()
                );
            }));
        });
    }

    private MapLayer terrainProbeLayer() {
        final DimensionLayerPolicy.DimensionKind kind = DimensionLayerPolicy.classify(
            Dimensions.of(client.world),
            client.world.getDimension()
        );
        switch (kind) {
            case HAS_CEILING:
                return MapLayer.NETHER_CEILING;
            case NO_SKY_NO_CEILING:
                return MapLayer.END_SURFACE;
            default:
                return MapLayer.SURFACE;
        }
    }

    private List<TerrainFingerprintMatcher.Candidate> loadTerrainCandidates(
        final String expectedServer,
        final String dimension,
        final MapLayer layer,
        final List<ChunkSnapshot> probes,
        final List<ClientWorldProfile> profiles
    ) {
        final List<TerrainFingerprintMatcher.Candidate> candidates = new ArrayList<>();
        for (final ClientWorldProfile profile : profiles) {
            final Map<TerrainFingerprintMatcher.RegionPos, RegionFileCodec.RegionData> regions = new LinkedHashMap<>();
            for (final ChunkSnapshot probe : probes) {
                final TerrainFingerprintMatcher.RegionPos region = new TerrainFingerprintMatcher.RegionPos(
                    probe.chunkX >> 4, probe.chunkZ >> 4
                );
                if (regions.containsKey(region)) {
                    continue;
                }
                final Path file = cacheRoot.resolve(expectedServer)
                    .resolve(profile.storageId())
                    .resolve(dimension)
                    .resolve(layer.cacheId())
                    .resolve("r." + region.x() + "." + region.z() + ".cfr");
                try (InputStream input = Files.newInputStream(file)) {
                    regions.put(region, RegionFileCodec.decode(
                        input, region.x(), region.z(), layer.type().ordinal()
                    ));
                } catch (final IOException | RegionFileCodec.RegionFileException error) {
                    // Recognition is read-only and best-effort; cache ownership remains with RegionDiskCache.
                    ConfluxMapMod.LOGGER.warn("Skipping unreadable terrain cache file {}", file, error);
                }
            }
            candidates.add(new TerrainFingerprintMatcher.Candidate(profile.id(), regions));
        }
        return candidates;
    }

    private ClientWorldObservation observation() {
        return new ClientWorldObservation(seedHash, signals, currentSpawnPos, currentDimension);
    }

    private void notifyAmbiguity() {
        if (ambiguityNotified || !shouldExposeAmbiguity() || client == null || client.player == null) {
            return;
        }
        ambiguityNotified = true;
        //#if MC>=260100
        //$$ client.player.sendSystemMessage(
        //$$     Texts.translatable(
        //$$         "confluxmap.client_world.ambiguous_chat", openMapKeyDisplayName.get()
        //$$     ).withStyle(ChatFormatting.YELLOW)
        //$$ );
        //#else
        client.player.sendMessage(
            Texts.translatable(
                "confluxmap.client_world.ambiguous_chat", openMapKeyDisplayName.get()
            ).formatted(Formatting.YELLOW),
            false
        );
        //#endif
    }

    private void requireConnection() {
        if (serverId == null) {
            throw new IllegalStateException("not connected to a multiplayer server");
        }
    }

    private void resetObservation() {
        seedHash = OptionalLong.empty();
        previousSeedHash = OptionalLong.empty();
        previousSpawnPos = Optional.empty();
        signals = Map.of();
        resolution = ClientWorldResolution.collecting();
        address = null;
        serverId = null;
        clearProfileLock();
        velocityQuery.disarm();
        velocityLegacyProfileId = null;
        pendingVelocityServerName = null;
        gameJoinObserved = false;
        proxyWorldJoin = false;
        signalTicks = 0;
        terrainAttempted = false;
        ambiguityNotified = false;
        currentSessionIgnored = false;
        currentDimension = DimensionId.OVERWORLD;
        currentSpawnPos = Optional.empty();
        lastConfirmedSpawnPos = Optional.empty();
        awaitingSpawnPos = false;
        pendingCrossDimensionSpawn = false;
        lockedDimension = DimensionId.OVERWORLD;
        observationGeneration++;
    }

    private void onDisconnect(final ClientPlayNetworkHandler handler) {
        client.execute(() -> {
            final ClientPlayNetworkHandler current = client.getNetworkHandler();
            if (current == null || current == handler) {
                resetObservation();
            }
        });
    }

    private void lockProfile(final ClientWorldProfile profile, final boolean viaVelocity) {
        lockedProfileId = profile.id();
        lockedSeedHash = seedHash;
        lockedSpawnPos = currentSpawnPos;
        lockedDimension = currentDimension;
        lockedByVelocity = viaVelocity;
        proxyWorldJoin = false;
    }

    private boolean lockedMatchesCurrent() {
        return lockedSeedHash.equals(seedHash)
            && lockedSpawnPos.equals(currentSpawnPos)
            && lockedDimension.equals(currentDimension);
    }

    private void clearProfileLock() {
        lockedProfileId = null;
        lockedSeedHash = OptionalLong.empty();
        lockedSpawnPos = Optional.empty();
        lockedDimension = DimensionId.OVERWORLD;
        lockedByVelocity = false;
    }

    void observeAddress(final String currentAddress) {
        if (currentAddress.equals(address)) {
            return;
        }
        address = currentAddress;
        serverId = WorldIdentity.multiplayer(currentAddress).serverId();
        clearProfileLock();
        resolution = ClientWorldResolution.collecting();
        terrainAttempted = false;
        ambiguityNotified = false;
        velocityLegacyProfileId = null;
        pendingVelocityServerName = null;
        observationGeneration++;
    }

    private void ensureAddressObserved() {
        if (client != null && client.world != null && !client.isInSingleplayer()) {
            observeAddress(canonicalAddress(resolveAddress(client)));
        }
    }

    /**
     * Keeps this service's server namespace identical to the session's. The session tracker hands
     * an already-resolved address to {@link #resolve(String)}; the paths that read the client
     * directly resolve it here.
     */
    private String canonicalAddress(final String rawAddress) {
        return aliases == null
            ? rawAddress
            : aliases.resolve(
                rawAddress, companion.companionInstanceId(), companion.companionWorldId()
            ).canonicalId();
    }

    private static String resolveAddress(final MinecraftClient client) {
        final ServerInfo server = client.getCurrentServerEntry();
        if (server != null) {
            return server.address;
        }
        if (client.getNetworkHandler() != null && client.getNetworkHandler().getConnection() != null) {
            return client.getNetworkHandler().getConnection().getAddress().toString();
        }
        return "unknown";
    }

    private boolean shouldAwaitVelocityIdentity() {
        if (companion.state() == CompanionSession.State.ACTIVE) {
            velocityQuery.disarm();
            velocityLegacyProfileId = null;
            return false;
        }
        if (velocityQuery.ready()) {
            velocityLegacyProfileId = velocityQuery.mayAdoptLegacyProfile()
                && resolution.state() == ClientWorldResolution.State.RESOLVED
                ? resolution.profile().id()
                : null;
        }
        return velocityQuery.shouldAwait(
            clientTick,
            supportsVelocityServerQuery(),
            () -> MinecraftAccess.sendCommand(client, "server")
        );
    }

    private boolean supportsVelocityServerQuery() {
        if (client == null || client.player == null || client.getNetworkHandler() == null) {
            return false;
        }
        //#if MC>=260100
        //$$ final String brand = client.getConnection().serverBrand();
        //#elseif MC>=12002
        //$$ final String brand = client.getNetworkHandler().getBrand();
        //#else
        final String brand = client.player.getServerBrand();
        //#endif
        final boolean hasServerCommand = MinecraftAccess.canSendCommand(client, "server");
        return brand != null && brand.toLowerCase(Locale.ROOT).contains("velocity") && hasServerCommand;
    }
}
