package cn.net.rms.confluxmap.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.server.ServerConfig;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class ServerSettingEffectTest {
    private static final Set<String> SUMMARY_LIMIT_KEYS = Set.of(
        "maxPendingTilesPerPlayer",
        "maxBytesPerSecondPerPlayer",
        "minRequestIntervalMs"
    );
    private static final Set<String> WEB_SETTINGS_KEYS = Set.of(
        "title",
        "maxConnections",
        "maxBytesPerSecondPerAddress",
        "webMap.minRequestIntervalMs"
    );
    private static final Set<String> SESSION_REFRESH_KEYS = Set.of(
        "enabled",
        "shareCorrections",
        "fullSyncEnabled",
        "shareSeed"
    );

    @Test
    void stagingHandlesMasterEnableAndResumeActivationGates() {
        final ServerConfig config = new ServerConfig();
        config.enabled = true;
        config.shareWaypoints = true;
        config.webMap.enabled = true;

        // Resuming when activation is permitted stages both services if not yet loaded/running.
        final var dedicatedResume = ServerSettingEffect.stage(
            "enabled", config, false, true, false, false
        );
        assertTrue(dedicatedResume.loadSharedWaypoints());
        assertTrue(dedicatedResume.startWebMap());

        // Already-running services are not staged again.
        final var dedicatedAlreadyUp = ServerSettingEffect.stage(
            "enabled", config, false, true, true, true
        );
        assertFalse(dedicatedAlreadyUp.loadSharedWaypoints());
        assertFalse(dedicatedAlreadyUp.startWebMap());

        // Private singleplayer world (activation disallowed) stages nothing.
        final var privateSingleplayer = ServerSettingEffect.stage(
            "enabled", config, false, false, false, false
        );
        assertFalse(privateSingleplayer.loadSharedWaypoints());
        assertFalse(privateSingleplayer.startWebMap());

        // Disabling master switch never stages startup work.
        config.enabled = false;
        final var disableMaster = ServerSettingEffect.stage(
            "enabled", config, true, true, false, false
        );
        assertFalse(disableMaster.loadSharedWaypoints());
        assertFalse(disableMaster.startWebMap());
    }

    @Test
    void stagingOnlyStartsIndividualServicesWhenActiveAndEnabled() {
        final ServerConfig config = new ServerConfig();
        config.shareWaypoints = true;
        config.webMap.enabled = true;

        assertEquals(
            new ServerSettingEffect.StagingPlan(true, false),
            ServerSettingEffect.stage("shareWaypoints", config, true, true, false, false)
        );
        assertEquals(
            new ServerSettingEffect.StagingPlan(false, true),
            ServerSettingEffect.stage("webMap.enabled", config, true, true, false, false)
        );
        assertEquals(
            new ServerSettingEffect.StagingPlan(false, false),
            ServerSettingEffect.stage("webMap.enabled", config, false, true, false, false)
        );
        assertEquals(
            new ServerSettingEffect.StagingPlan(false, false),
            ServerSettingEffect.stage("shareSeed", config, true, true, false, false)
        );
    }

    @Test
    void runtimePlanCoversEveryEditableServerSettingKeyAccurately() {
        final ServerConfig enabledConfig = new ServerConfig();
        enabledConfig.enabled = true;
        final ServerConfig disabledConfig = new ServerConfig();
        disabledConfig.enabled = false;

        int count = 0;
        for (final ServerSetting.Group group : ServerSetting.GROUPS) {
            for (final ServerSetting setting : group.settings()) {
                count++;
                final String key = setting.key();
                final var plan = ServerSettingEffect.apply(key, enabledConfig);
                assertEquals("enabled".equals(key), plan.activateCompanion(), key);
                assertEquals("enabled".equals(key), plan.refreshMasterLifecycle(), key);
                assertEquals(
                    "enabled".equals(key) || "webMap.enabled".equals(key),
                    plan.stopWebMapIfDisabled(),
                    key
                );
                assertEquals("predictionBackend".equals(key), plan.configurePredictionBackend(), key);
                assertEquals("checkForUpdates".equals(key), plan.checkForUpdates(), key);
                assertEquals(SUMMARY_LIMIT_KEYS.contains(key), plan.refreshSummaryLimits(), key);
                assertEquals(WEB_SETTINGS_KEYS.contains(key), plan.applyWebMapSettings(), key);
                assertEquals(SESSION_REFRESH_KEYS.contains(key), plan.refreshSessions(), key);
            }
        }
        assertEquals(40, count);

        final var pausedMaster = ServerSettingEffect.apply("enabled", disabledConfig);
        assertFalse(pausedMaster.activateCompanion());
        assertTrue(pausedMaster.refreshMasterLifecycle());
        assertTrue(pausedMaster.stopWebMapIfDisabled());
        assertTrue(pausedMaster.refreshSessions());
    }

    @Test
    void sessionRefreshPlanHandlesDisableCorrectionsFullSyncAndSeedTransitions() {
        final ServerConfig config = new ServerConfig();
        config.enabled = false;
        config.shareCorrections = true;
        config.shareChunkLoadState = true;
        assertEquals(
            new ServerSettingEffect.SessionRefreshPlan(true, true, true, true),
            ServerSettingEffect.sessionRefresh("enabled", config, false)
        );

        config.enabled = true;
        config.fullSyncEnabled = false;
        assertEquals(
            new ServerSettingEffect.SessionRefreshPlan(false, true, false, false),
            ServerSettingEffect.sessionRefresh("fullSyncEnabled", config, true)
        );

        config.fullSyncEnabled = true;
        assertEquals(
            new ServerSettingEffect.SessionRefreshPlan(false, false, false, false),
            ServerSettingEffect.sessionRefresh("fullSyncEnabled", config, true)
        );

        config.shareCorrections = false;
        assertEquals(
            new ServerSettingEffect.SessionRefreshPlan(true, true, true, false),
            ServerSettingEffect.sessionRefresh("shareCorrections", config, true)
        );

        config.shareCorrections = true;
        config.shareSeed = true;
        assertEquals(
            new ServerSettingEffect.SessionRefreshPlan(false, false, true, false),
            ServerSettingEffect.sessionRefresh("shareSeed", config, true)
        );
    }
}
