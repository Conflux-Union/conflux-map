package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.config.ConfigIo;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.portal.PortalKind;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.mc.net.WebMapClient;
import cn.net.rms.confluxmap.server.web.ServerSetting;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import java.util.function.DoubleSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/**
 * Builds the settings screen's widget rows: the generic toggle/enum/slider/action
 * row factories, the non-interactive section headers that visually group long
 * category lists, and the per-category row wiring for every {@link ConfluxConfig}
 * field. Owns the per-rebuild input widget lists ({@code tick}ing sliders and
 * text fields, and the static labels drawn beside portal-icon text fields) so
 * {@link ConfigScreen} only has to orchestrate tabs, scrolling and policy state.
 * Every row mutates and saves the shared config immediately.
 */
final class ConfigRows {
    private static final String RELIEF_UPSTREAM_URL = "https://github.com/SunkenInTime/diorama";
    private static final int SECTION_TEXT_COLOR = 0xFFA0A0A0;
    private static final int SECTION_LINE_COLOR = 0xFF3A3A3A;
    private static final int ICON_TEXT_COLOR = 0xFFE0E0E0;
    /**
     * One built row: every widget that fades together during a tab switch or the open
     * stagger, in build order. The slot carries the row's current fade alpha so the
     * drawn labels beside it read the exact value the widgets render with — button rows
     * keep {@link RowButton#rowAlpha()} in lockstep, rows without a button have the
     * screen drive their widgets' alpha and this field together.
     */
    static final class RowSlot {
        private final int y;
        private final RowButton button;
        private final List<ClickableWidget> widgets;
        private float fade = 1.0f;

        RowSlot(final int y, final RowButton button, final List<ClickableWidget> widgets) {
            this.y = y;
            this.button = button;
            this.widgets = widgets;
        }

        int y() {
            return y;
        }

        RowButton button() {
            return button;
        }

        List<ClickableWidget> widgets() {
            return widgets;
        }

        float fade() {
            return fade;
        }

        void setFade(final float fade) {
            this.fade = fade;
        }
    }

    /** One drawn label captured for the retire act, plus the row whose fade drives its alpha. */
    record RetiringLabel(int y, String key, RowSlot followRow, boolean iconTexture) {
    }

    /** Immutable copy of a tab's rows and labels, alive across the landing rebuild. */
    record RetireSnapshot(List<RowSlot> rows, List<RetiringLabel> labels) {
    }

    /** Resolves the fade alpha a drawn label inherits from a row. */
    interface RowAlpha {
        float alphaOf(RowSlot row);

        /**
         * The no-transition source: every label follows the screen's own reveal alpha.
         * On a settled screen that is 1.0 and labels keep their exact color; during a
         * close fade or a replayed open the labels dim with the screen like everything
         * else instead of holding full brightness over the fading rows.
         */
        RowAlpha FOLLOW_SCREEN = row -> GuiShapes.revealAlpha();
    }

    private final ConfigScreen screen;
    private final ConfluxConfig config;
    private final ConfigIo configIo;
    private ConfigSearch search;
    private ConfigScreen.Category rowCategory;
    private boolean measuring;

    private final List<SliderInput<?>> sliderInputs = new ArrayList<>();
    private final List<TextFieldWidget> textFields = new ArrayList<>();
    private final List<IconTextureLabel> iconTextureLabels = new ArrayList<>();
    private final List<SectionLabel> sectionLabels = new ArrayList<>();
    /** Rows in build order; the open stagger and the tab-switch acts fade each slot as one unit. */
    private final List<RowSlot> rowSlots = new ArrayList<>();

    /** Static label drawn beside a portal-icon text-field row; the row widget is the field itself. */
    private record IconTextureLabel(int y, String key) {
    }

    /** Non-interactive section header row drawn as a label above a divider line. */
    private record SectionLabel(int y, String key) {
    }

    ConfigRows(final ConfigScreen screen, final ConfluxConfig config, final ConfigIo configIo) {
        this.screen = screen;
        this.config = config;
        this.configIo = configIo;
    }

    private final ConfluxConfig defaults = new ConfluxConfig();
    private final cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.Options defaultOptions =
        new cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.Options();
    private boolean readingDefaults;

    // The same read-only getter computes both values, including ordinal and scaled sliders.
    private ConfluxConfig source() { return readingDefaults ? defaults : config; }

    private <T> T defaultValue(Supplier<T> getter) {
        readingDefaults = true;
        try {
            return getter.get();
        } finally {
            readingDefaults = false;
        }
    }

    private record Reset(String key, Runnable apply) {}
    private final java.util.Map<ClickableWidget, Reset> resets = new java.util.IdentityHashMap<>();
    private final java.util.Map<String, Runnable> undo = new java.util.HashMap<>();

    boolean clickSetting(double x, double y, int button) {
        for (var entry : resets.entrySet()) {
            var widget = entry.getKey();
            if (!widget.active || !Widgets.isVisible(widget) || !widget.isMouseOver(x, y)) continue;
            var reset = entry.getValue();
            if (button != MouseButtons.RIGHT) {
                if (button == MouseButtons.LEFT) undo.remove(reset.key());
                return false;
            }
            reset.apply().run();
            return true;
        }
        return false;
    }

    private <T> void setting(String key, Supplier<T> read, Consumer<T> write, Function<T, String> display) {
        if (!FullscreenMapScreen.supportsRelief()) return;
        final T initial = defaultValue(read);
        String label = display.apply(initial);
        if (label.isBlank()) label = ConfigValueLabels.resolvedText("confluxmap.config.empty_value");
        final String defaultLabel = label;
        Reset reset = new Reset(key, () -> {
            T previous = read.get();
            Runnable restore = undo.remove(key);
            if (!java.util.Objects.equals(previous, initial)) {
                write.accept(initial);
                undo.put(key, () -> write.accept(previous));
            } else if (restore != null) {
                restore.run();
            } else return;
            configIo.save(config);
            screen.rebuild();
        });
        for (var widget : rowSlots.get(rowSlots.size() - 1).widgets()) {
            if (!widget.active) continue;
            resets.put(widget, reset);
            screen.appendSettingTooltip(widget, () -> {
                if (!java.util.Objects.equals(read.get(), initial)) undo.remove(key);
                return Texts.translatable(undo.containsKey(key) ? "confluxmap.config.undo_default"
                    : "confluxmap.config.restore_default", defaultLabel);
            });
        }
    }

    /** Drops every per-rebuild input widget; called before the screen clears its children. */
    void clearInputs() {
        resets.clear();
        sliderInputs.clear();
        textFields.clear();
        iconTextureLabels.clear();
        sectionLabels.clear();
        rowSlots.clear();
    }

    /** The rebuilt rows, top to bottom; the open stagger and the tab-switch acts fade each slot as one unit. */
    List<RowSlot> rowSlots() {
        return rowSlots;
    }

    /**
     * Freezes the current rows and their drawn labels for the retire act. The snapshot's
     * widget lists are copied so the landing rebuild's {@code clearInputs()} cannot drop
     * what is still fading, and each label keeps the row whose fade it follows: the first
     * row under a section header, the same-row field for an icon-texture label.
     */
    RetireSnapshot takeRetireSnapshot() {
        final List<RowSlot> frozenRows = new ArrayList<>(rowSlots.size());
        for (final RowSlot slot : rowSlots) {
            frozenRows.add(new RowSlot(slot.y(), slot.button(), List.copyOf(slot.widgets())));
        }
        final List<RetiringLabel> frozenLabels = new ArrayList<>();
        for (final SectionLabel section : sectionLabels) {
            frozenLabels.add(new RetiringLabel(section.y(), section.key(), firstRowBelow(section.y()), false));
        }
        for (final IconTextureLabel icon : iconTextureLabels) {
            frozenLabels.add(new RetiringLabel(icon.y(), icon.key(), rowAt(icon.y()), true));
        }
        return new RetireSnapshot(List.copyOf(frozenRows), List.copyOf(frozenLabels));
    }

    private RowSlot firstRowBelow(final int y) {
        for (final RowSlot slot : rowSlots) {
            if (slot.y() > y) {
                return slot;
            }
        }
        return null;
    }

    private RowSlot rowAt(final int y) {
        for (final RowSlot slot : rowSlots) {
            if (slot.y() == y) {
                return slot;
            }
        }
        return null;
    }

    boolean scrollSizeInput(double x, double y, double amount) {
        for (final SliderInput<?> input : sliderInputs) {
            if (input.scrollAt(x, y, amount)) return true;
        }
        return false;
    }

    void tickInputs() {
        for (final SliderInput<?> sliderInput : sliderInputs) {
            sliderInput.tick();
        }
        for (final TextFieldWidget field : textFields) {
            Widgets.tick(field);
        }
    }

    /**
     * Draws the icon-texture labels beside their fields. Each label fades with the row slot
     * at its own y, so during a tab-switch act or the open stagger it follows its field;
     * with no fade running the source is {@link RowAlpha#FOLLOW_SCREEN} and the exact color
     * survives.
     */
    void drawIconTextureLabels(final GuiDraw draw, final RowAlpha alpha) {
        for (final IconTextureLabel rowLabel : iconTextureLabels) {
            final RowSlot field = rowAt(rowLabel.y());
            float fade = field != null ? alpha.alphaOf(field) : GuiShapes.revealAlpha();
            if (field != null && fieldGatedOff(field)) {
                // The box is visibility-gated (a TextFieldWidget cannot fade), so the label
                // must not outlive it: drop the label the moment its field drops.
                fade = 0f;
            }
            drawIconTextureLabel(draw, rowLabel.y(), rowLabel.key(), fade);
        }
    }

    /** True when every fading widget of the field row is visibility-gated off. */
    private static boolean fieldGatedOff(final RowSlot slot) {
        for (final ClickableWidget widget : slot.widgets()) {
            if (widget instanceof TextFieldWidget field && Widgets.isVisible(field)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Draws the section headers with their divider lines. Each fades with the first row
     * under it, so during a tab-switch act or the open stagger the header keeps its group;
     * with no act running the source is {@link RowAlpha#FOLLOW_SCREEN} and the exact colors
     * survive.
     */
    void drawSectionLabels(final GuiDraw draw, final RowAlpha alpha) {
        for (final SectionLabel section : sectionLabels) {
            // A header at the viewport edge can have no visible row under it; it then
            // has no row fade to follow and dims with the screen like every other label.
            final RowSlot follow = firstRowBelow(section.y());
            drawSectionLabel(
                draw, section.y(), section.key(),
                follow != null ? alpha.alphaOf(follow) : GuiShapes.revealAlpha()
            );
        }
    }

    /**
     * Draws a retire snapshot's labels while their rows fade out: section headers with
     * their divider lines, and the portal icon-texture labels, each fading with its
     * followed row. Used instead of the live lists during act 1 — a rebuild clears
     * those mid-act, and before one they hold exactly the labels that are retiring.
     */
    void drawRetiringLabels(final GuiDraw draw, final RetireSnapshot snapshot, final RowAlpha alpha) {
        for (final RetiringLabel label : snapshot.labels()) {
            float fade = label.followRow() != null
                ? alpha.alphaOf(label.followRow())
                : GuiShapes.revealAlpha();
            if (label.iconTexture() && label.followRow() != null && fieldGatedOff(label.followRow())) {
                fade = 0f;
            }
            if (label.iconTexture()) {
                drawIconTextureLabel(draw, label.y(), label.key(), fade);
            } else {
                drawSectionLabel(draw, label.y(), label.key(), fade);
            }
        }
    }

    /**
     * One section header's label and divider line, faded through a row-scoped reveal. The
     * scope is absolute like {@code RowButton}'s: pre-multiplying the color would fade the
     * label twice during the open stagger, where the frame-wide reveal is already running.
     */
    private void drawSectionLabel(final GuiDraw draw, final int y, final String key, final float fade) {
        final float ambient = GuiShapes.revealAlpha();
        GuiDraw.beginReveal(fade);
        try {
            final Text label = Texts.translatable(key);
            final int textY = y + 1;
            draw.drawTextWithShadow(
                screen.textRenderer(), label, screen.rowX(), textY, SECTION_TEXT_COLOR
            );
            final int lineHeight = screen.textRenderer().fontHeight;
            int lineY = textY + lineHeight + 2;
            if ("confluxmap.screen.config.section.relief".equals(key)) {
                draw.drawTextWithShadow(screen.textRenderer(), Texts.literal(RELIEF_UPSTREAM_URL),
                    screen.rowX(), lineY - 1, SECTION_TEXT_COLOR);
                lineY += lineHeight;
            }
            draw.fill(
                screen.rowX(), lineY, screen.rowX() + screen.rowWidth, lineY + 1,
                SECTION_LINE_COLOR
            );
        } finally {
            GuiDraw.beginReveal(ambient);
        }
    }

    /** One icon-texture label beside its field row, faded through the same row-scoped reveal. */
    private void drawIconTextureLabel(final GuiDraw draw, final int y, final String key, final float fade) {
        final float ambient = GuiShapes.revealAlpha();
        GuiDraw.beginReveal(fade);
        try {
            final Text label = Texts.translatable(key);
            draw.drawTextWithShadow(
                screen.textRenderer(), label, screen.rowX(),
                y + (ConfigScreen.ROW_HEIGHT - 2 - screen.textRenderer().fontHeight) / 2f,
                ICON_TEXT_COLOR
            );
        } finally {
            GuiDraw.beginReveal(ambient);
        }
    }

    /**
     * Builds the selected category's rows and returns the y coordinate one row
     * past the last built row (the caller derives the scrollable content height
     * from it).
     */
    int addRows() {
        final int rowsTop = screen.rowsTop();
        int y = rowsTop - screen.pane.scrollOffset();
        search = new ConfigSearch(screen.searchQuery());
        if (!search.active()) return addCategoryRows(screen.category, y);
        for (ConfigScreen.Category category : ConfigScreen.Category.values()) {
            measuring = true;
            int end;
            try {
                end = addCategoryRows(category, y);
            } finally {
                measuring = false;
            }
            if (end > y) {
                y = addVisibleSection(y, category.labelKey());
                y = addCategoryRows(category, y);
            }
        }
        return y;
    }

    private int addCategoryRows(ConfigScreen.Category category, int y) {
        rowCategory = category;
        switch (category) {
            case MINIMAP:
                y = addToggleRow(
                    y, "confluxmap.config.minimap.enabled",
                    () -> source().minimapEnabled, v -> config.minimapEnabled = v,
                    !screen.minimapRestrictedByServer,
                    screen.minimapRestrictedByServer
                        ? "confluxmap.screen.config.minimap.disabled_by_server"
                        : null
                );
                y = addActionRow(
                    y,
                    "confluxmap.config.minimap.position",
                    () -> MinecraftAccess.setScreen(MinecraftClient.getInstance(), new MinimapPositionScreen(screen, config, configIo))
                );
                y = addToggleRow(
                    y,
                    "confluxmap.config.minimap.hud_avoidance",
                    () -> source().minimapHudAvoidance,
                    v -> config.minimapHudAvoidance = v
                );
                y = addEnumRow(
                    y, "confluxmap.config.minimap.shape", ConfluxConfig.Shape.values(),
                    () -> source().minimapShape, v -> config.minimapShape = v, ConfigValueLabels::shapeKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.minimap.background_opacity",
                    ConfluxConfig.MIN_MINIMAP_BACKGROUND_OPACITY, ConfluxConfig.MAX_MINIMAP_BACKGROUND_OPACITY,
                    () -> source().minimapBackgroundOpacity, v -> config.minimapBackgroundOpacity = v,
                    ConfigValueLabels::percentText
                );
                y = addEnumRow(
                    y,
                    "confluxmap.config.player_marker.style",
                    ConfluxConfig.PlayerMarkerStyle.values(),
                    () -> source().playerMarkerStyle,
                    v -> config.playerMarkerStyle = v,
                    style -> screen.playerMarkerAccess.resourceOverride()
                        ? "confluxmap.value.player_marker.resource_pack"
                        : ConfigValueLabels.playerMarkerStyleKey(style),
                    screen.playerMarkerAccess.controlsActive(),
                    screen.playerMarkerAccess.tooltipKey()
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.minimap.size", 64, 256,
                    () -> source().minimapSize, v -> config.minimapSize = v, ConfigValueLabels::pxText
                );
                y = addToggleRow(y, "confluxmap.config.minimap.rotate", () -> source().minimapRotate, v -> config.minimapRotate = v);
                if (FullscreenMapScreen.supportsRelief()) {
                    y = addToggleRow(y, "confluxmap.config.minimap.follow_relief", () -> source().minimapFollowRelief, v -> {
                        config.minimapFollowRelief = v;
                        screen.rebuild();
                    });
                    y = addEnumRow(y, "confluxmap.config.minimap.light_rotation", ConfluxConfig.ReliefQuality.values(),
                        () -> source().minimapReliefQuality, v -> config.minimapReliefQuality = v,
                        ConfigRows::qualityKey, "confluxmap.config.relief.balanced.tooltip");
                    if (!config.minimapFollowRelief) {
                        y = addToggleRow(y, "confluxmap.config.minimap.relief", () -> source().minimapRelief, v -> config.minimapRelief = v);
                    }
                }
                y = addZoomRow(y);
                y = addToggleRow(y, "confluxmap.config.minimap.show_coordinates", () -> source().showCoordinates, v -> config.showCoordinates = v);
                y = addToggleRow(y, "confluxmap.config.minimap.show_biome", () -> source().showBiome, v -> config.showBiome = v);
                y = addToggleRow(y, "confluxmap.config.minimap.show_layer_label", () -> source().showLayerIndicator, v -> config.showLayerIndicator = v);
                break;
            case MAP:
                y = addActionRow(y, "confluxmap.cache.export", () -> MapCacheExportScreen.open(screen),
                    cn.net.rms.confluxmap.ConfluxMapClient.get().mapWorlds().current() != null, "confluxmap.cache.no_world");
                if (screen.mapDimensionKeyConfigurable()) {
                    y = addSectionRow(y, "confluxmap.screen.config.section.map_controls");
                    y = addKeybindRow(y, "confluxmap.config.map.dimension_key");
                    y = addActionRow(
                        y, "confluxmap.config.map.dimension_key_reset",
                        () -> {
                            config.mapDimensionKey = ConfluxConfig.DEFAULT_MAP_DIMENSION_KEY;
                            configIo.save(config);
                            screen.rebuild();
                        }
                    );
                }
                if (FullscreenMapScreen.supportsRelief()) {
                    y = addActionRow(y, "confluxmap.config.map.selection_border", () -> editSelectionColor(true));
                    y = addActionRow(y, "confluxmap.config.map.selection_fill", () -> editSelectionColor(false));
                    y = addSectionRow(y, "confluxmap.screen.config.section.relief");
                    y = addToggleRow(y, "confluxmap.config.relief.default", () -> source().reliefDefaultView, v -> config.reliefDefaultView = v);
                    y = addToggleRow(y, "confluxmap.config.relief.auto_range", () -> source().reliefAutoRange, v -> {
                        config.reliefAutoRange = v;
                        screen.rebuild();
                    });
                    y = addIntSliderRow(y, "confluxmap.config.relief.radius",
                        ConfluxConfig.MIN_RELIEF_RADIUS, ConfluxConfig.MAX_RELIEF_RADIUS, () -> source().reliefRadius,
                        v -> config.reliefRadius = v, v -> v + " (" + (2 * v + 1) + "×" + (2 * v + 1) + ")",
                        !config.reliefAutoRange, "confluxmap.config.relief.radius.auto");
                    y = addEnumRow(y, "confluxmap.config.relief.quality", ConfluxConfig.ReliefQuality.values(),
                        () -> source().reliefQuality, v -> config.reliefQuality = v,
                        ConfigRows::qualityKey, "confluxmap.config.relief.balanced.tooltip");
                    y = addToggleRow(y, "confluxmap.config.relief.rotation_lighting",
                        () -> source().reliefRotationLighting, v -> config.reliefRotationLighting = v);
                    y = addToggleRow(y, "confluxmap.config.relief.fill_from_save", () -> source().reliefFillFromSave, v -> config.reliefFillFromSave = v);
                    y = addToggleRow(y, "confluxmap.config.relief.save_north", () -> source().reliefSaveNorth, v -> config.reliefSaveNorth = v);
                    y = addToggleRow(y, "confluxmap.config.relief.save_east", () -> source().reliefSaveEast, v -> config.reliefSaveEast = v);
                    y = addToggleRow(y, "confluxmap.config.relief.save_south", () -> source().reliefSaveSouth, v -> config.reliefSaveSouth = v);
                    y = addToggleRow(y, "confluxmap.config.relief.save_west", () -> source().reliefSaveWest, v -> config.reliefSaveWest = v);
                    y = addToggleRow(y, "confluxmap.config.relief.caves", () -> source().reliefCaves, v -> config.reliefCaves = v);
                    y = addToggleRow(y, "confluxmap.config.relief.gpu", () -> source().reliefGpuBaking, v -> config.reliefGpuBaking = v);
                    y = addToggleRow(y, "confluxmap.config.relief.fog", () -> source().reliefFog, v -> config.reliefFog = v);
                    y = addToggleRow(y, "confluxmap.config.relief.fog_of_war", () -> source().reliefFogOfWar, v -> config.reliefFogOfWar = v);
                    y = addToggleRow(y, "confluxmap.config.relief.outlines", () -> source().reliefOutlines, v -> config.reliefOutlines = v);
                    y = addToggleRow(y, "confluxmap.config.relief.rounded_fog", () -> source().reliefRoundedFog, v -> config.reliefRoundedFog = v);
                }
                y = addSectionRow(y, "confluxmap.screen.config.section.fullscreen_zoom");
                y = addFullscreenZoomLimit(
                    y, "confluxmap.config.map.min_zoom",
                    ConfluxConfig.ORIGINAL_FULLSCREEN_MIN_ZOOM,
                    ConfluxConfig.MIN_FULLSCREEN_MIN_ZOOM_LIMIT_PERCENT,
                    () -> source().fullscreenMinZoomPercent, v -> config.fullscreenMinZoomPercent = v
                );
                y = addFullscreenZoomLimit(
                    y, "confluxmap.config.map.max_zoom",
                    ConfluxConfig.ORIGINAL_FULLSCREEN_MAX_ZOOM,
                    ConfluxConfig.MIN_FULLSCREEN_ZOOM_LIMIT_PERCENT,
                    () -> source().fullscreenMaxZoomPercent, v -> config.fullscreenMaxZoomPercent = v
                );
                y = addSectionRow(y, "confluxmap.screen.config.section.loaded_range");
                y = addToggleRow(y, "confluxmap.config.map.loaded_range_visible",
                    () -> source().fullscreenLoadedRangeVisible, value -> config.fullscreenLoadedRangeVisible = value);
                y = addEnumRow(
                    y, "confluxmap.config.map.loaded_range_style", ConfluxConfig.LoadedRangeStyle.values(),
                    () -> source().fullscreenLoadedRangeStyle, value -> config.fullscreenLoadedRangeStyle = value,
                    value -> "confluxmap.value.loaded_range." + value.name().toLowerCase(java.util.Locale.ROOT)
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.map.unloaded_brightness", 0, 100,
                    () -> source().fullscreenUnloadedBrightnessPercent,
                    value -> config.fullscreenUnloadedBrightnessPercent = value,
                    ConfigValueLabels::percentText, "confluxmap.config.map.unloaded_brightness.tooltip"
                );
                y = addMapPhotoOptions(y);
                y = addSectionRow(y, "confluxmap.screen.config.section.layers");
                y = addEnumRow(
                    y, "confluxmap.config.layers.override", ConfluxConfig.LayerOverride.values(),
                    () -> source().layerOverride, v -> config.layerOverride = v, ConfigValueLabels::layerOverrideKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.layers.cave_slice_y", 0, 255,
                    () -> source().caveSliceY, v -> config.caveSliceY = v, ConfigValueLabels::plainText
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.layers.nether_slice_y", 0, 127,
                    () -> source().netherSliceY, v -> config.netherSliceY = v, ConfigValueLabels::plainText
                );
                y = addSectionRow(y, "confluxmap.screen.config.section.map_style");
                y = addToggleRow(
                    y, "confluxmap.config.map.dynamic_lighting", () -> source().dynamicLighting, v -> config.dynamicLighting = v
                );
                y = addToggleRow(
                    y, "confluxmap.config.map.bedrock_thickness_shading",
                    () -> source().showNetherCeilingBedrockThickness,
                    v -> {
                        config.showNetherCeilingBedrockThickness = v;
                        ConfluxMapClient.get().onNetherCeilingBedrockThicknessChanged();
                    }
                );
                y = addEnumRow(
                    y, "confluxmap.config.map.color_style", MapColorStyle.values(),
                    () -> source().mapColorStyle,
                    v -> {
                        config.mapColorStyle = v;
                        ConfluxMapClient.get().onMapColorStyleChanged();
                    },
                    ConfigValueLabels::mapColorStyleKey
                );
                y = addEnumRow(
                    y, "confluxmap.config.map.void_color", ConfluxConfig.VoidColumnColor.values(),
                    () -> source().voidColumnColor,
                    v -> {
                        config.voidColumnColor = v;
                        ConfluxMapClient.get().onVoidColumnColorChanged();
                    },
                    ConfigValueLabels::voidColumnColorKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.map.quality", 0, ConfluxConfig.MapQuality.values().length - 1,
                    () -> source().mapQuality.ordinal(),
                    v -> {
                        config.mapQuality = ConfluxConfig.MapQuality.values()[Math.max(0, Math.min(ConfluxConfig.MapQuality.values().length - 1, v))];
                        final ConfluxMapClient client = ConfluxMapClient.get();
                        if (client != null && client.predictionTileService() != null) {
                            client.predictionTileService().setMapQuality(config.mapQuality);
                        }
                    },
                    ConfigValueLabels::mapQualitySliderText
                );
                y = addToggleRow(y, "confluxmap.config.fullmap.chunk_grid", () -> source().fullmapChunkGrid, v -> config.fullmapChunkGrid = v);
                y = addToggleRow(y, "confluxmap.config.fullmap.mca_backfill", () -> source().mcaBackfillEnabled, v -> config.mcaBackfillEnabled = v);
                y = addIntSliderRow(
                    y, "confluxmap.config.fullmap.chunk_grid_opacity", 0, 100,
                    () -> source().fullmapChunkGridOpacity, v -> config.fullmapChunkGridOpacity = v,
                    ConfigValueLabels::percentText
                );
                break;
            case MARKERS:
                y = addSectionRow(y, "confluxmap.screen.config.section.icon_sizes");
                if (!search.active()) {
                    y = addWaypointMapIconSizeRow(y);
                    final String markerStructureReason = screen.predictionAccess.disabledReasonKey(
                        PredictionControl.STRUCTURES
                    );
                    y = addStructureIconSizeRow(y, markerStructureReason);
                }
                y = addIntSliderRow(
                    y, "confluxmap.config.portals.icon_size",
                    ConfluxConfig.MIN_PORTAL_ICON_SIZE, ConfluxConfig.MAX_PORTAL_ICON_SIZE,
                    () -> source().portalIconSize, v -> config.portalIconSize = v,
                    ConfigValueLabels::pxText
                );
                if (!search.active()) {
                    y = addRadarIconSizeRow(
                        y, screen.radarAccess.controlsActive(), screen.radarAccess.tooltipKey()
                    );
                }
                y = addIntSliderRow(
                    y, "confluxmap.config.player_trail.dot_size",
                    ConfluxConfig.MIN_PLAYER_TRAIL_DOT_SIZE,
                    ConfluxConfig.MAX_PLAYER_TRAIL_DOT_SIZE,
                    () -> source().playerTrailDotSize,
                    v -> config.playerTrailDotSize = v,
                    ConfigValueLabels::pxText
                );
                y = addSectionRow(y, "confluxmap.screen.config.section.portals");
                y = addToggleRow(
                    y, "confluxmap.config.portals.enabled",
                    () -> source().portalMarkersEnabled,
                    v -> {
                        config.portalMarkersEnabled = v;
                        if (v) {
                            ConfluxMapClient.get().portalScanService().requestLoadedChunkScan();
                        }
                    }
                );
                y = addToggleRow(
                    y, "confluxmap.config.portals.show_icons",
                    () -> source().portalIconsEnabled, v -> config.portalIconsEnabled = v
                );
                y = addToggleRow(y, "confluxmap.map.layers.nether_portals",
                    () -> source().fullscreenNetherPortalsVisible,
                    v -> config.fullscreenNetherPortalsVisible = v);
                y = addToggleRow(y, "confluxmap.map.layers.end_gateways",
                    () -> source().fullscreenEndGatewaysVisible,
                    v -> config.fullscreenEndGatewaysVisible = v);
                y = addIconTextureRow(
                    y, "confluxmap.config.portals.icon_texture.nether", PortalKind.NETHER_PORTAL
                );
                y = addIconTextureRow(
                    y, "confluxmap.config.portals.icon_texture.end", PortalKind.END_PORTAL
                );
                y = addIconTextureRow(
                    y, "confluxmap.config.portals.icon_texture.gateway", PortalKind.END_GATEWAY
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.portals.icon_opacity",
                    ConfluxConfig.MIN_PORTAL_ICON_OPACITY, ConfluxConfig.MAX_PORTAL_ICON_OPACITY,
                    () -> source().portalIconOpacity, v -> config.portalIconOpacity = v,
                    ConfigValueLabels::percentText
                );
                y = addToggleRow(
                    y, "confluxmap.config.portals.chunk_highlight",
                    () -> source().portalChunkHighlightEnabled, v -> config.portalChunkHighlightEnabled = v
                );
                y = addEnumRow(
                    y, "confluxmap.config.portals.highlight_color",
                    ConfluxConfig.PortalHighlightColor.values(),
                    () -> source().portalHighlightColor, v -> config.portalHighlightColor = v,
                    ConfigValueLabels::portalHighlightColorKey
                );
                y = addDecimalSliderRow(
                    y, "confluxmap.config.portals.icon_detail_limit",
                    ConfluxConfig.MIN_PORTAL_ICON_HIDE_ZOOM, ConfluxConfig.MAX_PORTAL_ICON_HIDE_ZOOM,
                    DecimalSliderValue.CONTINUOUS,
                    () -> source().portalIconHideZoom, v -> config.portalIconHideZoom = v,
                    ConfigValueLabels::structureIconDetailLimitText, true, null
                );
                y = addToggleRow(
                    y, "confluxmap.config.player_trail.enabled",
                    () -> source().playerTrailEnabled, v -> config.playerTrailEnabled = v
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.player_trail.duration",
                    ConfluxConfig.MIN_PLAYER_TRAIL_DURATION_SECONDS,
                    ConfluxConfig.MAX_PLAYER_TRAIL_DURATION_SECONDS,
                    () -> source().playerTrailDurationSeconds,
                    v -> config.playerTrailDurationSeconds = v,
                    ConfigValueLabels::secondsText
                );
                y = addToggleRow(
                    y, "confluxmap.config.minimap.annotations",
                    () -> source().annotationsOnHud, v -> config.annotationsOnHud = v
                );
                break;
            case RADAR:
                final boolean radarControlsActive = screen.radarAccess.controlsActive();
                final String radarTooltipKey = screen.radarAccess.tooltipKey();
                y = addToggleRow(
                    y, "confluxmap.config.radar.enabled",
                    () -> source().radarEnabled, v -> config.radarEnabled = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addEnumRow(
                    y, "confluxmap.config.radar.display_mode",
                    ConfluxConfig.RadarDisplayMode.values(),
                    () -> source().radarDisplayMode, v -> config.radarDisplayMode = v,
                    ConfigValueLabels::radarDisplayModeKey,
                    radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.show_players",
                    () -> source().radarShowPlayers, v -> config.radarShowPlayers = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.show_hostile",
                    () -> source().radarShowHostile, v -> config.radarShowHostile = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.show_passive",
                    () -> source().radarShowPassive, v -> config.radarShowPassive = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.show_other",
                    () -> source().radarShowOther, v -> config.radarShowOther = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addActionRow(
                    y,
                    "confluxmap.config.radar.entity_visibility",
                    () -> MinecraftAccess.setScreen(
                        MinecraftClient.getInstance(),
                        new RadarEntityVisibilityScreen(screen, config, configIo)
                    ),
                    radarControlsActive,
                    radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.show_player_names",
                    () -> source().radarShowPlayerNames, v -> config.radarShowPlayerNames = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.always_show_player_names",
                    () -> source().radarAlwaysShowPlayerNames,
                    v -> config.radarAlwaysShowPlayerNames = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.radar.max_entities", 1, 500,
                    () -> source().radarMaxEntities, v -> config.radarMaxEntities = v,
                    ConfigValueLabels::plainText, radarControlsActive, radarTooltipKey
                );
                y = addToggleRow(
                    y, "confluxmap.config.radar.player_icon_outline",
                    () -> source().radarPlayerIconOutlineEnabled,
                    v -> config.radarPlayerIconOutlineEnabled = v,
                    radarControlsActive, radarTooltipKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.radar.icon_outline_thickness",
                    ConfluxConfig.MIN_RADAR_ICON_OUTLINE_THICKNESS,
                    ConfluxConfig.MAX_RADAR_ICON_OUTLINE_THICKNESS,
                    () -> source().radarIconOutlineThickness,
                    v -> config.radarIconOutlineThickness = v,
                    ConfigValueLabels::pxText, radarControlsActive, radarTooltipKey
                );
                y = addRadarIconSizeRow(y, radarControlsActive, radarTooltipKey);
                y = addIntSliderRow(
                    y, "confluxmap.config.radar.player_highlight_ghost_duration",
                    ConfluxConfig.MIN_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS,
                    ConfluxConfig.MAX_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS,
                    () -> source().radarPlayerHighlightGhostSeconds,
                    v -> config.radarPlayerHighlightGhostSeconds = v,
                    ConfigValueLabels::secondsText, radarControlsActive, radarTooltipKey
                );
                break;
            case WAYPOINTS:
                y = addWaypointEnhancements(y);
                y = addSectionRow(y, "confluxmap.screen.config.section.teleport");
                y = addActionRow(
                    y,
                    "confluxmap.config.waypoints.teleport_command",
                    () -> MinecraftAccess.setScreen(
                        MinecraftClient.getInstance(),
                        new TeleportCommandScreen(screen, config, configIo)
                    )
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.teleport_close_map",
                    () -> source().teleportCloseMap, v -> config.teleportCloseMap = v
                );
                y = addSectionRow(y, "confluxmap.screen.config.section.visibility");
                final boolean waypointsUsable = !screen.waypointsRestrictedByServer;
                final String waypointsTooltip = waypointsUsable
                    ? null : "confluxmap.screen.config.waypoints.disabled_by_server";
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.show_local",
                    () -> source().localWaypointsVisible, v -> config.localWaypointsVisible = v,
                    waypointsUsable, waypointsTooltip
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.show_cross_world",
                    () -> source().crossWorldWaypointsVisible, v -> config.crossWorldWaypointsVisible = v,
                    waypointsUsable, waypointsTooltip
                );
                if (screen.sharedAvailability.visible()) {
                    y = addToggleRow(
                        y, "confluxmap.config.waypoints.show_shared",
                        () -> source().sharedWaypointsVisible, v -> config.sharedWaypointsVisible = v,
                        waypointsUsable && screen.sharedAvailability.ready(),
                        screen.sharedAvailability.disabledByServer()
                            ? "confluxmap.shared_waypoints.disabled_by_server"
                            : waypointsTooltip
                    );
                }
                y = addWaypointMapIconSizeRow(y);
                y = addSectionRow(y, "confluxmap.screen.config.section.waypoint_list");
                y = addEnumRow(
                    y, "confluxmap.config.waypoints.list_default_tab",
                    ConfluxConfig.WaypointListTab.values(),
                    () -> source().waypointListDefaultTab, v -> config.waypointListDefaultTab = v,
                    ConfigValueLabels::waypointListTabKey
                );
                y = addEnumRow(
                    y, "confluxmap.config.waypoints.list_default_dimension",
                    ConfluxConfig.WaypointListDefaultDimension.values(),
                    () -> source().waypointListDefaultDimension,
                    v -> config.waypointListDefaultDimension = v,
                    ConfigValueLabels::waypointListDefaultDimensionKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.waypoints.death_points_kept", 0, 50,
                    () -> source().deathPointsKept, v -> config.deathPointsKept = v, ConfigValueLabels::plainText
                );
                y = addSectionRow(y, "confluxmap.screen.config.section.in_world_rendering");
                y = addIntSliderRow(
                    y, "confluxmap.config.waypoints.render_distance", 0, 100_000,
                    () -> source().waypointRenderDistance, v -> config.waypointRenderDistance = v, ConfigValueLabels::renderDistanceText
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.edge_indicators",
                    () -> source().waypointEdgeIndicatorsEnabled, v -> config.waypointEdgeIndicatorsEnabled = v
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.beams_enabled",
                    () -> source().waypointBeamsEnabled, v -> config.waypointBeamsEnabled = v
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.labels_enabled",
                    () -> source().waypointLabelsEnabled, v -> config.waypointLabelsEnabled = v
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.waypoints.label_opacity",
                    ConfluxConfig.MIN_WAYPOINT_ICON_OPACITY, ConfluxConfig.MAX_WAYPOINT_ICON_OPACITY,
                    () -> source().waypointIconOpacity, v -> config.waypointIconOpacity = v,
                    ConfigValueLabels::percentText
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.waypoints.highlight_dim_opacity",
                    ConfluxConfig.MIN_WAYPOINT_HIGHLIGHT_DIM_OPACITY,
                    ConfluxConfig.MAX_WAYPOINT_HIGHLIGHT_DIM_OPACITY,
                    () -> source().waypointHighlightDimOpacity,
                    v -> config.waypointHighlightDimOpacity = v,
                    ConfigValueLabels::percentText
                );
                y = addToggleRow(
                    y, "confluxmap.config.waypoints.highlight_cross_dimension",
                    () -> source().highlightCrossDimensionVisible,
                    v -> config.highlightCrossDimensionVisible = v
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.waypoints.label_scale",
                    ConfluxConfig.MIN_WAYPOINT_LABEL_SCALE_PERCENT,
                    ConfluxConfig.MAX_WAYPOINT_LABEL_SCALE_PERCENT,
                    () -> source().waypointLabelScalePercent,
                    v -> config.waypointLabelScalePercent = v,
                    ConfigValueLabels::percentText
                );
                break;
            case PREDICTION:
                final String underlayReason = screen.predictionAccess.disabledReasonKey(
                    PredictionControl.UNDERLAY
                );
                final String syncReason = screen.predictionAccess.disabledReasonKey(
                    PredictionControl.NETWORK_SYNC
                );
                final String structureReason = screen.predictionAccess.disabledReasonKey(
                    PredictionControl.STRUCTURES
                );
                y = addActionRow(
                    y,
                    "confluxmap.config.prediction.manual_seed",
                    () -> MinecraftAccess.setScreen(
                        MinecraftClient.getInstance(), new ManualSeedScreen(screen)
                    ),
                    screen.manualSeedAvailable,
                    screen.manualSeedAvailable ? null : "confluxmap.screen.config.prediction.seed_disabled_by_server"
                );
                y = addToggleRow(
                    y, "confluxmap.config.prediction.enabled",
                    () -> source().predictionEnabled, v -> config.predictionEnabled = v,
                    underlayReason == null, underlayReason
                );
                y = addToggleRow(
                    y, "confluxmap.config.prediction.network_sync",
                    () -> source().predictionNetworkSync, v -> config.predictionNetworkSync = v,
                    syncReason == null, syncReason
                );
                y = addToggleRow(
                    y, "confluxmap.config.prediction.show_structures",
                    () -> source().predictionShowStructures, v -> config.predictionShowStructures = v,
                    structureReason == null, structureReason
                );
                y = addDecimalSliderRow(
                    y, "confluxmap.config.prediction.structure_icon_detail_limit",
                    ConfluxConfig.MIN_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM,
                    ConfluxConfig.MAX_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM,
                    DecimalSliderValue.CONTINUOUS,
                    () -> source().predictionStructureIconHideZoom,
                    v -> config.predictionStructureIconHideZoom = v,
                    ConfigValueLabels::structureIconDetailLimitText,
                    structureReason == null, structureReason
                );
                y = addStructureIconSizeRow(y, structureReason);
                y = addToggleRow(
                    y, "confluxmap.config.prediction.structure_border_enabled",
                    () -> source().predictionStructureBorderEnabled,
                    v -> config.predictionStructureBorderEnabled = v,
                    structureReason == null, structureReason
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.prediction.structure_border_thickness",
                    ConfluxConfig.MIN_STRUCTURE_BORDER_THICKNESS,
                    ConfluxConfig.MAX_STRUCTURE_BORDER_THICKNESS,
                    () -> source().predictionStructureBorderThickness,
                    v -> config.predictionStructureBorderThickness = v,
                    ConfigValueLabels::pxText,
                    structureReason == null, structureReason
                );
                y = addEnumRow(
                    y, "confluxmap.config.prediction.structure_candidate_border_color",
                    ConfluxConfig.StructureBorderColor.values(),
                    () -> source().predictionStructureCandidateBorderColor,
                    v -> config.predictionStructureCandidateBorderColor = v,
                    ConfigValueLabels::structureBorderColorKey,
                    structureReason == null, structureReason
                );
                y = addEnumRow(
                    y, "confluxmap.config.prediction.structure_verified_border_color",
                    ConfluxConfig.StructureBorderColor.values(),
                    () -> source().predictionStructureVerifiedBorderColor,
                    v -> config.predictionStructureVerifiedBorderColor = v,
                    ConfigValueLabels::structureBorderColorKey,
                    structureReason == null, structureReason
                );
                y = addEnumRow(
                    y, "confluxmap.config.prediction.view_mode", PredictionViewMode.values(),
                    () -> source().predictionViewMode,
                    v -> {
                        config.predictionViewMode = v;
                        ConfluxMapClient.get().predictionTileService().setViewMode(v);
                    }, ConfigValueLabels::predictionViewModeKey,
                    underlayReason == null, underlayReason
                );
                y = addEnumRow(
                    y, "confluxmap.config.prediction.backend", PredictionBackend.values(),
                    () -> source().predictionBackend,
                    v -> {
                        config.predictionBackend = v;
                        // AUTO stores as the user's choice but configures the engine with the
                        // resolved verdict, and a switch to AUTO starts the benchmark if this
                        // process has not run it yet.
                        GpuBackend.configure(GpuBackend.resolved(v));
                        if (v == PredictionBackend.AUTO) {
                            ConfluxMapClient.get().ensureAutoBenchmark();
                        }
                    }, ConfigValueLabels::predictionBackendKey,
                    true, null
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.prediction.debounce", 100, 2000,
                    () -> source().predictionDebounceMs, v -> config.predictionDebounceMs = v,
                    ConfigValueLabels::plainText, underlayReason == null, underlayReason
                );
                break;
            case SERVER:
                if (WebMapClient.adminAllowed()) {
                    for (var group : ServerSetting.GROUPS) {
                        boolean heading = false;
                        for (var setting : group.settings()) {
                            if (!WebMapClient.hasSetting(setting.key())) continue;
                            String section = group.label();
                            if (WebMapClient.hasSetting("liveSettings")) {
                                if (section.equals("server_restart")) section = "server_runtime";
                                if (section.equals("server_web_restart")) section = "server_web_runtime";
                            }
                            if (!heading) y = addSectionRow(y, "confluxmap.webmap." + section);
                            heading = true;
                            y = addServerSettingRow(y, setting);
                        }
                    }
                    if (!WebMapClient.hasSetting("liveSettings")) {
                        y = addSectionRow(y, "confluxmap.webmap.server_file");
                        for (String key : List.of("enabled", "fullSyncEnabled", "shareSeed")) {
                            y = addFileSettingRow(y, key, key);
                        }
                    }
                    y = addSectionRow(y, "confluxmap.webmap.server_web_file");
                    for (String key : List.of("bindAddress", "port", "allowInsecureRemote",
                        "sharedGateway", "allowOperatorClientConfig", "favicon")) {
                        y = addFileSettingRow(y, key, "webMap." + key);
                    }
                } else {
                    y = addSectionRow(y, WebMapClient.serverConfigNoticeKey());
                }
                if (WebMapClient.flag("review")) {
                    y = addActionRow(y, "confluxmap.webmap.review", () -> MinecraftAccess.setScreen(
                        MinecraftClient.getInstance(), new WebMapReviewScreen(screen)));
                }
                break;
            case GENERAL:
                y = addSectionRow(y, "confluxmap.screen.config.section.interface");
                y = addToggleRow(
                    y, "confluxmap.config.interface.animations",
                    () -> source().uiTransitionsEnabled, v -> config.uiTransitionsEnabled = v
                );
                y = addEnumRow(
                    y, "confluxmap.config.interface.animation_speed",
                    ConfluxConfig.UiTransitionSpeed.values(),
                    () -> source().uiTransitionSpeed, v -> config.uiTransitionSpeed = v,
                    ConfigValueLabels::uiTransitionSpeedKey
                );
                y = addEnumRow(
                    y, "confluxmap.config.interface.control_style",
                    ConfluxConfig.ControlStyle.values(),
                    () -> source().controlStyle, v -> config.controlStyle = v,
                    ConfigValueLabels::controlStyleKey
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.performance.snapshot_budget", 1, 64,
                    () -> source().snapshotBudgetPerTick, v -> config.snapshotBudgetPerTick = v, ConfigValueLabels::plainText
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.performance.recapture_holdoff", 0, 100,
                    () -> source().recaptureHoldoffTicks, v -> config.recaptureHoldoffTicks = v,
                    ConfigValueLabels::plainText
                );
                y = addIntSliderRow(
                    y, "confluxmap.config.performance.gpu_tile_cache_limit", 16, 2048,
                    () -> source().gpuTileCacheLimit, v -> config.gpuTileCacheLimit = v, ConfigValueLabels::plainText
                );
                y = addEnumRow(
                    y, "confluxmap.config.performance.worker_threads",
                    ConfluxConfig.WorkerThreadMode.values(),
                    () -> source().workerThreadMode,
                    v -> {
                        config.workerThreadMode = v;
                        configIo.save(config);
                        // The custom-count row only exists in CUSTOM mode; rebuild so it
                        // appears or disappears under the button just clicked.
                        screen.rebuild();
                    },
                    ConfigValueLabels::workerThreadModeKey,
                    "confluxmap.config.performance.worker_threads.tooltip"
                );
                if (config.workerThreadMode == ConfluxConfig.WorkerThreadMode.CUSTOM) {
                    y = addIntSliderRow(
                        y, "confluxmap.config.performance.worker_thread_count",
                        ConfluxConfig.MIN_WORKER_THREADS, ConfluxConfig.MAX_WORKER_THREADS,
                        () -> source().workerThreadCount, v -> config.workerThreadCount = v,
                        ConfigValueLabels::plainText,
                        "confluxmap.config.performance.worker_threads.tooltip"
                    );
                }
                y = addToggleRow(
                    y, "confluxmap.config.performance.update_check",
                    () -> source().updateCheckEnabled, v -> config.updateCheckEnabled = v
                );
                break;
            default:
                break;
        }
        return y;
    }

    /**
     * Non-interactive section header that breaks a long category list into functional
     * groups. Occupies a full {@code ROW_HEIGHT} slot so scrolling stays row-aligned;
     * the label itself is drawn in {@code renderContents} like the icon-texture labels.
     */
    private int addSectionRow(final int y, final String labelKey) {
        return search.active() ? y : addVisibleSection(y, labelKey);
    }

    private int addVisibleSection(final int y, final String labelKey) {
        if (screen.rowVisible(y)) {
            sectionLabels.add(new SectionLabel(y, labelKey));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addMapPhotoOptions(int y) {
        final var memory = ConfluxMapClient.get().waypointListMemory();
        final var options = memory.options();
        final var modes = cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.MapPhotoMode.values();
        y = addSectionRow(y, "confluxmap.config.map.photos");
        y = addEnumRow(y, "confluxmap.config.map.screenshots", modes,
            () -> (readingDefaults ? defaultOptions : options).screenshotMode, mode -> { options.setScreenshotMode(mode); memory.save(); }, ConfigRows::photoModeKey);
        y = addEnumRow(y, "confluxmap.config.map.waypoint_photos", modes,
            () -> (readingDefaults ? defaultOptions : options).waypointPhotoMode, mode -> { options.waypointPhotoMode = mode; memory.save(); }, ConfigRows::photoModeKey);
        y = addToggleRow(y, "confluxmap.config.map.photo_gestures",
            () -> (readingDefaults ? defaultOptions : options).photoGestures, value -> { options.photoGestures = value; memory.save(); });
        return y;
    }

    private static String photoModeKey(cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.MapPhotoMode mode) {
        return "confluxmap.value.map_photo." + mode.name().toLowerCase(java.util.Locale.ROOT);
    }

    private int addWaypointEnhancements(int y) {
        final var memory = ConfluxMapClient.get().waypointListMemory();
        final var options = memory.options();
        y = addSectionRow(y, "confluxmap.screen.config.section.waypoint_enhancements");
        y = enhancementToggle(y, "favorites", () -> (readingDefaults ? defaultOptions : options).favorites, v -> options.favorites = v);
        y = enhancementToggle(y, "details", () -> (readingDefaults ? defaultOptions : options).details, v -> options.details = v);
        y = enhancementToggle(y, "images", () -> (readingDefaults ? defaultOptions : options).images, v -> options.images = v);
        y = enhancementToggle(y, "list_photo_preview", () -> (readingDefaults ? defaultOptions : options).listPhotoPreview, v -> options.listPhotoPreview = v);
        y = enhancementToggle(y, "compact", () -> (readingDefaults ? defaultOptions : options).compact, v -> options.compact = v);
        y = compactSizeRow(y, "confluxmap.enhancements.compact_width", options::compactWidthPercent, v -> { options.setCompactWidthPercent(v); memory.save(); });
        y = compactSizeRow(y, "confluxmap.enhancements.compact_height", options::compactHeightPercent, v -> { options.setCompactHeightPercent(v); memory.save(); });
        y = enhancementToggle(y, "both", () -> (readingDefaults ? defaultOptions : options).both, v -> options.both = v);
        y = enhancementToggle(y, "hover_actions", () -> (readingDefaults ? defaultOptions : options).hoverActions, v -> options.hoverActions = v);
        y = enhancementToggle(y, "source_priority", () -> (readingDefaults ? defaultOptions : options).sourcePriority, v -> options.sourcePriority = v);
        y = enhancementToggle(y, "local_first", () -> (readingDefaults ? defaultOptions : options).localFirst, v -> options.localFirst = v);
        y = enhancementToggle(y, "dimension", () -> (readingDefaults ? defaultOptions : options).dimension, v -> options.dimension = v);
        y = enhancementToggle(y, "distance", () -> (readingDefaults ? defaultOptions : options).distance, v -> options.distance = v);
        y = enhancementToggle(y, "quick_publish", () -> (readingDefaults ? defaultOptions : options).quickPublish, v -> options.quickPublish = v);
        y = enhancementToggle(y, "remember", () -> (readingDefaults ? defaultOptions : options).remember, v -> options.remember = v);
        y = enhancementToggle(y, "temporary_waypoint", () -> (readingDefaults ? defaultOptions : options).temporaryWaypoint, v -> options.temporaryWaypoint = v);
        y = enhancementToggle(y, "unknown_height_fallback", () -> (readingDefaults ? defaultOptions : options).unknownHeightFallback, v -> options.unknownHeightFallback = v);
        return addIntSliderRow(y, "confluxmap.enhancements.unknown_height", -2048, 4096,
            () -> (readingDefaults ? defaultOptions : options).unknownHeight, v -> { options.unknownHeight = v; memory.save(); }, ConfigValueLabels::plainText);
    }

    private int compactSizeRow(int y, String key, IntSupplier getter, IntConsumer setter) {
        return addIntSliderRow(y, key,
            cn.net.rms.confluxmap.core.waypoint.library.WaypointGridLayout.MIN_PERCENT,
            cn.net.rms.confluxmap.core.waypoint.library.WaypointGridLayout.MAX_PERCENT,
            getter, setter, ConfigValueLabels::percentText, true, null, null, true, null);
    }

    private int enhancementToggle(int y, String key, BooleanSupplier getter, Consumer<Boolean> setter) {
        return addToggleRow(y, "confluxmap.enhancements." + key, getter, value -> {
            setter.accept(value);
            ConfluxMapClient.get().waypointListMemory().save();
        });
    }

    private int addFileSettingRow(final int y, final String key, final String path) {
        final String label = "confluxmap.webmap." + key;
        if (!search.matches(label, null, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final Text caption = Texts.literal(Texts.translatable(label).getString() + " · " + path);
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2, caption, clicked -> {}
            ));
            button.active = false;
            screen.setDynamicHoverTooltip(button, () -> Texts.literal("config/confluxmap/server.json → " + path));
            rowSlots.add(new RowSlot(y, button, List.of(button)));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addServerSettingRow(final int y, final ServerSetting setting) {
        final String key = setting.key();
        final String label = "confluxmap.webmap." + key;
        if (!search.matches(label, null, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final String value = WebMapClient.setting(key);
            final String current = switch (setting.kind()) {
                case BOOLEAN -> Texts.translatable(Boolean.parseBoolean(value)
                    ? "confluxmap.value.on" : "confluxmap.value.off").getString();
                case CHOICE -> ServerSettingScreen.optionLabel(value).getString();
                default -> value.isEmpty() ? Texts.translatable("confluxmap.webmap.empty").getString() : value;
            };
            final Text caption = Texts.literal(Texts.translatable(label).getString() + " · " + current);
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2, caption,
                clicked -> {
                    if (!WebMapClient.canEditSettings()) return;
                    if (setting.kind() != ServerSetting.Kind.BOOLEAN || setting.requiresConfirmation()) {
                        MinecraftAccess.setScreen(MinecraftClient.getInstance(),
                            new ServerSettingScreen(screen, setting));
                    } else {
                        WebMapClient.setServerSetting(key,
                            Boolean.toString(!Boolean.parseBoolean(WebMapClient.setting(key))));
                    }
                }
            ));
            button.active = WebMapClient.canEditSettings();
            if (key.equals("allowRelief")) {
                screen.setHoverTooltip(button, "confluxmap.webmap.allowRelief.tooltip");
            } else if (setting.requiresConfirmation() || key.equals("predictionBackend")
                    || key.equals("checkForUpdates") || key.equals("webMap.enabled")) {
                screen.setHoverTooltip(button, label + ".tooltip");
            } else if (setting.kind() == ServerSetting.Kind.TEXT) {
                screen.setDynamicHoverTooltip(button, () -> caption);
            }
            rowSlots.add(new RowSlot(y, button, List.of(button)));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addToggleRow(final int y, final String labelKey, final BooleanSupplier getter, final Consumer<Boolean> setter) {
        return addToggleRow(y, labelKey, getter, setter, true);
    }

    private int addToggleRow(
        final int y,
        final String labelKey,
        final BooleanSupplier getter,
        final Consumer<Boolean> setter,
        final boolean active
    ) {
        return addToggleRow(y, labelKey, getter, setter, active, null);
    }

    private int addToggleRow(
        final int y,
        final String labelKey,
        final BooleanSupplier getter,
        final Consumer<Boolean> setter,
        final boolean active,
        final String disabledTooltipKey
    ) {
        if (!search.matches(labelKey, disabledTooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2,
                ConfigValueLabels.boolLabel(labelKey, getter.getAsBoolean()),
                b -> {
                    final boolean next = !getter.getAsBoolean();
                    setter.accept(next);
                    configIo.save(config);
                    b.setMessage(ConfigValueLabels.boolLabel(labelKey, next));
                }
            ));
            button.active = active;
            screen.setDisabledTooltip(button, disabledTooltipKey);
            rowSlots.add(new RowSlot(y, button, List.of(button)));
            setting(labelKey, getter::getAsBoolean, setter,
                value -> ConfigValueLabels.resolvedText(value ? "confluxmap.value.on" : "confluxmap.value.off"));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private <T> int addEnumRow(
        final int y,
        final String labelKey,
        final T[] values,
        final Supplier<T> getter,
        final Consumer<T> setter,
        final Function<T, String> valueKeyFn
    ) {
        return addEnumRow(y, labelKey, values, getter, setter, valueKeyFn, true, null, null);
    }

    private <T> int addEnumRow(
        final int y,
        final String labelKey,
        final T[] values,
        final Supplier<T> getter,
        final Consumer<T> setter,
        final Function<T, String> valueKeyFn,
        final String hoverTooltipKey
    ) {
        return addEnumRow(y, labelKey, values, getter, setter, valueKeyFn, true, null, hoverTooltipKey);
    }

    private <T> int addEnumRow(
        final int y,
        final String labelKey,
        final T[] values,
        final Supplier<T> getter,
        final Consumer<T> setter,
        final Function<T, String> valueKeyFn,
        final boolean active,
        final String disabledTooltipKey
    ) {
        return addEnumRow(y, labelKey, values, getter, setter, valueKeyFn, active, disabledTooltipKey, null);
    }

    private <T> int addEnumRow(
        final int y,
        final String labelKey,
        final T[] values,
        final Supplier<T> getter,
        final Consumer<T> setter,
        final Function<T, String> valueKeyFn,
        final boolean active,
        final String disabledTooltipKey,
        final String hoverTooltipKey
    ) {
        if (!search.matches(labelKey, hoverTooltipKey == null ? disabledTooltipKey : hoverTooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2,
                ConfigValueLabels.enumLabel(labelKey, getter.get(), valueKeyFn),
                b -> {
                    final T next = nextValue(values, getter.get());
                    setter.accept(next);
                    configIo.save(config);
                    b.setMessage(ConfigValueLabels.enumLabel(labelKey, next, valueKeyFn));
                }
            ));
            button.active = active;
            screen.setDisabledTooltip(button, disabledTooltipKey);
            screen.setHoverTooltip(button, hoverTooltipKey);
            rowSlots.add(new RowSlot(y, button, List.of(button)));
            setting(labelKey, getter, setter, v -> ConfigValueLabels.resolvedText(valueKeyFn.apply(v)));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    /**
     * Text row for one portal kind's custom icon texture. The field writes through to the
     * shared config on every keystroke; the screen's {@code onClose()} persists it. Input
     * is limited to resource-location characters so nothing invalid can be typed, and a
     * path that no loaded pack provides falls back to the built-in icon at draw time.
     */
    private int addIconTextureRow(final int y, final String labelKey, final PortalKind kind) {
        if (!search.matches(labelKey, "confluxmap.config.portals.icon_texture.tooltip", rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final Text label = Texts.translatable(labelKey);
            final int labelWidth = Math.min(screen.textRenderer().getWidth(label) + 6, screen.rowWidth / 2);
            final TextFieldWidget field = new TextFieldWidget(
                screen.textRenderer(), screen.rowX() + labelWidth, y,
                Math.max(80, screen.rowWidth - labelWidth), ConfigScreen.ROW_HEIGHT - 2, Texts.literal("")
            );
            field.setMaxLength(256);
            final String initialTexture = config.portalIconTexture(kind);
            Widgets.setText(field, initialTexture);
            //#if MC>=260100
            //$$ final String[] lastValid = {validIconTextureInput(initialTexture) ? initialTexture : ""};
            //$$ field.setResponder(text -> {
            //$$     if (validIconTextureInput(text)) {
            //$$         lastValid[0] = text;
            //$$         config.setPortalIconTexture(kind, text);
            //$$     } else {
            //$$         field.setValue(lastValid[0]);
            //$$     }
            //$$ });
            //#else
            field.setTextPredicate(ConfigRows::validIconTextureInput);
            Widgets.setChangedListener(field, text -> config.setPortalIconTexture(kind, text));
            //#endif
            screen.addRowWidget(field);
            screen.setHoverTooltip(field, "confluxmap.config.portals.icon_texture.tooltip");
            textFields.add(field);
            iconTextureLabels.add(new IconTextureLabel(y, labelKey));
            rowSlots.add(new RowSlot(y, null, List.of(field)));
            setting(labelKey, () -> source().portalIconTexture(kind), v -> config.setPortalIconTexture(kind, v),
                v -> v.isEmpty() ? ConfigValueLabels.resolvedText("confluxmap.config.empty_value") : v);
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    /** Vanilla resource-location charset with at most one namespace separator. */
    private static boolean validIconTextureInput(final String text) {
        if (text.indexOf(':') != text.lastIndexOf(':')) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            final boolean allowed = c == ':' || c == '_' || c == '.' || c == '-' || c == '/'
                || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    private int addFullscreenZoomLimit(
        final int y, final String labelKey, final double originalMultiplier,
        final int minPercent, final IntSupplier getter, final IntConsumer setter
    ) {
        final String tooltipKey = "confluxmap.config.map.zoom_limit.tooltip";
        return addIntSliderRow(
            y, labelKey, minPercent,
            ConfluxConfig.MAX_FULLSCREEN_ZOOM_LIMIT_PERCENT, getter, value -> {
                setter.accept(value);
                configIo.save(config);
            }, ConfigValueLabels::percentText, true, null, tooltipKey, true,
            () -> Texts.translatable(
                tooltipKey,
                FullscreenZoomLabel.formatMultiplier(originalMultiplier),
                FullscreenZoomLabel.formatMultiplier(
                    ConfluxConfig.fullscreenZoomLimit(originalMultiplier, getter.getAsInt(), minPercent)
                )
            )
        );
    }

    private int addZoomRow(final int y) {
        if (!search.matches("confluxmap.config.minimap.zoom", null, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2,
                ConfigValueLabels.zoomLabel(config.minimapZoomIndex),
                b -> {
                    config.cycleMinimapZoom();
                    configIo.save(config);
                    b.setMessage(ConfigValueLabels.zoomLabel(config.minimapZoomIndex));
                }
            ));
            rowSlots.add(new RowSlot(y, button, List.of(button)));
            setting("confluxmap.config.minimap.zoom", () -> source().minimapZoomIndex, v -> config.minimapZoomIndex = v,
                v -> ConfigValueLabels.zoomLabel(v).getString());
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addKeybindRow(final int y, final String labelKey) {
        final String tooltipKey = "confluxmap.config.map.dimension_key.tooltip";
        if (!search.matches(labelKey, tooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2,
                ConfigValueLabels.mapDimensionKeyLabel(
                    labelKey, screen.capturingMapDimensionKey(), config.mapDimensionKey
                ),
                ignored -> screen.toggleMapDimensionKeyCapture()
            ));
            screen.setHoverTooltip(button, tooltipKey);
            screen.mapDimensionKeyRowBuilt(button);
            rowSlots.add(new RowSlot(y, button, List.of(button)));
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private static String qualityKey(ConfluxConfig.ReliefQuality quality) {
        return "confluxmap.value.relief." + quality.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static String colorHex(int rgb) { return String.format("#%06X", rgb & 0xffffff); }

    private void editSelectionColor(boolean border) {
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), new WaypointColorPickerScreen(
            screen, border ? config.regionBorderColor : config.regionFillColor, value -> {
                if (border) config.regionBorderColor = value;
                else config.regionFillColor = value;
                configIo.save(config);
            }));
    }

    private int addActionRow(final int y, final String labelKey, final Runnable action) {
        return addActionRow(y, labelKey, action, true, null);
    }

    private int addActionRow(
        final int y,
        final String labelKey,
        final Runnable action,
        final boolean active,
        final String disabledTooltipKey
    ) {
        if (!search.matches(labelKey, disabledTooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final RowButton button = screen.addRowWidget(new RowButton(
                screen.rowX(), y, screen.rowWidth, ConfigScreen.ROW_HEIGHT - 2,
                Texts.translatable(labelKey), ignored -> action.run()
            ));
            button.active = active;
            screen.setDisabledTooltip(button, disabledTooltipKey);
            rowSlots.add(new RowSlot(y, button, List.of(button)));
            if (labelKey.equals("confluxmap.config.map.selection_border")) {
                setting(labelKey, () -> source().regionBorderColor, v -> config.regionBorderColor = v, ConfigRows::colorHex);
            } else if (labelKey.equals("confluxmap.config.map.selection_fill")) {
                setting(labelKey, () -> source().regionFillColor, v -> config.regionFillColor = v, ConfigRows::colorHex);
            }
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addIntSliderRow(
        final int y,
        final String labelKey,
        final int min,
        final int max,
        final IntSupplier getter,
        final IntConsumer setter,
        final IntFunction<String> valueText
    ) {
        return addIntSliderRow(y, labelKey, min, max, getter, setter, valueText, true);
    }

    private int addIntSliderRow(
        final int y,
        final String labelKey,
        final int min,
        final int max,
        final IntSupplier getter,
        final IntConsumer setter,
        final IntFunction<String> valueText,
        final String hoverTooltipKey
    ) {
        return addIntSliderRow(y, labelKey, min, max, getter, setter, valueText, true, null, hoverTooltipKey);
    }

    private int addIntSliderRow(
        final int y,
        final String labelKey,
        final int min,
        final int max,
        final IntSupplier getter,
        final IntConsumer setter,
        final IntFunction<String> valueText,
        final boolean active
    ) {
        return addIntSliderRow(y, labelKey, min, max, getter, setter, valueText, active, null);
    }

    private int addIntSliderRow(
        final int y,
        final String labelKey,
        final int min,
        final int max,
        final IntSupplier getter,
        final IntConsumer setter,
        final IntFunction<String> valueText,
        final boolean active,
        final String disabledTooltipKey
    ) {
        return addIntSliderRow(y, labelKey, min, max, getter, setter, valueText, active, disabledTooltipKey, null);
    }

    private int addIntSliderRow(
        final int y,
        final String labelKey,
        final int min,
        final int max,
        final IntSupplier getter,
        final IntConsumer setter,
        final IntFunction<String> valueText,
        final boolean active,
        final String disabledTooltipKey,
        final String hoverTooltipKey
    ) {
        return addIntSliderRow(y, labelKey, min, max, getter, value -> {
            setter.accept(value);
            configIo.save(config);
        }, valueText, active, disabledTooltipKey, hoverTooltipKey, false, null);
    }

    private int addIntSliderRow(
        final int y, final String labelKey, final int min, final int max,
        final IntSupplier getter, final IntConsumer setter, final IntFunction<String> valueText,
        final boolean active, final String disabledTooltipKey, final String hoverTooltipKey,
        final boolean wheelEnabled, final Supplier<Text> hoverTooltip
    ) {
        if (!search.matches(labelKey, hoverTooltipKey == null ? disabledTooltipKey : hoverTooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final SliderInput<Integer> sliderInput = new SliderInput<>(
                screen.textRenderer(),
                screen.rowX(),
                y,
                screen.rowWidth,
                ConfigScreen.ROW_HEIGHT - 2,
                new IntSliderValue(min, max, getter.getAsInt()),
                IntSliderValue.INTEGER_TEXT,
                IntSliderValue.MAX_TEXT_LENGTH,
                value -> setter.accept(value),
                value -> Texts.translatable(labelKey, valueText.apply(value))
            );
            sliderInput.setActive(active);
            if (wheelEnabled) sliderInput.enableWheel();
            sliderInputs.add(sliderInput);
            screen.addRowWidget(sliderInput.slider());
            screen.addRowWidget(sliderInput.input());
            screen.setDisabledTooltip(sliderInput.slider(), disabledTooltipKey);
            screen.setDisabledTooltip(sliderInput.input(), disabledTooltipKey);
            if (hoverTooltip != null) {
                screen.setDynamicHoverTooltip(sliderInput.slider(), hoverTooltip);
                screen.setDynamicHoverTooltip(sliderInput.input(), hoverTooltip);
            } else {
                screen.setHoverTooltip(sliderInput.slider(), hoverTooltipKey);
                screen.setHoverTooltip(sliderInput.input(), hoverTooltipKey);
            }
            rowSlots.add(new RowSlot(y, null, List.of(sliderInput.slider(), sliderInput.input())));
            setting(labelKey, getter::getAsInt, setter::accept, valueText::apply);
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addDecimalSliderRow(
        final int y,
        final String labelKey,
        final double min,
        final double max,
        final double step,
        final DoubleSupplier getter,
        final DoubleConsumer setter,
        final DoubleFunction<String> valueText,
        final boolean active,
        final String disabledTooltipKey
    ) {
        if (!search.matches(labelKey, disabledTooltipKey, rowCategory.labelKey())) return y;
        if (!measuring && screen.rowVisible(y)) {
            final SliderInput<Double> sliderInput = new SliderInput<>(
                screen.textRenderer(),
                screen.rowX(),
                y,
                screen.rowWidth,
                ConfigScreen.ROW_HEIGHT - 2,
                new DecimalSliderValue(min, max, step, getter.getAsDouble()),
                DecimalSliderValue.DECIMAL_TEXT,
                DecimalSliderValue.MAX_TEXT_LENGTH,
                value -> {
                    setter.accept(value);
                    configIo.save(config);
                },
                value -> Texts.translatable(labelKey, valueText.apply(value))
            );
            sliderInput.setActive(active);
            sliderInputs.add(sliderInput);
            screen.addRowWidget(sliderInput.slider());
            screen.addRowWidget(sliderInput.input());
            screen.setDisabledTooltip(sliderInput.slider(), disabledTooltipKey);
            screen.setDisabledTooltip(sliderInput.input(), disabledTooltipKey);
            rowSlots.add(new RowSlot(y, null, List.of(sliderInput.slider(), sliderInput.input())));
            setting(labelKey, getter::getAsDouble, setter::accept, valueText::apply);
        }
        return y + ConfigScreen.ROW_HEIGHT;
    }

    private int addWaypointMapIconSizeRow(final int y) {
        return addIntSliderRow(
            y, "confluxmap.config.waypoints.map_icon_size",
            ConfluxConfig.MIN_WAYPOINT_MAP_ICON_SIZE, ConfluxConfig.MAX_WAYPOINT_MAP_ICON_SIZE,
            () -> source().waypointMapIconSize, v -> config.waypointMapIconSize = v,
            ConfigValueLabels::pxText
        );
    }

    private int addStructureIconSizeRow(final int y, final String structureReason) {
        return addIntSliderRow(
            y, "confluxmap.config.prediction.structure_icon_size",
            ConfluxConfig.MIN_STRUCTURE_ICON_SIZE, ConfluxConfig.MAX_STRUCTURE_ICON_SIZE,
            () -> source().predictionStructureIconSize, v -> config.predictionStructureIconSize = v,
            ConfigValueLabels::pxText, structureReason == null, structureReason
        );
    }

    private int addRadarIconSizeRow(
        final int y,
        final boolean radarControlsActive,
        final String radarTooltipKey
    ) {
        return addIntSliderRow(
            y, "confluxmap.config.radar.icon_size",
            ConfluxConfig.MIN_RADAR_ICON_SIZE, ConfluxConfig.MAX_RADAR_ICON_SIZE,
            () -> source().radarIconSize, v -> config.radarIconSize = v,
            ConfigValueLabels::pxText, radarControlsActive, radarTooltipKey
        );
    }

    private static <T> T nextValue(final T[] values, final T current) {
        final int index = Arrays.asList(values).indexOf(current);
        return values[(index + 1) % values.length];
    }
}
