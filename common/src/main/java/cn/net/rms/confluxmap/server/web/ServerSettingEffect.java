package cn.net.rms.confluxmap.server.web;

import cn.net.rms.confluxmap.server.ServerConfig;

/**
 * Pure staging, runtime-dispatch, and session-refresh plans for in-game server setting writes.
 * Platform companions execute these plans against their live services, keeping the key-to-action
 * table deterministic and testable without a running Minecraft server.
 */
public final class ServerSettingEffect {
    private ServerSettingEffect() {
    }

    /** Services that can fail to start and must be staged before persisting the updated config. */
    public record StagingPlan(boolean loadSharedWaypoints, boolean startWebMap) {
    }

    /** Post-save runtime transitions applied after a live setting write succeeds. */
    public record RuntimePlan(
        boolean activateCompanion,
        boolean refreshMasterLifecycle,
        boolean stopWebMapIfDisabled,
        boolean configurePredictionBackend,
        boolean checkForUpdates,
        boolean refreshSummaryLimits,
        boolean applyWebMapSettings,
        boolean refreshSessions
    ) {
    }

    /** Per-player session actions triggered when companion/sync/seed switches change live. */
    public record SessionRefreshPlan(
        boolean stopSync,
        boolean cancelFullSync,
        boolean resendPolicy,
        boolean clearRemoteLoadStates
    ) {
    }

    public static StagingPlan stage(
        final String key,
        final ServerConfig config,
        final boolean currentlyEnabled,
        final boolean canActivateOnResume,
        final boolean sharedWaypointsLoaded,
        final boolean webMapRunning
    ) {
        final boolean resume = "enabled".equals(key) && config.enabled;
        final boolean active = currentlyEnabled || (resume && canActivateOnResume);
        final boolean loadWaypoints = active
            && (resume || "shareWaypoints".equals(key))
            && config.shareWaypoints
            && !sharedWaypointsLoaded;
        final boolean startWeb = active
            && (resume || "webMap.enabled".equals(key))
            && config.webMap.enabled
            && !webMapRunning;
        return new StagingPlan(loadWaypoints, startWeb);
    }

    public static RuntimePlan apply(final String key, final ServerConfig config) {
        final boolean master = "enabled".equals(key);
        return new RuntimePlan(
            master && config.enabled,
            master,
            master || "webMap.enabled".equals(key),
            "predictionBackend".equals(key),
            "checkForUpdates".equals(key),
            "maxPendingTilesPerPlayer".equals(key)
                || "maxBytesPerSecondPerPlayer".equals(key)
                || "minRequestIntervalMs".equals(key),
            "title".equals(key)
                || "maxConnections".equals(key)
                || "maxBytesPerSecondPerAddress".equals(key)
                || "webMap.minRequestIntervalMs".equals(key),
            master
                || "shareCorrections".equals(key)
                || "fullSyncEnabled".equals(key)
                || "shareSeed".equals(key)
        );
    }

    public static SessionRefreshPlan sessionRefresh(
        final String key,
        final ServerConfig config,
        final boolean companionEnabled
    ) {
        final boolean stopSync = !companionEnabled || !config.shareCorrections;
        final boolean cancelFullSync = stopSync
            || ("fullSyncEnabled".equals(key) && !config.fullSyncEnabled);
        final boolean resendPolicy = !"fullSyncEnabled".equals(key);
        final boolean clearRemoteLoadStates = !companionEnabled || !config.shareChunkLoadState;
        return new SessionRefreshPlan(stopSync, cancelFullSync, resendPolicy, clearRemoteLoadStates);
    }
}
