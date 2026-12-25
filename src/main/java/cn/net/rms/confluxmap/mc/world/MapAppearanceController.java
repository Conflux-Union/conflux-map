package cn.net.rms.confluxmap.mc.world;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Single owner of the appearance and prediction settings shared by the settings screen, the
 * keybinds, the composition root and the client resource-reload listeners. Keeping the rules in
 * one place means a setting changes the same services and planes regardless of which entry point
 * triggered it, and every server-policy check lives beside the mutation it guards.
 *
 * <p>Every method takes {@code save}: startup and row-level callers that persist the config
 * themselves pass {@code false} so the file is written exactly once at the original point; user
 * actions that own their own persistence (keybind cycles) pass {@code true}.
 */
public final class MapAppearanceController {
    /** Narrow view of the prediction plane's appearance and cache-limit controls. */
    public interface PredictionTiles {
        void setViewMode(PredictionViewMode mode);

        void bumpMapColorStyle();

        void setMapColorStyle(MapColorStyle style);

        void setVoidColumnColor(ConfluxConfig.VoidColumnColor color);

        void setMapQuality(ConfluxConfig.MapQuality quality);
    }

    /** Narrow view of the captured terrain planes, their GPU textures and the refresh path. */
    public interface TerrainPlanes {
        void reloadMapColorStyle();

        void reloadVoidColumnColor();

        void invalidateCompositions();

        /** Runs on the render thread; releases every cached terrain texture. */
        void releaseTextures();

        void recaptureCurrentView();
    }

    /** Narrow view of the 2.5D oblique plane and its live shell-capture feed. */
    public interface ObliquePlane {
        void setShadowsEnabled(boolean enabled);

        void setTerrainDiffMode(boolean enabled);

        /** Marks all resident/demanded 2.5D base tiles stale so they recompose in place. */
        void invalidateAllBaseTiles();

        /** Re-marks visible chunks for shell extraction after the quality tier changes. */
        void recaptureShellsInView();
    }

    private final ConfluxConfig config;
    private final BooleanSupplier predictionAllowed;
    private final PredictionTiles predictionTiles;
    private final TerrainPlanes terrain;
    private final ObliquePlane oblique;
    private final Consumer<PredictionBackend> engineConfigurer;
    private final Runnable autoBenchmark;
    private final Runnable configSaver;
    private final Runnable resourceReloadRefresh;
    private final Consumer<Runnable> renderThreadExecutor;
    private final List<Runnable> mapColorStyleListeners = new ArrayList<>();
    private final List<Runnable> voidColumnColorListeners = new ArrayList<>();
    private final List<Runnable> terrainRecaptureListeners = new ArrayList<>();
    /**
     * Last values actually applied through this controller, tracked independently from
     * {@code config} so callers that mutate {@code config} before invoking {@code on*Changed()}
     * still trigger a reload, while duplicate calls with the already-applied value are no-ops.
     * A marker advances only once its apply steps have returned, so an apply that threw part-way
     * is retried by the next call instead of being swallowed as a duplicate.
     */
    private MapColorStyle appliedMapColorStyle;
    private ConfluxConfig.VoidColumnColor appliedVoidColumnColor;
    private boolean appliedNetherCeilingBedrockThickness;
    private ChunkShell.QualityTier appliedObliqueQualityTier;
    private boolean appliedObliqueShowPrediction;

    /**
     * @param engineConfigurer receives the already-resolved engine backend
     *                         ({@code GpuBackend.resolved(...)}) to push into the native engine
     */
    public MapAppearanceController(
        final ConfluxConfig config,
        final BooleanSupplier predictionAllowed,
        final PredictionTiles predictionTiles,
        final TerrainPlanes terrain,
        final ObliquePlane oblique,
        final Consumer<PredictionBackend> engineConfigurer,
        final Runnable autoBenchmark,
        final Runnable configSaver,
        final Runnable resourceReloadRefresh,
        final Consumer<Runnable> renderThreadExecutor
    ) {
        this.config = config;
        this.predictionAllowed = predictionAllowed;
        this.predictionTiles = predictionTiles;
        this.terrain = terrain;
        this.oblique = oblique;
        this.engineConfigurer = engineConfigurer;
        this.autoBenchmark = autoBenchmark;
        this.configSaver = configSaver;
        this.resourceReloadRefresh = resourceReloadRefresh;
        this.renderThreadExecutor = renderThreadExecutor;
        this.appliedMapColorStyle =
            config.mapColorStyle == null ? MapColorStyle.CONFLUX : config.mapColorStyle;
        this.appliedVoidColumnColor = config.voidColumnColor == null
            ? ConfluxConfig.VoidColumnColor.DARK_INDIGO
            : config.voidColumnColor;
        this.appliedNetherCeilingBedrockThickness = config.showNetherCeilingBedrockThickness;
        this.appliedObliqueQualityTier = config.obliqueQualityTier == null
            ? ChunkShell.QualityTier.STANDARD
            : config.obliqueQualityTier;
        this.appliedObliqueShowPrediction = config.obliqueShowPrediction;
    }

    /** Registers a listener notified only when the map colour style changes. */
    public MapAppearanceController addMapColorStyleListener(final Runnable listener) {
        mapColorStyleListeners.add(listener);
        return this;
    }

    /** Registers a listener notified only when the void-column colour changes. */
    public MapAppearanceController addVoidColumnColorListener(final Runnable listener) {
        voidColumnColorListeners.add(listener);
        return this;
    }

    /**
     * Registers a listener notified only when the Nether ceiling bedrock thickness toggle drops
     * the captured terrain and must re-capture the current view.
     */
    public MapAppearanceController addTerrainRecaptureListener(final Runnable listener) {
        terrainRecaptureListeners.add(listener);
        return this;
    }

    /**
     * Applies a prediction view mode. Refused without touching the config or disk when the server
     * forbids prediction. The plane is always synchronised to the target mode; {@code save} only
     * controls whether the config is persisted here.
     *
     * @return whether the change was accepted
     */
    public boolean setPredictionViewMode(final PredictionViewMode mode, final boolean save) {
        if (!predictionAllowed.getAsBoolean()) {
            return false;
        }
        final PredictionViewMode target = mode == null ? PredictionViewMode.EVERYWHERE : mode;
        config.predictionViewMode = target;
        predictionTiles.setViewMode(target);
        if (save) {
            configSaver.run();
        }
        return true;
    }

    /** Cycles the prediction view mode for a user action and persists it; refused when forbidden. */
    public boolean cyclePredictionViewMode() {
        if (!predictionAllowed.getAsBoolean()) {
            return false;
        }
        final PredictionViewMode current = config.predictionViewMode == null
            ? PredictionViewMode.EVERYWHERE
            : config.predictionViewMode;
        return setPredictionViewMode(current.next(), true);
    }

    /**
     * Forces a prediction-plane re-shade through the style epoch; no cache is cleared and
     * captured map textures remain resident. Refused when the server forbids prediction.
     *
     * @return whether the plane was re-shaded
     */
    public boolean reloadPredictionTiles() {
        if (!predictionAllowed.getAsBoolean()) {
            return false;
        }
        predictionTiles.bumpMapColorStyle();
        ConfluxMapMod.LOGGER.info("Prediction tiles re-shaded");
        return true;
    }

    /**
     * Changes the prediction engine backend. {@code AUTO} stores as the user's choice but
     * configures the engine with the resolved verdict, and switching to {@code AUTO} starts the
     * benchmark if this process has not run it yet.
     */
    public void setPredictionBackend(final PredictionBackend backend, final boolean save) {
        final PredictionBackend target = backend == null ? PredictionBackend.AUTO : backend;
        config.predictionBackend = target;
        engineConfigurer.accept(GpuBackend.resolved(target));
        if (target == PredictionBackend.AUTO) {
            autoBenchmark.run();
        }
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Restyles every rendered terrain plane: both planes re-shade in place through their style
     * epochs, resident textures stay until each tile's recomposed replacement uploads.
     */
    public void setMapColorStyle(final MapColorStyle style, final boolean save) {
        final MapColorStyle target = style == null ? MapColorStyle.CONFLUX : style;
        config.mapColorStyle = target;
        if (target != appliedMapColorStyle) {
            predictionTiles.setMapColorStyle(target);
            terrain.reloadMapColorStyle();
            appliedMapColorStyle = target;
            notifyAll(mapColorStyleListeners);
            ConfluxMapMod.LOGGER.info("Map color style changed to {}", target);
        }
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Restyles every rendered terrain plane after the void-column colour changes: both planes
     * re-shade in place through their void epochs, resident textures stay until each tile's
     * recomposed replacement uploads.
     */
    public void setVoidColumnColor(final ConfluxConfig.VoidColumnColor color, final boolean save) {
        final ConfluxConfig.VoidColumnColor target = color == null
            ? ConfluxConfig.VoidColumnColor.DARK_INDIGO
            : color;
        config.voidColumnColor = target;
        if (target != appliedVoidColumnColor) {
            predictionTiles.setVoidColumnColor(target);
            terrain.reloadVoidColumnColor();
            appliedVoidColumnColor = target;
            notifyAll(voidColumnColorListeners);
            ConfluxMapMod.LOGGER.info("Void column color changed to {}", target);
        }
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Invalidates the captured terrain after the Nether ceiling bedrock thickness toggle changes.
     * Predicted bedrock is flat regardless of this toggle, so only the captured plane is
     * invalidated, its textures are released on the render thread and the current view is
     * re-captured.
     */
    public void setNetherCeilingBedrockThickness(final boolean enabled, final boolean save) {
        config.showNetherCeilingBedrockThickness = enabled;
        if (enabled != appliedNetherCeilingBedrockThickness) {
            terrain.invalidateCompositions();
            renderThreadExecutor.accept(terrain::releaseTextures);
            terrain.recaptureCurrentView();
            appliedNetherCeilingBedrockThickness = enabled;
            notifyAll(terrainRecaptureListeners);
            ConfluxMapMod.LOGGER.info(
                "Nether ceiling bedrock thickness shading toggled to {}", enabled
            );
        }
        if (save) {
            configSaver.run();
        }
    }

    /** Toggles the 2.5D 5-slot shadow/AO/glow overlay and pushes it to the oblique plane. */
    public void setObliqueShadows(final boolean enabled, final boolean save) {
        config.obliqueShowShadows = enabled;
        oblique.setShadowsEnabled(enabled);
        ConfluxMapMod.LOGGER.info("2.5D shadows toggled to {}", enabled);
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Changes the 2.5D shell capture quality tier: visible chunks are re-extracted and every
     * oblique base tile is invalidated so the new shell detail is rasterized.
     */
    public void setObliqueQualityTier(final ChunkShell.QualityTier tier, final boolean save) {
        final ChunkShell.QualityTier target = tier == null ? ChunkShell.QualityTier.STANDARD : tier;
        config.obliqueQualityTier = target;
        if (target != appliedObliqueQualityTier) {
            oblique.recaptureShellsInView();
            oblique.invalidateAllBaseTiles();
            appliedObliqueQualityTier = target;
            ConfluxMapMod.LOGGER.info("2.5D shell quality tier changed to {}", target);
            if (save) {
                configSaver.run();
            }
        }
    }

    /** Toggles the 2.5D terrain modification diff overlay and invalidates affected base tiles. */
    public void setObliqueTerrainDiff(final boolean enabled, final boolean save) {
        config.obliqueTerrainDiff = enabled;
        oblique.setTerrainDiffMode(enabled);
        ConfluxMapMod.LOGGER.info("2.5D terrain diff toggled to {}", enabled);
        if (save) {
            configSaver.run();
        }
    }

    /** Toggles unexplored cubiomes terrain continuation and invalidates all oblique base tiles. */
    public void setObliqueShowPrediction(final boolean enabled, final boolean save) {
        config.obliqueShowPrediction = enabled;
        if (enabled != appliedObliqueShowPrediction) {
            oblique.invalidateAllBaseTiles();
            appliedObliqueShowPrediction = enabled;
            ConfluxMapMod.LOGGER.info("2.5D prediction overlay toggled to {}", enabled);
        }
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Updates the 2.5D daylight atmosphere source: automatic world-clock tracking or a fixed
     * manual hour (clamped to 0..22 and snapped to an even 2-hour step). Base tiles are
     * time-invariant, so nothing is invalidated here.
     */
    public void setObliqueDaylight(final boolean auto, final int manualHour, final boolean save) {
        config.obliqueAutoDaylight = auto;
        config.obliqueManualHour = Math.max(0, Math.min(22, manualHour)) & ~1;
        ConfluxMapMod.LOGGER.info(
            "2.5D daylight mode set to {} (manual hour {})", auto, config.obliqueManualHour
        );
        if (save) {
            configSaver.run();
        }
    }

    /** Applies a map quality tier to the config and the prediction plane's cache limits. */
    public void setMapQuality(final ConfluxConfig.MapQuality quality, final boolean save) {
        final ConfluxConfig.MapQuality target = quality == null
            ? ConfluxConfig.MapQuality.BALANCED
            : quality;
        config.mapQuality = target;
        predictionTiles.setMapQuality(target);
        if (save) {
            configSaver.run();
        }
    }

    /**
     * Refreshes everything derived from client resources after a resource reload: the prediction
     * palette and material profiles are rebuilt first, then the prediction plane re-shades when
     * the server permits prediction.
     */
    public void onClientResourcesReloaded() {
        resourceReloadRefresh.run();
        reloadPredictionTiles();
    }

    private static void notifyAll(final List<Runnable> listeners) {
        for (final Runnable listener : listeners) {
            listener.run();
        }
    }
}
