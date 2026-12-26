package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.predict.QuadrantLayout;
import cn.net.rms.confluxmap.core.store.ServerInstanceIdStore;
import cn.net.rms.confluxmap.core.update.GithubReleaseFetcher;
import cn.net.rms.confluxmap.core.update.UpdateCheckService;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import cn.net.rms.confluxmap.server.shared.SharedWaypointIo;
import cn.net.rms.confluxmap.server.shared.SharedWaypointNetworking;
import cn.net.rms.confluxmap.server.shared.SharedWaypointService;
import cn.net.rms.confluxmap.server.shared.SharedWaypointStore;
import cn.net.rms.confluxmap.server.shared.SharedWaypointValidator;
import cn.net.rms.confluxmap.server.PlayerPositionBroadcastGate;
import cn.net.rms.confluxmap.server.web.ServerConfigControl;
import cn.net.rms.confluxmap.server.web.WebMapServer;
import cn.net.rms.confluxmap.server.web.WebMapPrivacyStore;
import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;

/**
 * Top-level companion service, owned by {@code ConfluxMapMod}'s {@code main} entrypoint so the
 * same jar serves dedicated and integrated servers. It owns the handshake, summary service, and
 * per-player correction budgets for the {@code confluxmap:map_sync} channel.
 *
 * <p>State is started/stopped on {@link ServerLifecycleEvents#SERVER_STARTED} / {@link
 * ServerLifecycleEvents#SERVER_STOPPING}. Dedicated servers activate immediately; integrated
 * servers stay inert until the world is published to LAN. The global Fabric-API receivers remain
 * registered so a running singleplayer world can activate without restarting.
 */
public final class ConfluxMapCompanion {
    private final ServerConfigIo configIo;
    private final WorldIds worldIds;
    private final ServerNetworking networking;
    private final SharedWaypointNetworking sharedWaypointNetworking;
    private final UpdateCheckService updateCheck;
    private final CompanionRuntimeState runtime = new CompanionRuntimeState();
    private volatile ServerConfig config;
    private volatile UUID instanceId;
    private volatile RegionSummaryService summaries;
    private volatile DatapackLangService datapackLangs;
    private final ChunkTimingService chunkTimings = new ChunkTimingService();
    private volatile ChunkLoadStateService chunkLoadStates;

    public ChunkTimingService chunkTimings() {
        return chunkTimings;
    }

    private volatile SharedWaypointService sharedWaypoints;
    private record LocalLoadStates(MinecraftServer server,
        java.util.List<cn.net.rms.confluxmap.core.model.DimensionId> dimensions) {}
    private volatile LocalLoadStates localLoadStates;
    private volatile WebMapServer webMap;
    private volatile FabricWebMapBackend webMapBackend;
    private int webPlayerTicks;
    private volatile WebMapPrivacyStore webMapPrivacy;
    /** Snapshot of quadra-gen's per-dimension quadrant layouts for this server lifetime. */
    private volatile Map<DimensionId, QuadrantLayout> quadraLayouts = Map.of();
    private final PlayerPositionBroadcastGate playerPositionBroadcast =
        new PlayerPositionBroadcastGate();
    private final cn.net.rms.confluxmap.server.web.WebMapPacketRateLimiter webMapPacketRateLimiter =
        new cn.net.rms.confluxmap.server.web.WebMapPacketRateLimiter();

    public ConfluxMapCompanion(final ServerConfigIo configIo) {
        this.configIo = configIo;
        this.worldIds = new WorldIds();
        this.config = new ServerConfig();
        this.networking = new ServerNetworking(this);
        this.sharedWaypointNetworking = new SharedWaypointNetworking(this);
        this.updateCheck = new UpdateCheckService(
            ConfluxMapMod.getVersion(),
            GithubReleaseFetcher.confluxMapReleases(ConfluxMapMod.getVersion()),
            ConfluxMapMod.LOGGER
        );
    }

    public void initialize() {
        // Fabric global receivers and command callbacks outlive individual integrated worlds.
        networking.register();
        sharedWaypointNetworking.register();
        ConfluxMapCommands.register(this);
        cn.net.rms.confluxmap.compat.PlayNetworking.registerServer(cn.net.rms.confluxmap.compat.Ids.of("confluxmap:webmap_v1"), (server,player,payload) -> {
            FabricWebMapBackend current=webMapBackend;
            if (payload.length < 2 || payload.length > 16000
                || !webMapPacketRateLimiter.allow(player.getUuid())) return;
            server.execute(() -> {
                if (server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
                FabricWebMapBackend backend = webMapBackend;
                java.util.function.Consumer<byte[]> reply = data -> sendWebMapPacket(player, data);
                java.util.function.BooleanSupplier operator =
                    () -> cn.net.rms.confluxmap.compat.ServerAccess.hasPermission(player, 2);
                //#if MC>=12000
                //$$ final var owner = server.isDedicated() ? null : server.getHostProfile();
                //#if MC>=12109
                //$$ final UUID ownerId = owner == null ? null : owner.id();
                //#else
                //$$ final UUID ownerId = owner == null ? null : owner.getId();
                //#endif
                //#else
                // Older integrated servers only know the owner's name. Verify the local connection too.
                final UUID ownerId = !server.isDedicated() && player.networkHandler.connection.isLocal()
                    && server.isHost(player.getGameProfile()) ? player.getUuid() : null;
                //#endif
                if (ServerConfigControl.handleLive(
                    payload, config, ServerConfigControl.Actor.of(ownerId, player.getUuid(), operator.getAsBoolean()),
                    key -> saveRuntimeSetting(server, key), key -> applyRuntimeSetting(server, key), reply
                )) return;
                if (backend != null && backend == current) backend.features().handle(
                    player.getUuid(), cn.net.rms.confluxmap.compat.ServerAccess.playerName(player),
                    operator, () -> webMapBackend == backend && server.getPlayerManager().getPlayer(player.getUuid()) == player,
                    payload, reply, notice -> notifyImageOperators(server, notice)
                );
            });
        });
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((handler,server)->{
            final UUID playerId = handler.getPlayer().getUuid();
            webMapPacketRateLimiter.disconnect(playerId);
            FabricWebMapBackend b=webMapBackend;if(b!=null)b.features().disconnect(playerId);
        });
        //#if MC>=12000
        //$$ net.fabricmc.fabric.api.message.v1.ServerMessageEvents.CHAT_MESSAGE.register((message,sender,params) -> {
        //$$     FabricWebMapBackend b=webMapBackend;if(b!=null)b.gameChat(sender,message.getContent().getString());
        //$$ });
        //#endif
        ServerLifecycleEvents.SERVER_STARTING.register(this::onServerStarting);
        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);
        ServerLifecycleEvents.SERVER_STOPPED.register(this::onServerStopped);
        ServerTickEvents.START_SERVER_TICK.register(this::onServerTickStart);
        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
        //#if MC>=260100
        //$$ ServerChunkEvents.CHUNK_LOAD.register((world, chunk, generated) -> {
        //#else
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
        //#endif
            final RegionSummaryService current = summaries;
            if (current != null) {
                current.onChunkLoad(world, chunk);
            }
            final ChunkLoadStateService loadStates = chunkLoadStates;
            if (loadStates != null) {
                loadStates.onChunkLoad(world, chunk);
            }
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            final RegionSummaryService current = summaries;
            if (current != null) {
                current.onChunkUnload(world, chunk);
            }
            final ChunkLoadStateService loadStates = chunkLoadStates;
            if (loadStates != null) {
                loadStates.onChunkUnload(world, chunk);
            }
        });
        ConfluxMapMod.LOGGER.info("[ConfluxMap] companion initialized");
    }

    private void onServerTickStart(final MinecraftServer server) {
        chunkTimings.beginTick();
    }

    private void onServerTick(final MinecraftServer server) {
        activateIfNeeded(server);
        chunkTimings.tick();
        final RegionSummaryService current = summaries;
        if (current != null && isEnabled()) {
            current.tick(server);
        }
        final ChunkLoadStateService loadStates = chunkLoadStates;
        if (loadStates != null && (!server.isDedicated() || chunkLoadStatesEnabled())) {
            loadStates.tick(server);
        }
        if (playerPositionBroadcast.tick(isEnabled() && config.allowEntityRadar)) {
            networking.broadcastPlayerPositions(server);
        }
        final FabricWebMapBackend currentWebBackend = webMapBackend;
        if (currentWebBackend != null
            && ++webPlayerTicks >= 40) {
            webPlayerTicks = 0;
            currentWebBackend.updatePlayers();
        }
    }

    private void onServerStarting(final MinecraftServer server) {
        chunkTimings.clear();
        ServerChunkDirtyHandler.bind(null);
        config = configIo.load(server.isDedicated());
        if (server.isDedicated()) {
            GpuBackend.configure(config.predictionBackend);
        }
        runtime.deactivate();
        summaries = null;
        quadraLayouts = Map.of();
        // Capture spawn chunks before the companion activates on SERVER_STARTED or LAN publish.
        // A paused dedicated server tracks positions only so a live enable can sample spawn chunks.
        chunkLoadStates = !server.isDedicated() || config.enabled
            ? new ChunkLoadStateService(!server.isDedicated() || config.shareChunkLoadState)
            : new ChunkLoadStateService(false);
        sharedWaypoints = null;
        webMap = null;
        webMapBackend = null;
        webMapPrivacy = null;
    }

    private void onServerStarted(final MinecraftServer server) {
        if (!server.isDedicated()) {
            final var dimensions = new java.util.ArrayList<cn.net.rms.confluxmap.core.model.DimensionId>();
            for (final var world : server.getWorlds()) {
                dimensions.add(Dimensions.of(world));
            }
            localLoadStates = new LocalLoadStates(server, java.util.List.copyOf(dimensions));
        }
        // Console-only notice, dedicated servers only: on an integrated server the client
        // entrypoint already runs its own check and notifies in-game.
        checkForUpdates(server);
        if (!config.enabled) {
            ConfluxMapMod.LOGGER.info("[ConfluxMap] companion disabled by server.json (enabled=false); no HELLO replies");
            return;
        }
        activateIfNeeded(server);
        if (!runtime.isActive()) {
            ConfluxMapMod.LOGGER.info(
                "[ConfluxMap] companion inactive in local singleplayer; publishing to LAN will activate it"
            );
        }
    }

    private void checkForUpdates(final MinecraftServer server) {
        if (server.isDedicated() && config.checkForUpdates) {
            updateCheck.checkAsync(info -> {
                if (config.checkForUpdates) ConfluxMapMod.LOGGER.warn(
                    "Conflux Map {} is available (installed {}). Download: {}",
                    info.latestVersion(), info.currentVersion(), info.releaseUrl()
                );
            });
        }
    }

    private void stopWebMap() {
        final WebMapServer currentWebMap = webMap;
        webMap = null;
        webMapBackend = null;
        if (currentWebMap != null) {
            currentWebMap.close();
        }
    }

    private void onServerStopping(final MinecraftServer server) {
        try {
            stopWebMap();
            webMapPrivacy = null;
            final ChunkLoadStateService loadStates = chunkLoadStates;
            if (loadStates != null) {
                loadStates.clear();
            }
            sharedWaypointNetworking.onServerStopping();
            if (!runtime.isActive()) {
                return;
            }
            final RegionSummaryService current = summaries;
            if (current != null) {
                current.prepareStop();
            }
            sharedWaypoints = null;
            webMapPacketRateLimiter.clear();
            ConfluxMapMod.LOGGER.info("[ConfluxMap] companion stopping");
        } finally {
            chunkTimings.clear();
        }
    }

    private void onServerStopped(final MinecraftServer server) {
        try {
            ServerChunkDirtyHandler.bind(null);
            final boolean wasActive = runtime.isActive();
            final RegionSummaryService current = summaries;
            if (wasActive && current != null) {
                current.close(server);
            }
            final DatapackLangService langs = datapackLangs;
            if (langs != null) {
                langs.shutdown();
            }
            networking.shutdown();
            datapackLangs = null;
            summaries = null;
            quadraLayouts = Map.of();
            localLoadStates = null;
            chunkLoadStates = null;
            sharedWaypoints = null;
            webMapBackend = null;
            runtime.deactivate();
            if (wasActive) {
                worldIds.forget(server);
                ConfluxMapMod.LOGGER.info("[ConfluxMap] companion stopped");
            }
        } finally {
            chunkTimings.clear();
        }
    }

    public boolean isEnabled() {
        return config.enabled && runtime.isActive();
    }

    boolean webMapHidden(final UUID playerId) {
        final WebMapPrivacyStore privacy = webMapPrivacy;
        return privacy != null && privacy.hidden(playerId);
    }

    boolean setWebMapHidden(final UUID playerId, final boolean hidden) {
        final WebMapPrivacyStore privacy = webMapPrivacy;
        if (privacy == null) return false;
        try {
            privacy.setHidden(playerId, hidden);
            return true;
        } catch (final IOException e) {
            ConfluxMapMod.LOGGER.error("[ConfluxMap] could not persist web-map privacy preference", e);
            return false;
        }
    }

    public ServerConfig config() {
        return config;
    }

    public WorldIds worldIds() {
        return worldIds;
    }

    /**
     * Identity of this server installation, distinct from the world UUID a copied save carries.
     * Resolved on first use rather than at construction so a singleplayer client that never runs
     * a companion session does not write the file at all.
     */
    java.nio.file.Path webMapImageDirectory(String worldId){return configIo.directory().resolve("webmap-images").resolve(instanceId().toString()).resolve(worldId);}
    public void sendWebMapPacket(net.minecraft.server.network.ServerPlayerEntity player, byte[] payload) {
        var channel = cn.net.rms.confluxmap.compat.Ids.of("confluxmap:webmap_v1");
        if (cn.net.rms.confluxmap.compat.PlayNetworking.canSendServer(player, channel)) {
            cn.net.rms.confluxmap.compat.PlayNetworking.sendServer(player, channel, payload);
        }
    }

    private boolean startWebMap(final MinecraftServer server) {
        final FabricWebMapBackend backend = new FabricWebMapBackend(server, this);
        try {
            webMap = WebMapServer.startShared(config.webMap, backend, configIo.directory());
            webMapBackend = backend;
            ConfluxMapMod.LOGGER.info("[ConfluxMap] web map listening on {}:{}", config.webMap.bindAddress, config.webMap.port);
            return true;
        } catch (final IOException e) {
            backend.features().close();
            ConfluxMapMod.LOGGER.error("[ConfluxMap] web map failed to start", e);
            return false;
        }
    }

    /** Stage services that can fail before acknowledging the new switch. */
    private boolean saveRuntimeSetting(final MinecraftServer server, final String key) {
        final boolean resume = key.equals("enabled") && config.enabled;
        final boolean active = isEnabled() || (resume && CompanionActivationPolicy.shouldActivate(
            config.enabled, server.isDedicated(), server.getServerPort()));
        SharedWaypointService candidate = sharedWaypoints;
        if (active && (resume || key.equals("shareWaypoints")) && config.shareWaypoints && candidate == null) {
            candidate = loadSharedWaypoints(server);
            if (candidate == null) return false;
        }
        final boolean open = active && (resume || key.equals("webMap.enabled"))
            && config.webMap.enabled && webMap == null;
        if (open && !startWebMap(server)) return false;
        if (!configIo.saveAtomically(config)) {
            if (open) stopWebMap();
            return false;
        }
        sharedWaypoints = candidate;
        return true;
    }

    private void applyRuntimeSetting(final MinecraftServer server, final String key) {
        final boolean master = key.equals("enabled");
        if (master && config.enabled) activateIfNeeded(server);
        if (master) {
            ServerChunkDirtyHandler.bind(isEnabled() ? summaries : null);
            if (!isEnabled() && summaries != null) summaries.surfaceJobs.cancel();
            if (summaries != null) summaries.refreshCaptureState();
        }
        if (master || key.equals("webMap.enabled")) {
            if (!isEnabled() || !config.webMap.enabled) stopWebMap();
        }
        if (key.equals("predictionBackend") && server.isDedicated()) GpuBackend.configure(config.predictionBackend);
        if (key.equals("checkForUpdates")) checkForUpdates(server);
        if (summaries != null && (key.equals("maxPendingTilesPerPlayer") ||
            key.equals("maxBytesPerSecondPerPlayer") || key.equals("minRequestIntervalMs"))) {
            summaries.refreshLimits();
        }
        if (webMap != null && (key.equals("title") || key.equals("maxConnections")
                || key.equals("maxBytesPerSecondPerAddress") || key.equals("webMap.minRequestIntervalMs"))) {
            webMap.applySettings(config.webMap);
        }
        if (master || key.equals("shareCorrections") || key.equals("fullSyncEnabled") || key.equals("shareSeed")) {
            networking.refreshSessions(server, key);
        }
        applyServerSettings(server);
        if (webMapBackend != null) webMapBackend.updatePlayers();
    }

    private void applyServerSettings(final MinecraftServer server) {
        if (chunkLoadStates != null) {
            if (server.isDedicated()) {
                chunkLoadStates.setSamplingEnabled(config.enabled && config.shareChunkLoadState);
            } else if (!config.shareChunkLoadState) {
                for (final var player : server.getPlayerManager().getPlayerList()) {
                    chunkLoadStates.remove(player.getUuid());
                }
            }
        }
        if (sharedWaypoints != null) {
            sharedWaypoints.applySettings(new SharedWaypointService.Limits(
                config.maxSharedWaypointsPerWorld, config.maxSharedWaypointsPerPlayer,
                config.sharedWaypointMutationsPerMinute), config.sharedWaypointAccessPolicy());
            sharedWaypointNetworking.onFeatureStateChanged(server);
        }
        if (webMapBackend != null) {
            webMapBackend.refreshManifest();
            webMapBackend.features().settingsChanged();
        }
        networking.broadcastSettings(server);
    }

    boolean saveWebMapConfig() {
        if (!configIo.saveAtomically(config)) {
            return false;
        }
        final FabricWebMapBackend backend = webMapBackend;
        if (backend != null) {
            backend.updatePlayers();
        }
        return true;
    }
    cn.net.rms.confluxmap.server.web.WebMapFeatures webFeatures(){return webMapBackend==null?null:webMapBackend.features();}
    private void notifyImageOperators(MinecraftServer server,String notice){
        String[] parts=notice.split(" \\| ");
        for(var player:server.getPlayerManager().getPlayerList())if(cn.net.rms.confluxmap.compat.ServerAccess.hasPermission(player,2)){
            var text=cn.net.rms.confluxmap.compat.Texts.literal(parts[0]+" ");
            if(parts.length==3){text.append(cn.net.rms.confluxmap.compat.Texts.literal("[同意] ").styled(style->style.withClickEvent(cn.net.rms.confluxmap.compat.Texts.runCommand(parts[1]))));text.append(cn.net.rms.confluxmap.compat.Texts.literal("[拒绝]").styled(style->style.withClickEvent(cn.net.rms.confluxmap.compat.Texts.runCommand(parts[2]))));}
            cn.net.rms.confluxmap.compat.ServerAccess.sendSystemMessage(player, text);
        }
    }
    public UUID instanceId() {
        UUID current = instanceId;
        if (current == null) {
            synchronized (this) {
                current = instanceId;
                if (current == null) {
                    current = ServerInstanceIdStore.loadOrCreate(configIo.directory());
                    instanceId = current;
                }
            }
        }
        return current;
    }

    public ServerNetworking networking() {
        return networking;
    }

    public RegionSummaryService summaries() {
        return summaries;
    }

    /** Serves biome names from the level's data packs; null while the companion is inactive. */
    public DatapackLangService datapackLangs() {
        return datapackLangs;
    }

    /** The quadra-gen layouts detected for this server's lifetime; empty when none managed. */
    public Map<DimensionId, QuadrantLayout> quadraLayouts() {
        return quadraLayouts;
    }

    public ChunkLoadStateService chunkLoadStates() {
        return chunkLoadStates;
    }

    public boolean chunkLoadStatesEnabled() {
        return isEnabled() && config.shareChunkLoadState && chunkLoadStates != null;
    }

    public int localLoadStateDimension(final MinecraftServer server,
                                       final cn.net.rms.confluxmap.core.model.DimensionId dimension) {
        final LocalLoadStates local = localLoadStates;
        return local != null && local.server() == server ? local.dimensions().indexOf(dimension) : -1;
    }

    public boolean hasLocalLoadStates(final MinecraftServer server) {
        final LocalLoadStates local = localLoadStates;
        return local != null && local.server() == server;
    }

    /** Called on the integrated server thread. The local viewer never uses the remote subscription. */
    public void subscribeLocalLoadStates(final MinecraftServer server, final java.util.UUID viewer,
        final cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S request,
        final java.util.function.Consumer<cn.net.rms.confluxmap.core.net.LoadStateDeltaS2C> reply) {
        if (hasLocalLoadStates(server) && chunkLoadStates != null) {
            chunkLoadStates.subscribe(server, viewer, request, reply);
        }
    }

    /** Returns loaded world state, retained across runtime disable/enable for idempotent retries. */
    public SharedWaypointService sharedWaypoints() {
        return sharedWaypoints;
    }

    /** Effective capability: both configuration gates are on and world state loaded successfully. */
    public boolean sharedWaypointsEnabled() {
        return isEnabled() && config.shareWaypoints && sharedWaypoints != null;
    }

    public void onSharedWaypointCommandMutation(
        final MinecraftServer server,
        final SharedWaypointService.MutationResult mutation
    ) {
        sharedWaypointNetworking.onCommandMutation(server, mutation);
    }

    public enum SharedWaypointToggleResult {
        ENABLED,
        DISABLED,
        ALREADY_ENABLED,
        ALREADY_DISABLED,
        MASTER_DISABLED,
        LOAD_FAILED,
        SAVE_FAILED,
        DISABLED_SAVE_FAILED
    }

    /** Enables sharing only after world state loads and the atomic config save succeeds. */
    public synchronized SharedWaypointToggleResult enableSharedWaypoints(final MinecraftServer server) {
        if (!isEnabled()) {
            return SharedWaypointToggleResult.MASTER_DISABLED;
        }
        if (sharedWaypointsEnabled()) {
            return SharedWaypointToggleResult.ALREADY_ENABLED;
        }
        SharedWaypointService candidate = sharedWaypoints;
        if (candidate == null) {
            candidate = loadSharedWaypoints(server);
            if (candidate == null) {
                return SharedWaypointToggleResult.LOAD_FAILED;
            }
        }
        final boolean previousFlag = config.shareWaypoints;
        config.shareWaypoints = true;
        if (!configIo.saveAtomically(config)) {
            config.shareWaypoints = previousFlag;
            return SharedWaypointToggleResult.SAVE_FAILED;
        }
        sharedWaypoints = candidate;
        sharedWaypointNetworking.onFeatureStateChanged(server);
        return SharedWaypointToggleResult.ENABLED;
    }

    /** Disables writes immediately; a persistence failure never re-enables the runtime switch. */
    public synchronized SharedWaypointToggleResult disableSharedWaypoints(final MinecraftServer server) {
        final boolean wasEnabled = config.shareWaypoints || sharedWaypointsEnabled();
        config.shareWaypoints = false;
        final boolean saved = configIo.saveAtomically(config);
        if (!wasEnabled) {
            return saved
                ? SharedWaypointToggleResult.ALREADY_DISABLED
                : SharedWaypointToggleResult.DISABLED_SAVE_FAILED;
        }
        sharedWaypointNetworking.onFeatureStateChanged(server);
        return saved
            ? SharedWaypointToggleResult.DISABLED
            : SharedWaypointToggleResult.DISABLED_SAVE_FAILED;
    }

    private SharedWaypointService loadSharedWaypoints(final MinecraftServer server) {
        final SharedWaypointIo io = new SharedWaypointIo(
            server.getSavePath(WorldSavePath.ROOT), instanceId().toString(), ConfluxMapMod.LOGGER
        );
        try {
            final Map<DimensionId, SharedWaypointValidator.HeightRange> dimensions = new LinkedHashMap<>();
            for (final ServerWorld world : server.getWorlds()) {
                dimensions.put(
                    Dimensions.of(world),
                    new SharedWaypointValidator.HeightRange(world.getBottomY(), world.getTopY())
                );
            }
            final SharedWaypointValidator validator = new SharedWaypointValidator(dimensions);
            final SharedWaypointStore store = new SharedWaypointStore(
                SharedWaypointService.sanitizeLoaded(io.load(), validator, ConfluxMapMod.LOGGER)
            );
            final SharedWaypointService.Limits limits = new SharedWaypointService.Limits(
                config.maxSharedWaypointsPerWorld,
                config.maxSharedWaypointsPerPlayer,
                config.sharedWaypointMutationsPerMinute
            );
            return new SharedWaypointService(
                store,
                io,
                validator,
                Clock.systemUTC(),
                UUID::randomUUID,
                limits,
                config.sharedWaypointAccessPolicy(),
                event -> ConfluxMapMod.LOGGER.info(
                    "[ConfluxMap] shared-waypoint audit operationId={} actorId={} action={} status={} error={} waypointId={} revision={}",
                    event.operationId(), event.actorId(), event.action(), event.status(), event.error(),
                    event.waypointId(), event.revision()
                ),
                ConfluxMapMod.LOGGER
            );
        } catch (final SharedWaypointIo.UnsupportedSchemaVersionException e) {
            ConfluxMapMod.LOGGER.error(
                "[ConfluxMap] Shared waypoints disabled: {} uses unsupported schema {} (supported={}); file was preserved",
                io.file(), e.schemaVersion(), SharedWaypointIo.SCHEMA_VERSION
            );
        } catch (final IOException | RuntimeException e) {
            ConfluxMapMod.LOGGER.error("[ConfluxMap] Shared waypoints disabled: could not initialize {}", io.file(), e);
        }
        return null;
    }

    private void activateIfNeeded(final MinecraftServer server) {
        if (!runtime.activateIfAllowed(config.enabled, server.isDedicated(), server.getServerPort())) {
            return;
        }
        summaries = new RegionSummaryService(config);
        datapackLangs = new DatapackLangService(
            () -> server.getSavePath(WorldSavePath.DATAPACKS), ConfluxMapMod.LOGGER
        );
        // quadra-gen's config is read once per server lifetime (that mod never hot-reloads it);
        // both the handshake advertisement and the residual-baseline mask share this snapshot.
        quadraLayouts = QuadraGenLayouts.detect(server, !server.isDedicated());
        summaries.setQuadrantLayouts(quadraLayouts);
        if (!quadraLayouts.isEmpty()) {
            ConfluxMapMod.LOGGER.info(
                "[ConfluxMap] companion: quadra-gen quadrant layouts active for {}",
                quadraLayouts.keySet()
            );
        }
        ServerChunkDirtyHandler.bind(summaries);
        // Corrections can use the same predictor as the client when a bundled native exists;
        // failure is non-fatal and RegionSummaryService falls back to absolute samples.
        // The library must stay under the game directory, never the world save: a loaded
        // DLL is locked on Windows and then breaks save-restore tools copying the world.
        NativeLib.init(FabricLoader.getInstance().getGameDir().resolve(ConfluxMapMod.ID));
        NativeLib.removeLegacyNativesUnder(server.getSavePath(WorldSavePath.ROOT).resolve("confluxmap"));
        webMapPrivacy = new WebMapPrivacyStore(
            server.getSavePath(WorldSavePath.ROOT).resolve("confluxmap/webmap-hidden.txt")
        );
        try {
            webMapPrivacy.load();
        } catch (final IOException e) {
            ConfluxMapMod.LOGGER.error("[ConfluxMap] could not load web-map privacy preferences", e);
        }
        if (config.shareWaypoints && sharedWaypoints == null) {
            sharedWaypoints = loadSharedWaypoints(server);
        }
        if (config.webMap.enabled && webMap == null) startWebMap(server);
        ConfluxMapMod.LOGGER.info(
            "[ConfluxMap] companion ready (shareSeed={} allowBiomeMap={} allowStructureSearch={} shareCorrections={} shareChunkLoadState={} allowEntityRadar={} shareWaypoints={} maxTilesPerRequest={})",
            config.shareSeed, config.allowBiomeMap, config.allowStructureSearch,
            config.shareCorrections, chunkLoadStatesEnabled(), config.allowEntityRadar,
            sharedWaypoints != null, config.maxTilesPerRequest
        );
    }
}
