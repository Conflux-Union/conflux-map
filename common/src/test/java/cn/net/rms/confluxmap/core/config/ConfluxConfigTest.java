package cn.net.rms.confluxmap.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import cn.net.rms.confluxmap.core.portal.PortalKind;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import org.junit.jupiter.api.Test;

final class ConfluxConfigTest {
    @Test
    void mapQualityPredictionTileCacheLimitsMatchExpectedSteps() {
        assertEquals(64, ConfluxConfig.MapQuality.ULTRA_PERFORMANCE.predictionTileCacheLimit());
        assertEquals(128, ConfluxConfig.MapQuality.PERFORMANCE.predictionTileCacheLimit());
        assertEquals(256, ConfluxConfig.MapQuality.BALANCED.predictionTileCacheLimit());
        assertEquals(512, ConfluxConfig.MapQuality.QUALITY.predictionTileCacheLimit());
        assertEquals(1024, ConfluxConfig.MapQuality.ULTRA_QUALITY.predictionTileCacheLimit());
    }

    @Test
    void playerFacingFeaturesAreEnabledByDefault() {
        final ConfluxConfig config = new ConfluxConfig();

        assertTrue(config.radarShowPassive);
        assertTrue(config.radarShowOther);
    }

    @Test
    void teleportAndWaypointListDefaultsSurviveCopy() {
        final ConfluxConfig config = new ConfluxConfig();

        assertFalse(config.teleportCloseMap);
        assertEquals(ConfluxConfig.WaypointListTab.LOCAL, config.waypointListDefaultTab);
        assertEquals(ConfluxConfig.WaypointListDefaultDimension.CURRENT, config.waypointListDefaultDimension);

        config.teleportCloseMap = true;
        config.waypointListDefaultTab = ConfluxConfig.WaypointListTab.PUBLIC;
        config.waypointListDefaultDimension = ConfluxConfig.WaypointListDefaultDimension.ALL;

        final ConfluxConfig copy = config.copy();
        assertTrue(copy.teleportCloseMap);
        assertEquals(ConfluxConfig.WaypointListTab.PUBLIC, copy.waypointListDefaultTab);
        assertEquals(ConfluxConfig.WaypointListDefaultDimension.ALL, copy.waypointListDefaultDimension);
    }

    @Test
    void fullscreenPortalKindsAreIndependentAndCopied() {
        var config = new ConfluxConfig();
        config.fullscreenNetherPortalsVisible = false;
        var copy = config.copy();
        assertFalse(copy.fullscreenPortalIconVisible(cn.net.rms.confluxmap.core.portal.PortalKind.NETHER_PORTAL));
        assertTrue(copy.fullscreenPortalIconVisible(cn.net.rms.confluxmap.core.portal.PortalKind.END_GATEWAY));
        assertTrue(copy.fullscreenPortalIconVisible(cn.net.rms.confluxmap.core.portal.PortalKind.END_PORTAL));
    }

    @Test
    void fullscreenLoadedRangePreferencesAreCopiedAndNormalized() {
        final ConfluxConfig config = new ConfluxConfig();
        assertFalse(config.fullscreenLoadedRangeVisible);
        assertEquals(ConfluxConfig.LoadedRangeStyle.DIM, config.fullscreenLoadedRangeStyle);
        assertEquals(50, config.fullscreenUnloadedBrightnessPercent);

        config.fullscreenLoadedRangeVisible = true;
        config.fullscreenLoadedRangeStyle = ConfluxConfig.LoadedRangeStyle.DASHED;
        config.fullscreenUnloadedBrightnessPercent = 151;
        final ConfluxConfig copy = config.copy();
        copy.normalize();
        assertTrue(copy.fullscreenLoadedRangeVisible);
        assertEquals(ConfluxConfig.LoadedRangeStyle.DASHED, copy.fullscreenLoadedRangeStyle);
        assertEquals(100, copy.fullscreenUnloadedBrightnessPercent);
    }

    @Test
    void fullscreenZoomLimitsPreserveDefaultsAndClampEditedPercentages() {
        final ConfluxConfig config = new ConfluxConfig();
        assertEquals(64.0, config.clampFullscreenMapScale(100.0));
        assertEquals(0.125, config.clampFullscreenMapScale(0.01));

        config.fullscreenMinZoomPercent = 79;
        config.fullscreenMaxZoomPercent = 201;
        config.normalize();
        final ConfluxConfig copy = config.copy();
        assertEquals(80, copy.fullscreenMinZoomPercent);
        assertEquals(200, copy.fullscreenMaxZoomPercent);
        assertEquals(80.0, copy.clampFullscreenMapScale(100.0));
        assertEquals(0.0625, copy.clampFullscreenMapScale(0.01));

        copy.fullscreenMinZoomPercent = 200;
        copy.fullscreenMaxZoomPercent = 20;
        assertEquals(32.0, copy.clampFullscreenMapScale(100.0));
        assertEquals(0.625, copy.clampFullscreenMapScale(0.01));
        assertEquals(2.0, copy.clampFullscreenMapScale(2.0));
    }

    @Test
    void controlStyleDefaultsToConfluxAndPreservesExplicitChoices() {
        final ConfluxConfig config = new ConfluxConfig();
        assertEquals(ConfluxConfig.ControlStyle.CONFLUX, config.controlStyle);

        config.controlStyle = ConfluxConfig.ControlStyle.VANILLA;
        final ConfluxConfig copy = config.copy();
        assertEquals(ConfluxConfig.ControlStyle.VANILLA, copy.controlStyle);

        copy.controlStyle = null;
        copy.normalize();
        assertEquals(ConfluxConfig.ControlStyle.CONFLUX, copy.controlStyle);
    }

    @Test
    void predictionBackendDefaultsToAutoSurvivesCopyAndNormalizesNull() {
        final ConfluxConfig config = new ConfluxConfig();
        assertEquals(PredictionBackend.AUTO, config.predictionBackend);

        config.predictionBackend = null;
        config.normalize();
        assertEquals(PredictionBackend.AUTO, config.predictionBackend);

        config.predictionBackend = PredictionBackend.GPU;
        assertEquals(PredictionBackend.GPU, config.copy().predictionBackend);

        config.predictionBackend = PredictionBackend.CPU;
        assertEquals(PredictionBackend.CPU, config.copy().predictionBackend);
    }

    @Test
    void waypointListDefaultsNormalizeNullEnumsBackToDefaults() {
        final ConfluxConfig config = new ConfluxConfig();
        config.waypointListDefaultTab = null;
        config.waypointListDefaultDimension = null;

        config.normalize();

        assertEquals(ConfluxConfig.WaypointListTab.LOCAL, config.waypointListDefaultTab);
        assertEquals(ConfluxConfig.WaypointListDefaultDimension.CURRENT, config.waypointListDefaultDimension);
    }

    @Test
    void sharedWaypointCrossDimensionDisplayDefaultsOffAndSurvivesCopy() {
        final UUID waypointId = UUID.randomUUID();
        final ConfluxConfig config = new ConfluxConfig();

        assertFalse(config.isSharedWaypointCrossDimensionVisible(waypointId));
        config.setSharedWaypointCrossDimensionVisible(waypointId, true);

        final ConfluxConfig copy = config.copy();
        assertTrue(copy.isSharedWaypointCrossDimensionVisible(waypointId));
        copy.setSharedWaypointCrossDimensionVisible(waypointId, false);
        assertTrue(config.isSharedWaypointCrossDimensionVisible(waypointId));
    }

    @Test
    void sharedWaypointCrossDimensionYSurvivesCopyAndClearsWithNull() {
        final UUID waypointId = UUID.randomUUID();
        final ConfluxConfig config = new ConfluxConfig();

        assertNull(config.sharedWaypointCrossDimensionY(waypointId));
        config.setSharedWaypointCrossDimensionY(waypointId, 120.0);

        final ConfluxConfig copy = config.copy();
        assertEquals(120.0, copy.sharedWaypointCrossDimensionY(waypointId));
        copy.setSharedWaypointCrossDimensionY(waypointId, null);
        assertEquals(120.0, config.sharedWaypointCrossDimensionY(waypointId));

        config.setSharedWaypointCrossDimensionY(waypointId, null);
        assertNull(config.sharedWaypointCrossDimensionY(waypointId));
    }

    @Test
    void normalizeDropsNonFiniteSharedWaypointCrossDimensionY() {
        final ConfluxConfig config = new ConfluxConfig();
        config.sharedWaypointCrossDimensionYById.put("broken", Double.NaN);
        config.sharedWaypointCrossDimensionYById.put("kept", 64.0);

        config.normalize();

        assertNull(config.sharedWaypointCrossDimensionYById.get("broken"));
        assertEquals(64.0, config.sharedWaypointCrossDimensionYById.get("kept"));
    }

    @Test
    void workerThreadDefaultsAreAutoAndSurviveCopy() {
        final ConfluxConfig config = new ConfluxConfig();

        assertEquals(ConfluxConfig.WorkerThreadMode.AUTO, config.workerThreadMode);
        assertEquals(ConfluxConfig.DEFAULT_CUSTOM_WORKER_THREADS, config.workerThreadCount);

        config.workerThreadMode = ConfluxConfig.WorkerThreadMode.ALL_THREADS;
        config.workerThreadCount = 12;

        final ConfluxConfig copy = config.copy();
        assertEquals(ConfluxConfig.WorkerThreadMode.ALL_THREADS, copy.workerThreadMode);
        assertEquals(12, copy.workerThreadCount);
    }

    @Test
    void normalizeRestoresWorkerThreadModeAndClampsCount() {
        final ConfluxConfig config = new ConfluxConfig();
        config.workerThreadMode = null;
        config.workerThreadCount = 999;

        config.normalize();

        assertEquals(ConfluxConfig.WorkerThreadMode.AUTO, config.workerThreadMode);
        assertEquals(ConfluxConfig.MAX_WORKER_THREADS, config.workerThreadCount);
    }

    @Test
    void structureIconHideZoomDefaultsToQuarterZoomWithinRange() {
        final ConfluxConfig config = new ConfluxConfig();

        assertEquals(0.25, ConfluxConfig.DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM);
        assertEquals(
            ConfluxConfig.DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM,
            config.predictionStructureIconHideZoom
        );
        assertTrue(config.predictionStructureIconHideZoom
            >= ConfluxConfig.MIN_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM);
        assertTrue(config.predictionStructureIconHideZoom
            <= ConfluxConfig.MAX_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM);
    }

    @Test
    void normalizeMigratesLegacyStructureIconHideZoomDefault() {
        final ConfluxConfig legacy = new ConfluxConfig();
        legacy.schemaVersion = 14;
        legacy.predictionStructureIconHideZoom = 0.0625;

        legacy.normalize();

        assertEquals(
            ConfluxConfig.DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM,
            legacy.predictionStructureIconHideZoom
        );
    }

    @Test
    void normalizeKeepsExplicitStructureIconHideZoomValues() {
        final ConfluxConfig explicitLegacy = new ConfluxConfig();
        explicitLegacy.schemaVersion = 14;
        explicitLegacy.predictionStructureIconHideZoom = 0.5;

        explicitLegacy.normalize();

        assertEquals(0.5, explicitLegacy.predictionStructureIconHideZoom);

        final ConfluxConfig explicitMinimum = new ConfluxConfig();
        explicitMinimum.predictionStructureIconHideZoom = 0.0625;

        explicitMinimum.normalize();

        assertEquals(0.0625, explicitMinimum.predictionStructureIconHideZoom);
    }

    @Test
    void playerIconOutlineIsEnabledByDefaultAndSurvivesConfigCopy() {
        final ConfluxConfig config = new ConfluxConfig();

        assertTrue(config.radarPlayerIconOutlineEnabled);
        assertEquals(ConfluxConfig.DEFAULT_RADAR_ICON_OUTLINE_THICKNESS,
            config.radarIconOutlineThickness);
        config.radarPlayerIconOutlineEnabled = false;
        config.radarIconOutlineThickness = 4;
        assertFalse(config.copy().radarPlayerIconOutlineEnabled);
        assertEquals(4, config.copy().radarIconOutlineThickness);
    }

    @Test
    void playerHighlightGhostDefaultsToThirtySecondsAndSurvivesCopy() {
        final ConfluxConfig config = new ConfluxConfig();

        assertEquals(30, config.radarPlayerHighlightGhostSeconds);
        config.radarPlayerHighlightGhostSeconds = 45;

        assertEquals(45, config.copy().radarPlayerHighlightGhostSeconds);
    }

    @Test
    void playerTrailDefaultsToFourSecondsWithinRange() {
        final ConfluxConfig config = new ConfluxConfig();

        assertEquals(4, config.playerTrailDurationSeconds);
        assertTrue(config.playerTrailDurationSeconds >= ConfluxConfig.MIN_PLAYER_TRAIL_DURATION_SECONDS);
        assertTrue(config.playerTrailDurationSeconds <= ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS);
    }

    @Test
    void normalizeMigratesOldDefaultTrailDurationToFourSeconds() {
        final ConfluxConfig config = new ConfluxConfig();
        config.schemaVersion = 9;
        config.playerTrailDurationSeconds = 120;

        config.normalize();

        assertEquals(4, config.playerTrailDurationSeconds);
    }

    @Test
    void normalizeKeepsExplicitTrailDurationsFromOldSchemas() {
        final ConfluxConfig explicit = new ConfluxConfig();
        explicit.schemaVersion = 9;
        explicit.playerTrailDurationSeconds = 30;

        explicit.normalize();

        assertEquals(30, explicit.playerTrailDurationSeconds);

        final ConfluxConfig overMax = new ConfluxConfig();
        overMax.schemaVersion = 3;
        overMax.playerTrailDurationSeconds = 1000;

        overMax.normalize();

        assertEquals(ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS, overMax.playerTrailDurationSeconds);

        final ConfluxConfig underMin = new ConfluxConfig();
        underMin.schemaVersion = 3;
        underMin.playerTrailDurationSeconds = 0;

        underMin.normalize();

        assertEquals(ConfluxConfig.MIN_PLAYER_TRAIL_DURATION_SECONDS, underMin.playerTrailDurationSeconds);
    }

    @Test
    void normalizeCollapsesLegacyMinuteDefaultToFourSeconds() {
        final ConfluxConfig config = new ConfluxConfig();
        config.schemaVersion = 2;
        config.playerTrailDurationMinutes = 2;

        config.normalize();

        assertEquals(4, config.playerTrailDurationSeconds);
        assertNull(config.playerTrailDurationMinutes);
    }

    @Test
    void normalizeStillClampsTrailDurationOnCurrentSchema() {
        final ConfluxConfig overMax = new ConfluxConfig();
        overMax.playerTrailDurationSeconds = 1000;

        overMax.normalize();

        assertEquals(ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS, overMax.playerTrailDurationSeconds);

        final ConfluxConfig underMin = new ConfluxConfig();
        underMin.playerTrailDurationSeconds = 0;

        underMin.normalize();

        assertEquals(ConfluxConfig.MIN_PLAYER_TRAIL_DURATION_SECONDS, underMin.playerTrailDurationSeconds);

        final ConfluxConfig explicitMax = new ConfluxConfig();
        explicitMax.playerTrailDurationSeconds = ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS;

        explicitMax.normalize();

        assertEquals(ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS, explicitMax.playerTrailDurationSeconds);
    }

    @Test
    void locationHighlightCrossDimensionDisplayDefaultsOnAndSurvivesCopy() {
        final ConfluxConfig config = new ConfluxConfig();

        assertTrue(config.highlightCrossDimensionVisible);
        config.highlightCrossDimensionVisible = false;

        assertFalse(config.copy().highlightCrossDimensionVisible);
    }

    @Test
    void waypointRenderDistanceIsFiniteByDefault() {
        assertEquals(1_000, new ConfluxConfig().waypointRenderDistance);
    }

    @Test
    void unsupportedPlatformWarningDismissalSurvivesConfigCopy() {
        final ConfluxConfig config = new ConfluxConfig();
        assertFalse(config.unsupportedPlatformWarningDismissed);

        config.unsupportedPlatformWarningDismissed = true;

        assertTrue(config.copy().unsupportedPlatformWarningDismissed);
    }

    @Test
    void minimapZoomCyclesThroughEveryLevelAndWraps() {
        final ConfluxConfig config = new ConfluxConfig();
        config.minimapZoomIndex = 0;

        config.cycleMinimapZoom();
        assertEquals(1, config.minimapZoomIndex);
        config.cycleMinimapZoom();
        assertEquals(2, config.minimapZoomIndex);
        config.cycleMinimapZoom();
        assertEquals(3, config.minimapZoomIndex);
        config.cycleMinimapZoom();
        assertEquals(4, config.minimapZoomIndex);
        config.cycleMinimapZoom();
        assertEquals(0, config.minimapZoomIndex);
    }

    @Test
    void portalIconTexturesDefaultEmptyAndMapPerKind() {
        final ConfluxConfig config = new ConfluxConfig();
        for (final PortalKind kind : PortalKind.values()) {
            assertEquals("", config.portalIconTexture(kind));
        }

        config.setPortalIconTexture(
            PortalKind.NETHER_PORTAL, " minecraft:textures/block/crying_obsidian.png ");
        config.setPortalIconTexture(PortalKind.END_PORTAL, "custompack:textures/portal/end.png");
        config.setPortalIconTexture(PortalKind.END_GATEWAY, null);

        assertEquals("minecraft:textures/block/crying_obsidian.png",
            config.portalIconTextureNether);
        assertEquals("custompack:textures/portal/end.png",
            config.portalIconTexture(PortalKind.END_PORTAL));
        assertEquals("", config.portalIconTextureGateway);
    }

    @Test
    void portalSettingsSurviveConfigCopy() {
        final ConfluxConfig config = new ConfluxConfig();
        config.portalMarkersEnabled = false;
        config.portalIconsEnabled = false;
        config.setPortalIconTexture(PortalKind.NETHER_PORTAL, "minecraft:textures/block/obsidian.png");
        config.setPortalIconTexture(PortalKind.END_PORTAL, "pack:textures/end.png");
        config.setPortalIconTexture(PortalKind.END_GATEWAY, "pack:textures/gateway.png");
        config.portalIconSize = 24;
        config.portalIconOpacity = 50;
        config.portalChunkHighlightEnabled = false;
        config.portalHighlightColor = ConfluxConfig.PortalHighlightColor.GOLD;
        config.portalIconHideZoom = 1.0;
        config.voidColumnColor = ConfluxConfig.VoidColumnColor.DARK_SLATE;

        final ConfluxConfig copy = config.copy();

        assertFalse(copy.portalMarkersEnabled);
        assertFalse(copy.portalIconsEnabled);
        assertEquals("minecraft:textures/block/obsidian.png",
            copy.portalIconTexture(PortalKind.NETHER_PORTAL));
        assertEquals("pack:textures/end.png", copy.portalIconTexture(PortalKind.END_PORTAL));
        assertEquals("pack:textures/gateway.png", copy.portalIconTexture(PortalKind.END_GATEWAY));
        assertEquals(24, copy.portalIconSize);
        assertEquals(50, copy.portalIconOpacity);
        assertFalse(copy.portalChunkHighlightEnabled);
        assertEquals(ConfluxConfig.PortalHighlightColor.GOLD, copy.portalHighlightColor);
        assertEquals(1.0, copy.portalIconHideZoom);
        assertEquals(ConfluxConfig.VoidColumnColor.DARK_SLATE, copy.voidColumnColor);
    }

    @Test
    void minimapBackgroundOpacityDefaultsToHistoricHalfAlphaSurvivesCopyAndClamps() {
        final ConfluxConfig config = new ConfluxConfig();

        assertEquals(ConfluxConfig.DEFAULT_MINIMAP_BACKGROUND_OPACITY, config.minimapBackgroundOpacity);
        config.minimapBackgroundOpacity = 30;
        assertEquals(30, config.copy().minimapBackgroundOpacity);

        final ConfluxConfig overMax = new ConfluxConfig();
        overMax.minimapBackgroundOpacity = 150;
        overMax.normalize();
        assertEquals(ConfluxConfig.MAX_MINIMAP_BACKGROUND_OPACITY, overMax.minimapBackgroundOpacity);

        final ConfluxConfig underMin = new ConfluxConfig();
        underMin.minimapBackgroundOpacity = -5;
        underMin.normalize();
        assertEquals(ConfluxConfig.MIN_MINIMAP_BACKGROUND_OPACITY, underMin.minimapBackgroundOpacity);
    }

    @Test
    void uiTransitionDefaultsSurviveCopyAndMigrateFromSchema12() {
        final ConfluxConfig config = new ConfluxConfig();

        assertTrue(config.uiTransitionsEnabled);
        assertEquals(ConfluxConfig.UiTransitionSpeed.STANDARD, config.uiTransitionSpeed);

        config.uiTransitionsEnabled = false;
        config.uiTransitionSpeed = ConfluxConfig.UiTransitionSpeed.RELAXED;
        final ConfluxConfig copy = config.copy();
        assertFalse(copy.uiTransitionsEnabled);
        assertEquals(ConfluxConfig.UiTransitionSpeed.RELAXED, copy.uiTransitionSpeed);

        // A v12 file predates both fields and Gson keeps the constructor default for
        // absent ones; the null-normalize still guards hand-edited files and must settle
        // the tier without touching the deliberately disabled toggle.
        final ConfluxConfig legacy = new ConfluxConfig();
        legacy.schemaVersion = 12;
        legacy.uiTransitionsEnabled = false;
        legacy.uiTransitionSpeed = null;
        legacy.normalize();
        assertFalse(legacy.uiTransitionsEnabled);
        assertEquals(ConfluxConfig.UiTransitionSpeed.STANDARD, legacy.uiTransitionSpeed);
    }

    @Test
    void normalizeClampsPortalValuesAndDefaultsEmptyTextures() {
        final ConfluxConfig config = new ConfluxConfig();
        config.portalIconSize = 9999;
        config.portalIconOpacity = -5;
        config.portalIconHideZoom = Double.NaN;
        config.portalHighlightColor = null;
        config.voidColumnColor = null;
        config.portalIconTextureNether = "  pack:textures/nether.png  ";
        config.portalIconTextureEnd = null;

        config.normalize();

        assertEquals(ConfluxConfig.MAX_PORTAL_ICON_SIZE, config.portalIconSize);
        assertEquals(ConfluxConfig.MIN_PORTAL_ICON_OPACITY, config.portalIconOpacity);
        assertEquals(ConfluxConfig.MIN_PORTAL_ICON_HIDE_ZOOM, config.portalIconHideZoom);
        assertEquals(ConfluxConfig.PortalHighlightColor.PURPLE, config.portalHighlightColor);
        assertEquals(ConfluxConfig.VoidColumnColor.DARK_INDIGO, config.voidColumnColor);
        assertEquals("pack:textures/nether.png", config.portalIconTextureNether);
        assertEquals("", config.portalIconTextureEnd);
    }

    @Test
    void structureAndWaypointMapIconSettingsNormalizeAndSurviveCopy() {
        final ConfluxConfig defaults = new ConfluxConfig();
        assertEquals(ConfluxConfig.DEFAULT_WAYPOINT_MAP_ICON_SIZE, defaults.waypointMapIconSize);
        assertEquals(ConfluxConfig.DEFAULT_STRUCTURE_ICON_SIZE, defaults.predictionStructureIconSize);
        assertTrue(defaults.predictionStructureBorderEnabled);
        assertEquals(
            ConfluxConfig.DEFAULT_STRUCTURE_BORDER_THICKNESS,
            defaults.predictionStructureBorderThickness
        );
        assertEquals(
            ConfluxConfig.StructureBorderColor.BLUE,
            defaults.predictionStructureCandidateBorderColor
        );
        assertEquals(
            ConfluxConfig.StructureBorderColor.GREEN,
            defaults.predictionStructureVerifiedBorderColor
        );

        defaults.waypointMapIconSize = 15;
        defaults.predictionStructureIconSize = 24;
        defaults.predictionStructureBorderEnabled = false;
        defaults.predictionStructureBorderThickness = 3;
        defaults.predictionStructureCandidateBorderColor = ConfluxConfig.StructureBorderColor.GOLD;
        defaults.predictionStructureVerifiedBorderColor = ConfluxConfig.StructureBorderColor.CYAN;

        final ConfluxConfig copy = defaults.copy();
        assertEquals(15, copy.waypointMapIconSize);
        assertEquals(24, copy.predictionStructureIconSize);
        assertFalse(copy.predictionStructureBorderEnabled);
        assertEquals(3, copy.predictionStructureBorderThickness);
        assertEquals(ConfluxConfig.StructureBorderColor.GOLD, copy.predictionStructureCandidateBorderColor);
        assertEquals(ConfluxConfig.StructureBorderColor.CYAN, copy.predictionStructureVerifiedBorderColor);

        copy.waypointMapIconSize = 100;
        copy.predictionStructureIconSize = 2;
        copy.predictionStructureBorderThickness = 9;
        copy.predictionStructureCandidateBorderColor = null;
        copy.predictionStructureVerifiedBorderColor = null;
        copy.normalize();

        assertEquals(ConfluxConfig.MAX_WAYPOINT_MAP_ICON_SIZE, copy.waypointMapIconSize);
        assertEquals(ConfluxConfig.MIN_STRUCTURE_ICON_SIZE, copy.predictionStructureIconSize);
        assertEquals(
            ConfluxConfig.MAX_STRUCTURE_BORDER_THICKNESS,
            copy.predictionStructureBorderThickness
        );
        assertEquals(
            ConfluxConfig.StructureBorderColor.BLUE,
            copy.predictionStructureCandidateBorderColor
        );
        assertEquals(
            ConfluxConfig.StructureBorderColor.GREEN,
            copy.predictionStructureVerifiedBorderColor
        );
    }
}
