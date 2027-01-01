package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.compat.Keys;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.config.ConfigIo;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.util.Easing;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import cn.net.rms.confluxmap.core.util.Stagger;
import cn.net.rms.confluxmap.mc.net.WebMapClient;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import cn.net.rms.confluxmap.mc.net.shared.SharedWaypointClient;
import cn.net.rms.confluxmap.mc.input.Keybinds;
import cn.net.rms.confluxmap.mc.predict.ManualSeedService;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.UiResourceTheme;
import cn.net.rms.confluxmap.mc.ui.anim.PopupReveal;
import cn.net.rms.confluxmap.mc.ui.anim.TabSwitchFlow;
import cn.net.rms.confluxmap.mc.ui.anim.UiMotion;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
//#if MC>=12109
//$$ import net.minecraft.client.gui.Click;
//$$ import net.minecraft.client.input.KeyInput;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.OrderedText;
import net.minecraft.text.StringVisitable;
import net.minecraft.text.Text;

/**
 * Settings screen exposing every {@link ConfluxConfig} field, grouped into a left
 * sidebar (Minimap/Map/Markers/Radar/Waypoints/Prediction/General/Server) whose top holds
 * the search box and whose category tree expands the active category into indented
 * second-level sections, beside a right-hand active-view header and scrollable row pane. Built
 * entirely from vanilla widgets and the shared Conflux button style, no external
 * config-lib dependency, matching {@link WaypointListScreen}/
 * {@link WaypointEditScreen}'s style: plain buttons that cycle through boolean/enum
 * values on click, and paired sliders/numeric fields for int ranges.
 *
 * <p>This class owns the screen lifecycle: sidebar selection, scrolling, policy polling
 * in {@code tick()}, and rendering. Layout geometry lives in {@link ConfigSidebarLayout},
 * the sidebar row widget in {@link ConfigSidebarButton}, row construction in
 * {@link ConfigRows}, label and value-text formatting in {@link ConfigValueLabels},
 * and the server-policy snapshots in {@link RadarSettingsAccess}/
 * {@link PredictionSettingsAccess}/{@link PlayerMarkerSettingsAccess}.
 *
 * <p>Every change mutates and saves the shared {@link ConfluxConfig} immediately, so
 * every other system observes the same value without a separate apply step.
 *
 * <p>Opened via the {@code key.confluxmap.open_config} keybind (comma by default,
 * see {@code mc.input.Keybinds}) or the fullscreen map's settings button. The latter
 * supplies a parent screen so closing settings returns to the map.
 */
public final class ConfigScreen extends ConfluxScreen {
    /**
     * Sidebar order: the on-screen surfaces first (minimap, map, markers, radar,
     * waypoints, map autofill), then the shared general and server sections. Preserves
     * the existing grouping for search results and every category label key.
     */
    enum Category {
        MINIMAP("confluxmap.screen.config.category.minimap"),
        MAP("confluxmap.screen.config.category.map"),
        MARKERS("confluxmap.screen.config.category.markers"),
        RADAR("confluxmap.screen.config.category.radar"),
        WAYPOINTS("confluxmap.screen.config.category.waypoints"),
        PREDICTION("confluxmap.screen.config.category.prediction"),
        GENERAL("confluxmap.screen.config.category.general"),
        SERVER("confluxmap.screen.config.category.server");

        private final String labelKey;

        String labelKey() { return labelKey; }

        Category(final String labelKey) {
            this.labelKey = labelKey;
        }
    }

    private static final int FOOTER_GAP = 4;
    private static final int PANEL_FILL = 0x64000000;
    private static final int PANEL_BORDER_LIGHT = 0xFF777777;
    private static final int PANEL_BORDER_DARK = 0xFF333333;
    private static final int VIEW_HEADER_TEXT_COLOR = 0xFFA0A0A0;
    private static final int VIEW_HEADER_LINE_COLOR = 0xFF3A3A3A;
    static final int ROW_HEIGHT = 22;
    private static final int BOTTOM_MARGIN = ConfigSidebarLayout.BOTTOM_MARGIN;
    private static final int RADAR_NOTICE_PADDING = 4;
    private static final int NOTICE_TEXT_COLOR = 0xFFFFAA00;
    /**
     * Share of the row fade's timeline that each row waits behind the previous one; the
     * slices compress per-row fades by the same factor, so all rows still finish together.
     */
    private static final float ROW_STAGGER_FRACTION = 0.25f;

    private final Screen parent;
    private final ConfluxConfig config;
    private final ConfigIo configIo;
    private final CompanionSession companionSession;
    private final SharedWaypointClient sharedWaypoints;
    private final GameBridge gameBridge;
    private final PredictionState predictionState;
    private final ManualSeedService manualSeedService;
    private final UiResourceTheme uiTheme;
    private final ConfigRows rows;

    Category category = Category.MINIMAP;
    int rowWidth = ConfigSidebarLayout.MAX_CONTENT_WIDTH;
    /** Shared row scrolling: the offset, the wheel test and the scrollbar. */
    final RowScrollPane pane = new RowScrollPane(ROW_HEIGHT);
    /** Cached responsive geometry for the current width and height. */
    private ConfigSidebarLayout layout;
    private int layoutWidth = -1;
    private int layoutHeight = -1;
    private int sidebarScrollOffset;
    /** Row heights of the sidebar tree in entry order, shared by its geometry helpers. */
    private int[] sidebarHeights = new int[0];
    private int contentHeight;
    private String searchQuery = "";
    private TextFieldWidget searchField;
    /** Section to scroll to once the next category switch rebuilds its rows. */
    private String pendingSectionKey;
    /** Section highlighted by a sidebar click until the user scrolls the right pane. */
    private String pinnedSectionKey;
    private boolean capturingMapDimensionKey;
    private RowButton mapDimensionKeyButton;

    String searchQuery() { return searchQuery; }
    private boolean searching() { return !searchQuery.isBlank(); }
    SharedWaypointAvailability sharedAvailability;
    RadarSettingsAccess radarAccess = RadarSettingsAccess.ALLOWED;
    PredictionSettingsAccess predictionAccess;
    PredictionBackend lastAutoVerdict = GpuBackend.autoVerdict();
    PlayerMarkerSettingsAccess playerMarkerAccess =
        PlayerMarkerSettingsAccess.from(false);
    boolean manualSeedAvailable;
    private int serverConfigRevision = -1;
    boolean minimapRestrictedByServer;
    boolean waypointsRestrictedByServer;
    /** True while the open reveal should still drive the rows' staggered fade-in. */
    private boolean rowFadeArmed;
    /** Pure two-act tab-switch state: the screen executes its decisions. */
    private final TabSwitchFlow<Category> tabSwitch = new TabSwitchFlow<>();
    /** Reveal of the act currently running; recreated at every act start. */
    private PopupReveal actReveal;
    /** The previous tab's rows and labels, kept fading until the retire act lands. */
    private ConfigRows.RetireSnapshot retiring;
    /** One row of the sidebar tree: a top-level category or one of its indented sections. */
    private record SidebarEntry(Category category, ConfigSections.Section section) {
        boolean isSection() {
            return section != null;
        }

        int height() {
            return isSection()
                ? ConfigSidebarLayout.SIDEBAR_SUB_ITEM_HEIGHT
                : ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT;
        }
    }

    /** A built sidebar row pairing its tree entry with the button that renders it. */
    private record SidebarRow(SidebarEntry entry, ConfigSidebarButton button) {
    }

    /** The sidebar's category and section buttons in tree order, for instant highlights. */
    private final List<SidebarRow> sidebarRows = new ArrayList<>();

    public ConfigScreen() {
        this(null);
    }

    public ConfigScreen(final Screen parent) {
        super(Texts.translatable("confluxmap.screen.config.title"));
        this.parent = parent;
        final ConfluxMapClient app = ConfluxMapClient.get();
        this.config = app.config();
        this.configIo = app.configIo();
        this.companionSession = app.companionSession();
        this.sharedWaypoints = app.sharedWaypoints();
        this.gameBridge = app.gameBridge();
        this.predictionState = app.predictionState();
        this.manualSeedService = app.manualSeedService();
        this.uiTheme = app.uiResourceTheme();
        this.rows = new ConfigRows(this, config, configIo);
    }

    public static ConfigScreen waypointEnhancements(final Screen parent) {
        final ConfigScreen screen = new ConfigScreen(parent);
        screen.category = Category.WAYPOINTS;
        return screen;
    }

    /** Keep the world (and this session's capture pipeline) running while the screen is open. */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        final ConfigSidebarLayout current = layout();
        rowWidth = current.contentWidth();
        pane.scrollOffset(0);
        sidebarScrollOffset = Math.max(0, sidebarScrollOffset);
        manualSeedAvailable = manualSeedService.available();
        // Arm for a real open only: a resize re-init lands on a settled reveal, and a
        // parent screen reopened from a child replays its reveal after init, so neither
        // may re-stagger the rows — those fade with the screen like every other widget.
        rowFadeArmed = config.uiTransitionsEnabled && revealOpening();
        rebuild();
        revealSidebarCategory(category);
    }

    @Override
    public void tick() {
        super.tick();
        rows.tickInputs();
        final int revisedServerConfig = WebMapClient.configRevision();
        if (serverConfigRevision != revisedServerConfig) {
            serverConfigRevision = revisedServerConfig;
            if (category == Category.SERVER || searching()) rebuild();
        }
        if (searchField != null) {
            Widgets.tick(searchField);
            String next = Widgets.text(searchField);
            if (!next.equals(searchQuery) && tabSwitch.phase() != TabSwitchFlow.Phase.RETIRING) {
                searchQuery = next;
                pane.scrollOffset(0);
                pinnedSectionKey = null;
                rebuild();
            }
        }
        final SharedWaypointAvailability availability = sharedWaypoints.availability();
        if (!availability.equals(sharedAvailability)) {
            sharedAvailability = availability;
            if (category == Category.WAYPOINTS || searching()) {
                rebuild();
            }
        }
        final RadarSettingsAccess currentRadarAccess = RadarSettingsAccess.from(
            companionSession.entityRadarAllowed()
        );
        if (currentRadarAccess != radarAccess) {
            radarAccess = currentRadarAccess;
            if (category == Category.RADAR || category == Category.MARKERS || searching()) {
                rebuild();
            }
        }
        final PredictionSettingsAccess currentPredictionAccess = predictionSettingsAccess();
        final boolean currentManualSeedAvailable = manualSeedService.available();
        if (!currentPredictionAccess.equals(predictionAccess)
            || currentManualSeedAvailable != manualSeedAvailable) {
            predictionAccess = currentPredictionAccess;
            manualSeedAvailable = currentManualSeedAvailable;
            if (category == Category.PREDICTION || category == Category.MARKERS || searching()) {
                rebuild();
            }
        }
        // The AUTO backend row labels the resolved engine, so a benchmark verdict landing
        // while the prediction page is open re-renders the row (AUTO (GPU) -> AUTO (CPU)).
        final PredictionBackend currentAutoVerdict = GpuBackend.autoVerdict();
        if (currentAutoVerdict != lastAutoVerdict) {
            lastAutoVerdict = currentAutoVerdict;
            if (category == Category.PREDICTION) {
                rebuild();
            }
        }
        final PlayerMarkerSettingsAccess currentPlayerMarkerAccess = playerMarkerSettingsAccess();
        if (!currentPlayerMarkerAccess.equals(playerMarkerAccess)) {
            playerMarkerAccess = currentPlayerMarkerAccess;
            if (category == Category.MINIMAP || searching()) {
                rebuild();
            }
        }
        final boolean currentMinimapRestricted = !companionSession.minimapAllowed();
        if (currentMinimapRestricted != minimapRestrictedByServer) {
            minimapRestrictedByServer = currentMinimapRestricted;
            if (category == Category.MINIMAP || searching()) {
                rebuild();
            }
        }
        final boolean currentWaypointsRestricted = !companionSession.waypointsAllowed();
        if (currentWaypointsRestricted != waypointsRestrictedByServer) {
            waypointsRestrictedByServer = currentWaypointsRestricted;
            if (category == Category.WAYPOINTS || searching()) {
                rebuild();
            }
        }
    }

    private int viewportHeight() {
        return Math.max(ROW_HEIGHT, layout().rowsBottom() - rowsTop());
    }

    boolean rowVisible(final int y) {
        return y >= rowsTop() && y + ROW_HEIGHT - 2 <= layout().rowsBottom();
    }

    int rowsTop() {
        final int baseRowsTop = layout().rowsTop();
        return !searching() && category == Category.RADAR && radarAccess.noticeKey() != null
            ? baseRowsTop + radarNoticeHeight()
            : baseRowsTop;
    }

    private int radarNoticeHeight() {
        final String notice = Texts.translatable(radarAccess.noticeKey()).getString();
        final int lines = this.textRenderer.wrapLines(
            StringVisitable.plain(notice), Math.max(40, rowWidth)
        ).size();
        return lines * (this.textRenderer.fontHeight + 1) + RADAR_NOTICE_PADDING;
    }

    @Override
        //#if MC>=12002
        //$$ public boolean mouseScrolled(
        //$$     final double mouseX,
        //$$     final double mouseY,
        //$$     final double horizontalAmount,
        //$$     final double amount
        //$$ ) {
        //#else
        public boolean mouseScrolled(final double mouseX, final double mouseY, final double amount) {
        //#endif
        if (isClosing() || tabSwitch.phase() == TabSwitchFlow.Phase.RETIRING) {
            // While act 1 retires the old rows, a scroll rebuild would lay fresh
            // old-category rows under the fading snapshot.
            return true;
        }
        if (scrollSidebar(mouseX, mouseY, amount)) return true;
        if (rows.scrollSizeInput(mouseX, mouseY, amount)) return true;
        if (pane.consumesScroll(
            mouseX, mouseY, amount, rowX(), rowWidth, rowsTop(), layout().rowsBottom()
        )) {
            if (pane.scrollBy(amount, contentHeight, viewportHeight())) {
                pinnedSectionKey = null;
                // Rebuilding rows replaces row text fields, so exit edit mode and persist
                // any accepted edits instead of blocking scroll or leaving a stale focus ref.
                if (pane.shouldBlurOnScroll(getFocused(), searchField)) {
                    setFocused(null);
                    configIo.save(config);
                }
                rebuild();
            }
            return true;
        }
        //#if MC>=12002
        //$$ return super.mouseScrolled(mouseX, mouseY, horizontalAmount, amount);
        //#else
        return super.mouseScrolled(mouseX, mouseY, amount);
        //#endif
    }

    /** Funnel point for every close path (ESC via the default {@code keyPressed}, or the Done button below). */
    @Override
    public void onClose() {
        configIo.save(config);
        final Screen target = parent instanceof WaypointListScreen list ? list.layoutAfterSettings()
            : parent instanceof CompactWaypointScreen compact ? compact.layoutAfterSettings() : parent;
        requestClose(target);
    }

    boolean capturingMapDimensionKey() {
        return capturingMapDimensionKey;
    }

    boolean mapDimensionKeyConfigurable() {
        final ConfluxMapClient app = ConfluxMapClient.get();
        return app != null && app.keybinds() != null && !app.keybinds().usesMaliLib();
    }

    void mapDimensionKeyRowBuilt(final RowButton button) {
        mapDimensionKeyButton = button;
    }

    /** Cancels an in-progress capture without changing the saved binding. */
    void cancelMapDimensionKeyCapture() {
        if (!capturingMapDimensionKey) {
            return;
        }
        capturingMapDimensionKey = false;
        if (mapDimensionKeyButton != null) {
            mapDimensionKeyButton.setMessage(ConfigValueLabels.mapDimensionKeyLabel(
                "confluxmap.config.map.dimension_key", false, config.mapDimensionKey
            ));
        }
    }

    /** Arms the map key row; the next key press is consumed by this screen. */
    void toggleMapDimensionKeyCapture() {
        if (!mapDimensionKeyConfigurable()) {
            return;
        }
        if (capturingMapDimensionKey) {
            cancelMapDimensionKeyCapture();
            return;
        }
        capturingMapDimensionKey = true;
        setFocused(null);
        rebuild();
    }

    private void captureMapDimensionKey(final int keyCode, final String keyName) {
        config.mapDimensionKey = Keybinds.mapDimensionKeyAfterCapture(keyCode, keyName);
        capturingMapDimensionKey = false;
        configIo.save(config);
        rebuild();
    }

    @Override
    //#if MC>=12109
    //$$ public boolean keyPressed(final KeyInput input) {
    //$$     if (capturingMapDimensionKey) {
    //$$         captureMapDimensionKey(input.key(), Keys.keyName(input));
    //$$         return true;
    //$$     }
    //$$     if (handleSidebarNavigation(input.key())) {
    //$$         return true;
    //$$     }
    //$$     return super.keyPressed(input);
    //#else
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (capturingMapDimensionKey) {
            captureMapDimensionKey(keyCode, Keys.keyName(keyCode, scanCode));
            return true;
        }
        if (handleSidebarNavigation(keyCode)) {
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    //#endif
    }

    /**
     * Arrow keys step through sidebar categories whenever no text field is being edited,
     * which also scrolls an overflowing sidebar to keep the selected category visible on
     * very short windows.
     */
    private boolean handleSidebarNavigation(final int keyCode) {
        if (keyCode != Keys.UP && keyCode != Keys.DOWN) {
            return false;
        }
        if (pane.blocksScroll(getFocused())) {
            return false;
        }
        final Category[] categories = Category.values();
        final int current = tabSwitch.highlighted(category).ordinal();
        final int step = keyCode == Keys.DOWN ? 1 : -1;
        final int next = Math.floorMod(current + step, categories.length);
        setFocused(null);
        selectCategory(categories[next]);
        return true;
    }

    private boolean scrollSidebar(final double mouseX, final double mouseY, final double amount) {
        final ConfigSidebarLayout current = layout();
        if (amount == 0 || sidebarHeights.length == 0
            || current.maxSidebarScroll(sidebarHeights) <= 0
            || !current.sidebarTreeContains(mouseX, mouseY)) {
            return false;
        }
        final int next = current.clampSidebarScroll(
            sidebarScrollOffset - (int) Math.signum(amount), sidebarHeights
        );
        if (next != sidebarScrollOffset) {
            sidebarScrollOffset = next;
            layoutSidebarButtons();
        }
        return true;
    }

    @Override
    //#if MC>=12109
    //$$ public boolean mouseClicked(final Click click, final boolean doubledClick) {
    //$$     cancelCaptureUnlessClickingRow(click.x(), click.y());
    //$$     return super.mouseClicked(click, doubledClick);
    //#else
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
        cancelCaptureUnlessClickingRow(mouseX, mouseY);
        return super.mouseClicked(mouseX, mouseY, button);
    //#endif
    }

    private void cancelCaptureUnlessClickingRow(final double mouseX, final double mouseY) {
        if (!capturingMapDimensionKey) {
            return;
        }
        final RowButton button = mapDimensionKeyButton;
        if (button == null || mouseX < Widgets.x(button) || mouseX >= Widgets.x(button) + button.getWidth()
            || mouseY < Widgets.y(button) || mouseY >= Widgets.y(button) + button.getHeight()) {
            cancelMapDimensionKeyCapture();
        }
    }

    @Override
    public void removed() {
        cancelMapDimensionKeyCapture();
        super.removed();
    }

    /** Rebuilds every row; also callable from a row's own click handler (e.g. to reveal a follow-up row). */
    void rebuild() {
        sharedAvailability = sharedWaypoints.availability();
        radarAccess = RadarSettingsAccess.from(companionSession.entityRadarAllowed());
        predictionAccess = predictionSettingsAccess();
        playerMarkerAccess = playerMarkerSettingsAccess();
        manualSeedAvailable = manualSeedService.available();
        final boolean searchFocused = searchField != null && getFocused() == searchField;
        mapDimensionKeyButton = null;
        rows.clearInputs();
        clearChildren();
        layout();
        addSearchField(searchFocused);
        if (tabSwitch.phase() == TabSwitchFlow.Phase.RETIRING) {
            // Act 1 owns the rows: the old ones are fading from the snapshot, so no new
            // rows may surface under them and the scrollbar stays with the retiring tab.
            addSidebarButtons();
            reAddRetiringWidgets();
            addBottomButtons();
            return;
        }
        contentHeight = rows.addRows() + pane.scrollOffset() - rowsTop();
        // Search match counts are collected by rows.addRows, so the sidebar badges are
        // created after the rows while still using the same layout snapshot.
        addSidebarButtons();
        int limit = Math.max(0, contentHeight - viewportHeight());
        if (pane.scrollOffset() > limit) {
            pane.scrollOffset(limit);
            rebuild();
            return;
        }
        if (capturingMapDimensionKey && mapDimensionKeyButton == null) {
            capturingMapDimensionKey = false;
        }
        addBottomButtons();
    }

    private void addSearchField(boolean refocus) {
        Text prompt = Texts.translatable("confluxmap.screen.config.search");
        final ConfigSidebarLayout current = layout();
        if (searchField == null || Widgets.x(searchField) != current.searchX()
            || Widgets.y(searchField) != current.searchY()
            || searchField.getWidth() != current.searchWidth()) {
            searchField = new TextFieldWidget(this.textRenderer, current.searchX(), current.searchY(),
                current.searchWidth(), current.searchHeight(), prompt);
            searchField.setMaxLength(64);
            Widgets.setText(searchField, searchQuery);
        }
        searchField.setSuggestion(searchQuery.isEmpty() ? prompt.getString() : null);
        addDrawableChild(searchField);
        if (refocus) setFocused(searchField);
    }

    private void addBottomButtons() {
        final int bottomButtonWidth = Math.min(140, Math.max(40,
            (width - ConfigSidebarLayout.MARGIN * 2 - FOOTER_GAP) / 2));
        final int bottomButtonsWidth = bottomButtonWidth * 2 + FOOTER_GAP;
        final int bottomButtonsX = width / 2 - bottomButtonsWidth / 2;
        final int bottomButtonY = height - BOTTOM_MARGIN + 4;
        addDrawableChild(Widgets.button(
            bottomButtonsX, bottomButtonY, bottomButtonWidth, 20,
            Texts.translatable("confluxmap.screen.config.hotkeys"),
            b -> ConfluxMapClient.get().keybinds().openHotkeySettings(this)
        ));
        addDrawableChild(Widgets.button(
            bottomButtonsX + bottomButtonWidth + FOOTER_GAP,
            bottomButtonY,
            bottomButtonWidth,
            20,
            Texts.translatable("confluxmap.screen.waypoint.done"), b -> onClose()
        ));
    }

    /**
     * Puts the retiring rows back into the widget list after a mid-act rebuild dropped
     * them, so they keep fading where they stood; they stay inactive until the act lands.
     */
    private void reAddRetiringWidgets() {
        if (retiring == null) {
            return;
        }
        for (final ConfigRows.RowSlot slot : retiring.rows()) {
            for (final ClickableWidget widget : slot.widgets()) {
                addDrawableChild(widget);
            }
        }
    }

    private void addSidebarButtons() {
        final ConfigSidebarLayout current = layout();
        final Category[] categories = Category.values();
        sidebarRows.clear();
        // The highlight follows the machine's view, not the category field: during act 1
        // the field stays on the old category, and a mid-act rebuild must not undo the
        // instant highlight move the click already made. The active category expands into
        // its indented second-level sections directly below it.
        final Category highlighted = tabSwitch.highlighted(category);
        final List<SidebarEntry> entries = new ArrayList<>();
        for (final Category c : categories) {
            entries.add(new SidebarEntry(c, null));
            if (c == highlighted) {
                for (final ConfigSections.Section section : visibleSections(c)) {
                    entries.add(new SidebarEntry(c, section));
                }
            }
        }
        sidebarHeights = new int[entries.size()];
        for (int index = 0; index < entries.size(); index++) {
            sidebarHeights[index] = entries.get(index).height();
        }
        sidebarScrollOffset = current.clampSidebarScroll(sidebarScrollOffset, sidebarHeights);
        final String activeSection = !searching() && highlighted == category
            ? activeSectionKey()
            : null;
        for (int index = 0; index < entries.size(); index++) {
            final SidebarEntry entry = entries.get(index);
            final boolean section = entry.isSection();
            final int x = section ? current.sidebarSubItemX() : current.sidebarInnerX();
            final int itemWidth = section ? current.sidebarSubItemWidth() : current.sidebarItemWidth();
            final String label = Texts.translatable(
                section ? entry.section().labelKey() : entry.category().labelKey
            ).getString();
            final ConfigSidebarButton button = new ConfigSidebarButton(
                this.textRenderer,
                x,
                current.sidebarRowY(index, sidebarHeights, sidebarScrollOffset),
                itemWidth,
                entry.height(),
                label,
                section,
                ignored -> {
                    if (entry.isSection()) {
                        selectSection(entry.category(), entry.section().labelKey());
                    } else {
                        selectCategory(entry.category());
                    }
                }
            );
            if (section) {
                final int matches = rows.sectionSearchMatchCount(entry.section().labelKey());
                button.setSelected(!searching() && entry.section().labelKey().equals(activeSection));
                button.setBadge(searching() ? Integer.toString(matches) : "");
                button.setDimmed(searching() && matches == 0);
            } else {
                final int matches = rows.searchMatchCount(entry.category());
                button.setSelected(!searching() && entry.category() == highlighted);
                button.setBadge(searching() ? Integer.toString(matches) : "");
                button.setDimmed(searching() && matches == 0);
            }
            addDrawableChild(button);
            sidebarRows.add(new SidebarRow(entry, button));
        }
        layoutSidebarButtons();
    }

    /** Repositions and shows only the sidebar window for the current scroll offset. */
    private void layoutSidebarButtons() {
        final ConfigSidebarLayout current = layout();
        final int visible = current.sidebarVisibleRowCount(sidebarHeights, sidebarScrollOffset);
        for (int index = 0; index < sidebarRows.size(); index++) {
            final SidebarRow row = sidebarRows.get(index);
            final ConfigSidebarButton button = row.button();
            final boolean shown = index >= sidebarScrollOffset
                && index < sidebarScrollOffset + visible;
            Widgets.setVisible(button, shown);
            button.active = shown;
            if (shown) {
                final boolean section = row.entry().isSection();
                Widgets.setX(button, section ? current.sidebarSubItemX() : current.sidebarInnerX());
                Widgets.setY(button, current.sidebarRowY(index, sidebarHeights, sidebarScrollOffset));
            }
        }
    }

    private void revealSidebarCategory(final Category c) {
        final int index = sidebarCategoryIndex(c);
        if (index < 0) {
            return;
        }
        final ConfigSidebarLayout current = layout();
        final int next = current.sidebarScrollToReveal(
            sidebarScrollOffset, index, sidebarHeights
        );
        if (next != sidebarScrollOffset) {
            sidebarScrollOffset = next;
            layoutSidebarButtons();
        }
    }

    private int sidebarCategoryIndex(final Category c) {
        for (int index = 0; index < sidebarRows.size(); index++) {
            final SidebarEntry entry = sidebarRows.get(index).entry();
            if (!entry.isSection() && entry.category() == c) {
                return index;
            }
        }
        return -1;
    }

    private ConfigSidebarLayout layout() {
        if (layout == null || layoutWidth != width || layoutHeight != height) {
            layout = ConfigSidebarLayout.fit(
                width,
                height,
                maxCategoryLabelWidth(),
                maxSectionLabelWidth(),
                searchPlaceholderWidth()
            );
            layoutWidth = width;
            layoutHeight = height;
            rowWidth = layout.contentWidth();
        }
        return layout;
    }

    private int maxCategoryLabelWidth() {
        int widest = 0;
        for (final Category c : Category.values()) {
            widest = Math.max(
                widest, this.textRenderer.getWidth(Texts.translatable(c.labelKey).getString())
            );
        }
        return widest;
    }

    private int maxSectionLabelWidth() {
        int widest = 0;
        for (final Category c : Category.values()) {
            for (final ConfigSections.Section section : visibleSections(c)) {
                widest = Math.max(
                    widest,
                    this.textRenderer.getWidth(Texts.translatable(section.labelKey()).getString())
                );
            }
        }
        return widest;
    }

    private int searchPlaceholderWidth() {
        return this.textRenderer.getWidth(
            Texts.translatable("confluxmap.screen.config.search").getString()
        );
    }

    /** Sections the active screen state shows for {@code category}, in row order. */
    private List<ConfigSections.Section> visibleSections(final Category category) {
        if (category != Category.MAP) {
            return ConfigSections.sections(category);
        }
        return ConfigSections.visibleSections(category, mapDimensionKeyConfigurable());
    }

    /**
     * The section currently at the top of the right pane, for the sidebar highlight. A
     * clicked section stays highlighted until the user scrolls the rows again, so a click
     * near the end of a category cannot bounce the highlight to a later section whose
     * header fits in the clamped final viewport.
     */
    private String activeSectionKey() {
        if (searching()) {
            return null;
        }
        final List<ConfigSections.Section> sections = visibleSections(category);
        if (sections.isEmpty()) {
            return null;
        }
        if (pinnedSectionKey != null) {
            for (final ConfigSections.Section section : sections) {
                if (section.labelKey().equals(pinnedSectionKey)) {
                    return pinnedSectionKey;
                }
            }
        }
        final int scroll = pane.scrollOffset();
        final int viewportBottom = scroll + viewportHeight();
        String atTop = null;
        String firstVisible = null;
        for (final ConfigSections.Section section : sections) {
            final Integer offset = rows.sectionOffset(section.labelKey());
            if (offset == null) {
                continue;
            }
            if (offset <= scroll) {
                atTop = section.labelKey();
            } else if (firstVisible == null && offset < viewportBottom) {
                firstVisible = section.labelKey();
            }
        }
        return atTop != null ? atTop : firstVisible;
    }

    private void selectCategory(final Category c) {
        cancelMapDimensionKeyCapture();
        pendingSectionKey = null;
        if (searching()) {
            searchQuery = "";
            Widgets.setText(searchField, "");
            switchTo(c);
            return;
        }
        switch (tabSwitch.click(c, category, config.uiTransitionsEnabled)) {
            case NONE -> {
            }
            case REBUILD_NOW -> {
                // No animation: drop any half-run act state with the instant rebuild.
                retiring = null;
                actReveal = null;
                switchTo(c);
            }
            case BEGIN_RETIRE -> {
                highlightSidebar(c);
                beginRetireAct();
            }
            case FAST_FORWARD -> {
                highlightSidebar(c);
                // Cut the running act short; the next render frame lands it into the
                // queued category's rebuild.
                actReveal.finishNow();
            }
        }
    }

    /**
     * Clicks a second-level section in the sidebar: exits search if needed, switches to
     * its parent category and scrolls the right pane directly to that section header.
     */
    private void selectSection(final Category parent, final String sectionKey) {
        cancelMapDimensionKeyCapture();
        if (searching()) {
            searchQuery = "";
            Widgets.setText(searchField, "");
            pendingSectionKey = sectionKey;
            switchTo(parent);
            return;
        }
        if (parent == tabSwitch.highlighted(category)
            && tabSwitch.phase() != TabSwitchFlow.Phase.RETIRING) {
            pendingSectionKey = null;
            scrollToSection(sectionKey);
            return;
        }
        pendingSectionKey = sectionKey;
        switch (tabSwitch.click(parent, category, config.uiTransitionsEnabled)) {
            case NONE -> {
                if (parent == category) {
                    pendingSectionKey = null;
                    scrollToSection(sectionKey);
                }
                // Otherwise act 1 is already retiring toward the parent; its landing
                // consumes pendingSectionKey through switchTo.
            }
            case REBUILD_NOW -> {
                retiring = null;
                actReveal = null;
                switchTo(parent);
            }
            case BEGIN_RETIRE -> {
                highlightSidebar(parent);
                beginRetireAct();
            }
            case FAST_FORWARD -> {
                highlightSidebar(parent);
                actReveal.finishNow();
            }
        }
    }

    /** Scrolls the active category's rows so the section header sits at the pane top. */
    private void scrollToSection(final String sectionKey) {
        final Integer offset = rows.sectionOffset(sectionKey);
        if (offset == null) {
            return;
        }
        final int limit = Math.max(0, contentHeight - viewportHeight());
        final int target = Math.max(0, Math.min(limit, offset));
        pinnedSectionKey = sectionKey;
        if (pane.scrollOffset() != target) {
            pane.scrollOffset(target);
        }
        rebuild();
    }

    /** Swaps the rows in place: the transitions-off path and the pre-transition behavior. */
    private void switchTo(final Category c) {
        category = c;
        pane.scrollOffset(0);
        pinnedSectionKey = null;
        final String targetSection = pendingSectionKey;
        pendingSectionKey = null;
        rebuild();
        if (targetSection != null) {
            scrollToSection(targetSection);
        }
        revealSidebarCategory(c);
    }

    /**
     * Moves the sidebar's selected accent to the clicked category at the click instant, so
     * the feedback never waits out the two acts; the landing rebuild recreates the same
     * selection from the new category.
     */
    private void highlightSidebar(final Category c) {
        for (final SidebarRow row : sidebarRows) {
            row.button().setSelected(!row.entry().isSection() && row.entry().category() == c);
        }
    }

    /**
     * Opens act 1: the current rows stop being clickable and get snapshotted so a rebuild
     * cannot drop them mid-fade, their reveal starts falling from full alpha, and the old
     * category stays current until the landing rebuild — so tick-driven policy rebuilds
     * keep serving the retiring tab instead of racing the act.
     */
    private void beginRetireAct() {
        // A switch starting inside the open reveal takes the rows over; settling the open
        // stagger first keeps the two drivers from fighting over the same rows.
        settleOpenRowStagger();
        retiring = rows.takeRetireSnapshot();
        boolean focusedIsRetiring = false;
        for (final ConfigRows.RowSlot slot : retiring.rows()) {
            for (final ClickableWidget widget : slot.widgets()) {
                widget.active = false;
                focusedIsRetiring |= getFocused() == widget;
            }
        }
        if (focusedIsRetiring) {
            setFocused(null);
        }
        // The rows stood at full alpha, so the retire act falls from there.
        actReveal = PopupReveal.fallingFrom(
            1.0f, UiMotion.durationSeconds(config.uiTransitionSpeed)
        );
    }

    /**
     * Drives the two-act tab switch: ticks the running act's reveal, applies its per-row
     * alphas before the widgets draw, and lands a finished act — the retire act rebuilds
     * for the queued tab and starts the reveal act, a settled reveal hands the rows back
     * to the inherited path. An idle screen pays a single phase check per frame, and a
     * close fade takes the rows over like the open stagger does.
     */
    private void applyTabSwitch() {
        if (tabSwitch.phase() == TabSwitchFlow.Phase.IDLE) {
            return;
        }
        if (isClosing()) {
            abandonTabSwitch();
            return;
        }
        actReveal.tick(config.uiTransitionsEnabled, UiMotion.durationSeconds(config.uiTransitionSpeed));
        if (actReveal.animating()) {
            applyActAlphas();
            return;
        }
        landTabSwitch();
        if (actReveal != null && actReveal.animating()) {
            // The landing rebuilt fresh rows; their first drawn frame starts the new act
            // at zero instead of flashing in at full alpha.
            applyActAlphas();
        }
    }

    /**
     * One frame of the running act. Act 1 slices its progress across the retiring rows in
     * reverse build order — bottom row first, collecting upward — and act 2 replays the
     * open stagger's build-order slices across every row, buttons and rows without a
     * button alike.
     */
    private void applyActAlphas() {
        final float progress = actReveal.progress();
        if (tabSwitch.phase() == TabSwitchFlow.Phase.RETIRING) {
            final List<ConfigRows.RowSlot> retiringRows = retiring.rows();
            final int count = retiringRows.size();
            for (int index = 0; index < count; index++) {
                final float alpha = Easing.easeOutCubic(
                    Stagger.slice(progress, count - 1 - index, count, ROW_STAGGER_FRACTION)
                );
                for (final ClickableWidget widget : retiringRows.get(index).widgets()) {
                    if (widget instanceof RowButton button) {
                        button.setRowAlpha(alpha);
                    } else {
                        widget.setAlpha(Math.max(alpha, ConfluxScreen.WIDGET_ALPHA_FLOOR));
                        if (widget instanceof TextFieldWidget field) {
                            Widgets.setVisible(field, alpha >= ConfluxScreen.FIELD_VISIBLE_THRESHOLD);
                        }
                    }
                }
            }
            return;
        }
        applyRowSlices(progress);
    }

    /**
     * Slices one stagger progress across the rows in build order and stores each row's
     * fade on its slot. A row button renders with the slice on both render channels; a
     * row without a button — a slider, an icon-texture field — fades its widgets through
     * the same slice, so those rows queue with the buttons instead of riding the faster
     * uniform screen reveal and surfacing before the rows around them.
     */
    private void applyRowSlices(final float progress) {
        final List<ConfigRows.RowSlot> slots = rows.rowSlots();
        final int count = slots.size();
        for (int index = 0; index < count; index++) {
            final float alpha = Easing.easeOutCubic(
                Stagger.slice(progress, index, count, ROW_STAGGER_FRACTION)
            );
            final ConfigRows.RowSlot slot = slots.get(index);
            slot.setFade(alpha);
            for (final ClickableWidget widget : slot.widgets()) {
                if (widget instanceof RowButton button) {
                    button.setRowAlpha(alpha);
                } else {
                    // The floor keeps a slider's vanilla-folded message out of the forced-
                    // opaque zone while its row waits; see ConfluxScreen.WIDGET_ALPHA_FLOOR.
                    widget.setAlpha(Math.max(alpha, ConfluxScreen.WIDGET_ALPHA_FLOOR));
                    if (widget instanceof TextFieldWidget field) {
                        Widgets.setVisible(field, alpha >= ConfluxScreen.FIELD_VISIBLE_THRESHOLD);
                    }
                }
            }
        }
    }

    private void landTabSwitch() {
        final TabSwitchFlow.Landing<Category> landing = tabSwitch.land();
        switch (landing.action()) {
            case REBUILD_AND_REVEAL -> {
                retiring = null;
                actReveal = new PopupReveal();
                actReveal.setOpen(true);
                switchTo(landing.target());
            }
            case SETTLE -> {
                settleRowSlots();
                retiring = null;
                actReveal = null;
            }
            case NONE -> {
            }
        }
    }

    /**
     * Hands every act-driven row back to the inherited path so the screen's own close fade
     * moves them: a scoped row would keep its private alpha while the screen dims around it.
     */
    private void abandonTabSwitch() {
        settleRowSlots();
        if (retiring != null) {
            for (final ConfigRows.RowSlot slot : retiring.rows()) {
                for (final ClickableWidget widget : slot.widgets()) {
                    if (widget instanceof RowButton button) {
                        button.settleRowAlpha();
                    } else {
                        widget.setAlpha(1.0f);
                        if (widget instanceof TextFieldWidget field) {
                            Widgets.setVisible(field, true);
                        }
                    }
                }
            }
            retiring = null;
        }
        tabSwitch.reset();
        actReveal = null;
    }

    /**
     * Label alpha while a row stagger drives the rows — the open's or a tab switch's act 2.
     * The label reads the same slot fade its row's widgets render with, so a header or a
     * slider caption appears with its row instead of popping early on the faster uniform
     * reveal that the un-scoped widgets would otherwise follow.
     */
    private float slotFadeAlpha(final ConfigRows.RowSlot slot) {
        return slot.fade();
    }

    /** Label alpha for the retiring snapshot: the followed row's reverse-order fade. */
    private float retiringLabelAlpha(final ConfigRows.RowSlot slot) {
        final List<ConfigRows.RowSlot> retiringRows = retiring.rows();
        for (int index = 0; index < retiringRows.size(); index++) {
            if (retiringRows.get(index) == slot) {
                return Easing.easeOutCubic(Stagger.slice(
                    actReveal.progress(), retiringRows.size() - 1 - index, retiringRows.size(),
                    ROW_STAGGER_FRACTION
                ));
            }
        }
        return 1.0f;
    }

    int rowX() {
        return layout().contentX();
    }

    TextRenderer textRenderer() {
        return this.textRenderer;
    }

    /** Screen-protected registration, exposed for {@link ConfigRows}. */
    <T extends ClickableWidget> T addRowWidget(final T widget) {
        return addDrawableChild(widget);
    }

    /**
     * Drives the rows' staggered fade-in through the open reveal's shared progress, sliced
     * per row so the rows appear top to bottom. Runs after the reveal frame has set the
     * uniform widget alpha, so the per-row values win for this frame. A rebuild mid-fade
     * hands its new rows the current progress, and the first non-opening frame restores
     * the exact pre-flight rows — a settled screen then pays a single flag check per frame.
     */
    private void applyRowStagger() {
        if (!rowFadeArmed) {
            return;
        }
        if (!revealOpening()) {
            // The reveal landed or a close fade took over. Un-scope the rows so the
            // screen's own fade handles both render channels from here — on a close-fade
            // frame a scoped row would stay opaque while the screen dims.
            settleOpenRowStagger();
            return;
        }
        final float progress = revealProgress();
        applyRowSlices(progress);
    }

    /** Disarms the open stagger and hands its rows back to the inherited path. */
    private void settleOpenRowStagger() {
        if (!rowFadeArmed) {
            return;
        }
        rowFadeArmed = false;
        settleRowSlots();
    }

    /**
     * Restores every live row to the inherited path: the slot fade reset and every widget
     * back to full alpha, so the screen's own fades — close fade, uniform reveal — move
     * all rows as one. Covers rows without a button too: their alpha was scoped by the
     * stagger and must not stay frozen at the last slice.
     */
    private void settleRowSlots() {
        for (final ConfigRows.RowSlot slot : rows.rowSlots()) {
            slot.setFade(1.0f);
            if (slot.button() != null) {
                slot.button().settleRowAlpha();
            } else {
                for (final ClickableWidget widget : slot.widgets()) {
                    widget.setAlpha(1.0f);
                    if (widget instanceof TextFieldWidget field) {
                        Widgets.setVisible(field, true);
                    }
                }
            }
        }
    }

    private PredictionSettingsAccess predictionSettingsAccess() {
        final boolean singleplayer = MinecraftClient.getInstance().isInSingleplayer();
        final boolean seedIndependentUnderlay = predictionState.flatBaseline(
            gameBridge.session().dimension()
        ) != null;
        return PredictionSettingsAccess.from(
            singleplayer,
            seedIndependentUnderlay,
            companionSession.seedSharingDisabledByServer(),
            manualSeedService.available(),
            companionSession.mapCorrectionDisabledReasonKey(),
            companionSession.structureSearchAllowed(),
            !companionSession.predictionAllowed()
        );
    }

    private PlayerMarkerSettingsAccess playerMarkerSettingsAccess() {
        return PlayerMarkerSettingsAccess.from(uiTheme.playerMarker().isPresent());
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float tickDelta) {
        applyTabSwitch();
        applyRowStagger();
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        drawSidebarPanel(draw);
        final String title = getTitle().getString();
        draw.drawTextWithShadow(this.textRenderer, title, width / 2f - this.textRenderer.getWidth(title) / 2f, 8, 0xFFFFFFFF);
        drawViewHeader(draw);
        if (retiring == null) {
            // During act 1 the snapshot replaces the live lists: before a rebuild they hold
            // exactly the labels that are retiring, after one they hold the rebuilt tab's.
            final ConfigRows.RowAlpha labelAlpha =
                tabSwitch.phase() == TabSwitchFlow.Phase.REVEALING || rowFadeArmed
                    ? this::slotFadeAlpha
                    : ConfigRows.RowAlpha.FOLLOW_SCREEN;
            rows.drawIconTextureLabels(draw, labelAlpha);
            rows.drawSectionLabels(draw, labelAlpha);
        } else {
            rows.drawRetiringLabels(draw, retiring, this::retiringLabelAlpha);
        }
        if (!searching() && category == Category.RADAR && radarAccess.noticeKey() != null) {
            drawRadarPolicyNotice(draw);
        }
        if (searching() && contentHeight == 0) {
            draw.drawTextWithShadow(this.textRenderer, Texts.translatable("confluxmap.screen.config.no_matches").getString(),
                rowX() + 4, rowsTop() + 6, 0xFFBBBBBB);
        }
        if (category == Category.SERVER && !searching()) {
            final String status = this.textRenderer.trimToWidth(WebMapClient.configResult(), rowWidth);
            draw.drawTextWithShadow(this.textRenderer, status, rowX(), layout().rowsBottom() - 10, 0xFFDDDDDD);
        }
        drawScrollbar(draw);
        drawSidebarScrollbar(draw);
    }

    /** Draws the sidebar's sharp panel in the shared list-surface palette. */
    private void drawSidebarPanel(final GuiDraw draw) {
        final ConfigSidebarLayout current = layout();
        if (current.sidebarWidth() <= 0 || current.sidebarHeight() <= 0) {
            return;
        }
        final int left = current.sidebarX();
        final int top = current.sidebarY();
        final int right = left + current.sidebarWidth();
        final int bottom = top + current.sidebarHeight();
        draw.fill(left, top, right, bottom, PANEL_FILL);
        draw.fill(left, top, right, top + 1, PANEL_BORDER_LIGHT);
        draw.fill(left, top, left + 1, bottom, PANEL_BORDER_LIGHT);
        draw.fill(left, bottom - 1, right, bottom, PANEL_BORDER_DARK);
        draw.fill(right - 1, top, right, bottom, PANEL_BORDER_DARK);
    }

    /** Names the active view, or marks search results mode with the total match count. */
    private void drawViewHeader(final GuiDraw draw) {
        final ConfigSidebarLayout current = layout();
        final String label = searching()
            ? Texts.translatable("confluxmap.screen.config.search_results", rows.totalSearchMatches()).getString()
            : Texts.translatable(category.labelKey).getString();
        final String fitted = trimWithEllipsis(label, rowWidth);
        final int textY = current.headerY() + 1;
        draw.drawTextWithShadow(
            this.textRenderer, fitted, rowX(), textY, VIEW_HEADER_TEXT_COLOR
        );
        final int lineY = textY + this.textRenderer.fontHeight + 2;
        draw.fill(rowX(), lineY, rowX() + rowWidth, lineY + 1, VIEW_HEADER_LINE_COLOR);
    }

    private void drawScrollbar(final GuiDraw draw) {
        pane.drawScrollbar(
            draw, layout().scrollbarX(), rowsTop(), contentHeight, viewportHeight(),
            0xFF3A3A3A, 0xFFFFFFFF
        );
    }

    private void drawSidebarScrollbar(final GuiDraw draw) {
        final ConfigSidebarLayout current = layout();
        final int treeHeight = current.sidebarTreeHeight();
        if (sidebarHeights.length == 0 || treeHeight <= 0
            || current.maxSidebarScroll(sidebarHeights) <= 0) {
            return;
        }
        final int contentHeight = current.sidebarContentHeight(sidebarHeights);
        final int thumbHeight = Math.max(
            10, Math.min(treeHeight, treeHeight * treeHeight / Math.max(1, contentHeight))
        );
        final int travel = Math.max(1, treeHeight - thumbHeight);
        final int offsetPixels = current.sidebarRowOffsetPixels(sidebarScrollOffset, sidebarHeights);
        final int maxOffsetPixels = current.sidebarRowOffsetPixels(
            current.maxSidebarScroll(sidebarHeights), sidebarHeights
        );
        final int thumbY = current.sidebarTreeTop()
            + (maxOffsetPixels <= 0 ? 0
                : Math.round(travel * (offsetPixels / (float) maxOffsetPixels)));
        final int x = current.sidebarScrollbarX();
        final int right = x + ConfigSidebarLayout.SIDEBAR_SCROLLBAR_WIDTH;
        draw.fill(x, current.sidebarTreeTop(), right, current.sidebarTreeBottom(), 0xFF3A3A3A);
        draw.fill(x, thumbY, right, thumbY + thumbHeight, 0xFFFFFFFF);
    }

    private void drawRadarPolicyNotice(final GuiDraw draw) {
        final String notice = Texts.translatable(radarAccess.noticeKey()).getString();
        int y = layout().rowsTop() + 2;
        for (final OrderedText line : this.textRenderer.wrapLines(
            StringVisitable.plain(notice), Math.max(40, rowWidth)
        )) {
            draw.drawTextWithShadow(
                this.textRenderer, line,
                rowX() + (rowWidth - this.textRenderer.getWidth(line)) / 2f,
                y, NOTICE_TEXT_COLOR
            );
            y += this.textRenderer.fontHeight + 1;
        }
    }

}
