package cn.net.rms.confluxmap.mc.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MapAppearanceControllerTest {
    private final ConfluxConfig config = new ConfluxConfig();
    private final List<String> events = new ArrayList<>();
    private final List<PredictionViewMode> viewModeUpdates = new ArrayList<>();
    private final List<MapColorStyle> predictionStyleUpdates = new ArrayList<>();
    private final List<ConfluxConfig.VoidColumnColor> predictionVoidUpdates = new ArrayList<>();
    private final List<ConfluxConfig.MapQuality> predictionQualityUpdates = new ArrayList<>();
    private final List<PredictionBackend> configuredEngines = new ArrayList<>();

    private boolean predictionAllowed = true;
    private int predictionBumps;
    private int terrainColorReloads;
    private int terrainVoidReloads;
    private int compositionInvalidations;
    private int textureReleases;
    private int recaptures;
    private int saves;
    private int resourceReloads;
    private int autoBenchmarks;
    private int mapColorStyleInvalidations;
    private int voidColumnColorInvalidations;
    private int terrainRecaptureInvalidations;
    private boolean obliqueShadowsEnabled = true;
    private boolean obliqueTerrainDiffEnabled;
    private int obliqueBaseInvalidations;
    private int obliqueShellRecaptures;
    private boolean failNextPredictionStyle;
    private boolean failNextTerrainVoidReload;
    private boolean failNextRecapture;

    private MapAppearanceController controller;

    @BeforeEach
    void setUp() {
        controller = new MapAppearanceController(
            config,
            () -> predictionAllowed,
            new MapAppearanceController.PredictionTiles() {
                @Override
                public void setViewMode(final PredictionViewMode mode) {
                    viewModeUpdates.add(mode);
                    events.add("prediction:view:" + mode);
                }

                @Override
                public void bumpMapColorStyle() {
                    predictionBumps++;
                    events.add("prediction:bump");
                }

                @Override
                public void setMapColorStyle(final MapColorStyle style) {
                    if (failNextPredictionStyle) {
                        failNextPredictionStyle = false;
                        throw new IllegalStateException("prediction plane rejected the style");
                    }
                    predictionStyleUpdates.add(style);
                    events.add("prediction:color-style:" + style);
                }

                @Override
                public void setVoidColumnColor(final ConfluxConfig.VoidColumnColor color) {
                    predictionVoidUpdates.add(color);
                    events.add("prediction:void-color:" + color);
                }

                @Override
                public void setMapQuality(final ConfluxConfig.MapQuality quality) {
                    predictionQualityUpdates.add(quality);
                    events.add("prediction:quality:" + quality);
                }
            },
            new MapAppearanceController.TerrainPlanes() {
                @Override
                public void reloadMapColorStyle() {
                    terrainColorReloads++;
                    events.add("terrain:color-style");
                }

                @Override
                public void reloadVoidColumnColor() {
                    if (failNextTerrainVoidReload) {
                        failNextTerrainVoidReload = false;
                        throw new IllegalStateException("terrain plane rejected the void color");
                    }
                    terrainVoidReloads++;
                    events.add("terrain:void-color");
                }

                @Override
                public void invalidateCompositions() {
                    compositionInvalidations++;
                    events.add("terrain:invalidate");
                }

                @Override
                public void releaseTextures() {
                    textureReleases++;
                    events.add("terrain:release-textures");
                }

                @Override
                public void recaptureCurrentView() {
                    if (failNextRecapture) {
                        failNextRecapture = false;
                        throw new IllegalStateException("recapture failed");
                    }
                    recaptures++;
                    events.add("terrain:recapture");
                }
            },
            new MapAppearanceController.ObliquePlane() {
                @Override
                public void setShadowsEnabled(final boolean enabled) {
                    obliqueShadowsEnabled = enabled;
                }

                @Override
                public void setTerrainDiffMode(final boolean enabled) {
                    obliqueTerrainDiffEnabled = enabled;
                }

                @Override
                public void invalidateAllBaseTiles() {
                    obliqueBaseInvalidations++;
                }

                @Override
                public void recaptureShellsInView() {
                    obliqueShellRecaptures++;
                }
            },
            backend -> {
                configuredEngines.add(backend);
                events.add("engine:" + backend);
            },
            () -> {
                autoBenchmarks++;
                events.add("benchmark");
            },
            () -> {
                saves++;
                events.add("save");
            },
            () -> {
                resourceReloads++;
                events.add("resources:refresh");
            },
            task -> {
                events.add("render-thread:post");
                task.run();
            }
        );
        controller.addMapColorStyleListener(() -> {
            mapColorStyleInvalidations++;
            events.add("plane:map-color-style-invalidated");
        });
        controller.addVoidColumnColorListener(() -> {
            voidColumnColorInvalidations++;
            events.add("plane:void-column-color-invalidated");
        });
        controller.addTerrainRecaptureListener(() -> {
            terrainRecaptureInvalidations++;
            events.add("plane:terrain-recapture-requested");
        });
    }

    @Test
    void serverForbiddenPredictionRefusesKeybindCycleWithoutTouchingConfigOrDisk() {
        predictionAllowed = false;
        config.predictionViewMode = PredictionViewMode.GENERATED_ONLY;

        assertFalse(controller.cyclePredictionViewMode());
        assertFalse(controller.setPredictionViewMode(PredictionViewMode.VISITED_ONLY, true));
        assertFalse(controller.reloadPredictionTiles());

        assertEquals(PredictionViewMode.GENERATED_ONLY, config.predictionViewMode);
        assertEquals(0, viewModeUpdates.size());
        assertEquals(0, predictionBumps);
        assertEquals(0, saves);
        assertTrue(events.isEmpty());
    }

    @Test
    void cyclePredictionViewModeAdvancesThroughEveryModeAndSaves() {
        config.predictionViewMode = PredictionViewMode.EVERYWHERE;

        assertTrue(controller.cyclePredictionViewMode());
        assertEquals(PredictionViewMode.GENERATED_ONLY, config.predictionViewMode);
        assertEquals(List.of(PredictionViewMode.GENERATED_ONLY), viewModeUpdates);
        assertEquals(1, saves);
        assertEquals(List.of("prediction:view:GENERATED_ONLY", "save"), events);

        assertTrue(controller.cyclePredictionViewMode());
        assertTrue(controller.cyclePredictionViewMode());
        assertEquals(PredictionViewMode.EVERYWHERE, config.predictionViewMode);
        assertEquals(
            List.of(
                PredictionViewMode.GENERATED_ONLY,
                PredictionViewMode.VISITED_ONLY,
                PredictionViewMode.EVERYWHERE
            ),
            viewModeUpdates
        );
        assertEquals(3, saves);
    }

    @Test
    void startupViewModeSynchronisesThePlaneWithoutSaving() {
        assertTrue(controller.setPredictionViewMode(PredictionViewMode.VISITED_ONLY, false));
        assertEquals(PredictionViewMode.VISITED_ONLY, config.predictionViewMode);
        assertEquals(List.of(PredictionViewMode.VISITED_ONLY), viewModeUpdates);
        assertEquals(0, saves);

        assertTrue(controller.setPredictionViewMode(PredictionViewMode.VISITED_ONLY, false));
        assertEquals(2, viewModeUpdates.size(), "re-applying the same mode still syncs the plane");
        assertEquals(0, saves);
    }

    @Test
    void predictionBackendConfiguresResolvedEngineAndBenchmarksOnlyForAuto() {
        controller.setPredictionBackend(PredictionBackend.GPU, false);
        assertEquals(PredictionBackend.GPU, config.predictionBackend);
        assertEquals(List.of(PredictionBackend.GPU), configuredEngines);
        assertEquals(0, autoBenchmarks);
        assertEquals(0, saves);

        controller.setPredictionBackend(PredictionBackend.AUTO, true);
        assertEquals(PredictionBackend.AUTO, config.predictionBackend);
        assertEquals(
            List.of(PredictionBackend.GPU, GpuBackend.resolved(PredictionBackend.AUTO)),
            configuredEngines
        );
        assertEquals(1, autoBenchmarks);
        assertEquals(1, saves);
        assertEquals(
            List.of(
                "engine:GPU",
                "engine:" + GpuBackend.resolved(PredictionBackend.AUTO),
                "benchmark",
                "save"
            ),
            events
        );
    }

    @Test
    void settingsPageStyleChangeRefreshesBothPlanesAndNotifiesMapColorStyleListenersOnly() {
        controller.setMapColorStyle(MapColorStyle.XAERO, false);

        assertEquals(MapColorStyle.XAERO, config.mapColorStyle);
        assertEquals(List.of(MapColorStyle.XAERO), predictionStyleUpdates);
        assertEquals(1, terrainColorReloads);
        assertEquals(0, compositionInvalidations);
        assertEquals(0, recaptures);
        assertEquals(1, mapColorStyleInvalidations);
        assertEquals(0, voidColumnColorInvalidations);
        assertEquals(0, terrainRecaptureInvalidations);
        assertEquals(0, saves);
        assertEquals(
            List.of(
                "prediction:color-style:XAERO",
                "terrain:color-style",
                "plane:map-color-style-invalidated"
            ),
            events
        );
    }

    @Test
    void voidColumnColorChangeRestylesBothPlanesAndNotifiesVoidColumnColorListenersOnly() {
        controller.setVoidColumnColor(ConfluxConfig.VoidColumnColor.OFF, true);

        assertEquals(ConfluxConfig.VoidColumnColor.OFF, config.voidColumnColor);
        assertEquals(List.of(ConfluxConfig.VoidColumnColor.OFF), predictionVoidUpdates);
        assertEquals(1, terrainVoidReloads);
        assertEquals(0, compositionInvalidations);
        assertEquals(0, mapColorStyleInvalidations);
        assertEquals(1, voidColumnColorInvalidations);
        assertEquals(0, terrainRecaptureInvalidations);
        assertEquals(1, saves);
        assertEquals(
            List.of(
                "prediction:void-color:OFF",
                "terrain:void-color",
                "plane:void-column-color-invalidated",
                "save"
            ),
            events
        );
    }

    @Test
    void bedrockThicknessToggleInvalidatesOnlyCapturedTerrainAndNotifiesRecaptureListenersOnly() {
        controller.setNetherCeilingBedrockThickness(false, false);

        assertFalse(config.showNetherCeilingBedrockThickness);
        assertEquals(0, predictionStyleUpdates.size());
        assertEquals(0, predictionVoidUpdates.size());
        assertEquals(0, predictionBumps);
        assertEquals(0, terrainColorReloads);
        assertEquals(0, terrainVoidReloads);
        assertEquals(1, compositionInvalidations);
        assertEquals(1, textureReleases);
        assertEquals(1, recaptures);
        assertEquals(0, mapColorStyleInvalidations);
        assertEquals(0, voidColumnColorInvalidations);
        assertEquals(1, terrainRecaptureInvalidations);
        assertEquals(0, saves);
        assertEquals(
            List.of(
                "terrain:invalidate",
                "render-thread:post",
                "terrain:release-textures",
                "terrain:recapture",
                "plane:terrain-recapture-requested"
            ),
            events
        );
    }

    @Test
    void mapQualityUpdatesConfigAndPredictionCacheLimitWithOptionalSave() {
        controller.setMapQuality(ConfluxConfig.MapQuality.ULTRA_QUALITY, false);

        assertEquals(ConfluxConfig.MapQuality.ULTRA_QUALITY, config.mapQuality);
        assertEquals(
            List.of(ConfluxConfig.MapQuality.ULTRA_QUALITY), predictionQualityUpdates
        );
        assertEquals(0, saves);

        controller.setMapQuality(ConfluxConfig.MapQuality.PERFORMANCE, true);
        assertEquals(ConfluxConfig.MapQuality.PERFORMANCE, config.mapQuality);
        assertEquals(1, saves);
    }

    @Test
    void clientResourcesReloadRefreshesProfilesThenReshadesAllowedPrediction() {
        controller.onClientResourcesReloaded();

        assertEquals(1, resourceReloads);
        assertEquals(1, predictionBumps);
        assertEquals(List.of("resources:refresh", "prediction:bump"), events);

        predictionAllowed = false;
        events.clear();
        controller.onClientResourcesReloaded();

        assertEquals(2, resourceReloads);
        assertEquals(1, predictionBumps);
        assertEquals(List.of("resources:refresh"), events);
    }

    @Test
    void obliqueSettingsDelegateToObliquePlaneAndPersistOnlyWhenRequested() {
        controller.setObliqueShadows(false, false);
        assertFalse(config.obliqueShowShadows);
        assertFalse(obliqueShadowsEnabled);
        assertEquals(0, saves);

        controller.setObliqueQualityTier(ChunkShell.QualityTier.DEEP, true);
        assertEquals(ChunkShell.QualityTier.DEEP, config.obliqueQualityTier);
        assertEquals(1, obliqueShellRecaptures);
        assertEquals(1, obliqueBaseInvalidations);
        assertEquals(1, saves);

        controller.setObliqueQualityTier(ChunkShell.QualityTier.DEEP, true);
        assertEquals(1, obliqueShellRecaptures, "re-selecting the current tier must be a no-op");
        assertEquals(1, saves);

        controller.setObliqueTerrainDiff(true, false);
        assertTrue(config.obliqueTerrainDiff);
        assertTrue(obliqueTerrainDiffEnabled);
        assertEquals(1, saves);

        controller.setObliqueShowPrediction(false, false);
        assertFalse(config.obliqueShowPrediction);
        assertEquals(2, obliqueBaseInvalidations);
        assertEquals(1, saves);

        controller.setObliqueDaylight(false, 15, true);
        assertFalse(config.obliqueAutoDaylight);
        assertEquals(14, config.obliqueManualHour);
        assertEquals(2, saves);
    }

    @Test
    void obliqueQualityTierCoalescesNullToStandard() {
        assertEquals(ChunkShell.QualityTier.STANDARD, config.obliqueQualityTier);

        controller.setObliqueQualityTier(null, true);
        assertEquals(ChunkShell.QualityTier.STANDARD, config.obliqueQualityTier);
        assertEquals(0, obliqueShellRecaptures);
        assertEquals(0, obliqueBaseInvalidations);
        assertEquals(0, saves);

        controller.setObliqueQualityTier(ChunkShell.QualityTier.DEEP, false);
        assertEquals(ChunkShell.QualityTier.DEEP, config.obliqueQualityTier);
        assertEquals(1, obliqueShellRecaptures);
        assertEquals(1, obliqueBaseInvalidations);

        controller.setObliqueQualityTier(null, true);
        assertEquals(ChunkShell.QualityTier.STANDARD, config.obliqueQualityTier);
        assertEquals(2, obliqueShellRecaptures);
        assertEquals(2, obliqueBaseInvalidations);
        assertEquals(1, saves);
    }

    @Test
    void styleChangeIsRetriedWhenThePredictionPlaneApplyThrows() {
        failNextPredictionStyle = true;
        assertThrows(IllegalStateException.class,
            () -> controller.setMapColorStyle(MapColorStyle.XAERO, false));

        controller.setMapColorStyle(MapColorStyle.XAERO, false);

        assertEquals(List.of(MapColorStyle.XAERO), predictionStyleUpdates);
        assertEquals(1, terrainColorReloads);
        assertEquals(1, mapColorStyleInvalidations);
    }

    @Test
    void voidColorChangeIsRetriedWhenTheTerrainApplyThrows() {
        failNextTerrainVoidReload = true;
        assertThrows(IllegalStateException.class,
            () -> controller.setVoidColumnColor(ConfluxConfig.VoidColumnColor.OFF, false));

        controller.setVoidColumnColor(ConfluxConfig.VoidColumnColor.OFF, false);

        assertEquals(
            List.of(ConfluxConfig.VoidColumnColor.OFF, ConfluxConfig.VoidColumnColor.OFF),
            predictionVoidUpdates
        );
        assertEquals(1, terrainVoidReloads);
        assertEquals(1, voidColumnColorInvalidations);
    }

    @Test
    void bedrockThicknessChangeIsRetriedWhenTheRecaptureThrows() {
        failNextRecapture = true;
        assertThrows(IllegalStateException.class,
            () -> controller.setNetherCeilingBedrockThickness(false, false));

        controller.setNetherCeilingBedrockThickness(false, false);

        assertEquals(2, compositionInvalidations);
        assertEquals(2, textureReleases);
        assertEquals(1, recaptures);
        assertEquals(1, terrainRecaptureInvalidations);
    }

    @Test
    void unchangedValuesSkipRedundantInvalidationsWhileExternalConfigMutationsStillReload() {
        controller.setMapColorStyle(config.mapColorStyle, false);
        controller.setVoidColumnColor(config.voidColumnColor, false);
        controller.setNetherCeilingBedrockThickness(config.showNetherCeilingBedrockThickness, false);

        assertEquals(0, predictionStyleUpdates.size());
        assertEquals(0, predictionVoidUpdates.size());
        assertEquals(0, terrainColorReloads);
        assertEquals(0, terrainVoidReloads);
        assertEquals(0, compositionInvalidations);
        assertEquals(0, textureReleases);

        // Saving still runs even when the effective value did not change.
        controller.setMapColorStyle(config.mapColorStyle, true);
        assertEquals(1, saves);
        assertEquals(0, terrainColorReloads);

        // External mutation of config before calling on*Changed() still triggers a reload.
        config.showNetherCeilingBedrockThickness = false;
        controller.setNetherCeilingBedrockThickness(config.showNetherCeilingBedrockThickness, false);
        assertEquals(1, compositionInvalidations);
        assertEquals(1, textureReleases);
    }
}
