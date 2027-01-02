package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.navigation.TravelNetwork;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointMetadata;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.shared.SharedWaypoint;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointMarkerStyle;
import cn.net.rms.confluxmap.core.waypoint.WaypointSet;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import cn.net.rms.confluxmap.core.waypoint.list.EditDraft;
import cn.net.rms.confluxmap.core.waypoint.list.GroupRef;
import cn.net.rms.confluxmap.core.waypoint.list.LocalWaypointListModel;
import cn.net.rms.confluxmap.core.waypoint.list.SharedWaypointListModel;
import cn.net.rms.confluxmap.core.waypoint.list.WaypointListModel;
import cn.net.rms.confluxmap.core.waypoint.list.WaypointRow;
import cn.net.rms.confluxmap.mc.net.WebMapClient;
import cn.net.rms.confluxmap.mc.net.shared.SharedWaypointClient;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.WaypointMarkerRenderer;
import cn.net.rms.confluxmap.mc.ui.widget.ConfluxTextButton;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointGridLayout.Cell;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.minecraft.client.MinecraftClient;
//#if MC>=12000
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
//#if MC>=12109
//$$ import net.minecraft.client.gui.Click;
//#endif

/**
 * Create/edit form for one waypoint: name, X/Y/Z (raw local coordinates in
 * {@link #dimensionId}), cross-dimension visibility with an optional Y override
 * for the linked-dimension view, a color palette, and a group selector - the
 * local store's waypoint sets or the shared server's groups. The dimension
 * itself and the normal/death type are fixed at creation; the temporary
 * lifecycle is the one editable exception, via the toggle beside the local
 * set cycler. Saves go through the unified list models; only the
 * archived-world store form writes the store directly.
 */
public final class WaypointEditScreen extends ConfluxScreen {
    private enum CreateTarget { LOCAL, PUBLIC }

    /** Unified location creation modal tab; the Waypoint tab is always the default. */
    private enum CreateTab {
        WAYPOINT("confluxmap.marker_create.tab.waypoint"),
        TRAVEL_NODE("confluxmap.marker_create.tab.travel_node");

        private final String labelKey;

        CreateTab(final String labelKey) {
            this.labelKey = labelKey;
        }

        String labelKey() {
            return labelKey;
        }
    }

    private static final Pattern NUMERIC = Pattern.compile("[+-]?\\d*(?:\\.\\d*)?(?:[eE][+-]?\\d*)?");
    private static final int[] PRESET_COLORS = {
        0xFFE74C3C, 0xFFE67E22, 0xFFF1C40F, 0xFF2ECC71,
        0xFF1ABC9C, 0xFF3498DB, 0xFF9B59B6, 0xFFECF0F1
    };
    // Geometry constants live in WaypointEditLayout so the spacing invariants are unit-testable.
    private static final int FIELD_HEIGHT = WaypointEditLayout.FIELD_HEIGHT;
    private static final int PRODUCT_CELL_WIDTH = 26;
    private static final int PRODUCT_PAGER_WIDTH = 14;
    private static final int PRODUCT_PANEL_HEIGHT = 51;

    private record ProductSlot(String item, Cell cell) {}
    // Must stay a same-file literal: ButtonWidgetTextureHeightTest resolves ButtonWidget
    // heights through same-file constant chains only, so this cannot alias the helper.
    private static final int SWATCH_SIZE = 20;
    private static final int SWATCH_GAP = WaypointEditLayout.SWATCH_GAP;
    private static final int CUSTOM_COLOR_WIDTH = WaypointEditLayout.CUSTOM_COLOR_WIDTH;
    private static final int OPTION_GAP = WaypointEditLayout.OPTION_GAP;
    private static final int CROSS_DIMENSION_WIDTH = WaypointEditLayout.CROSS_DIMENSION_WIDTH;
    private static final int CROSS_DIMENSION_Y_WIDTH = WaypointEditLayout.CROSS_DIMENSION_Y_WIDTH;

    private final Screen parent;
    private final UUID editingId;
    private final UUID metadataId;
    private final WorldIdentity metadataWorld;
    private WaypointMetadata metadataDraft = WaypointMetadata.EMPTY;
    private boolean metadataDirty;
    private final DimensionId dimensionId;
    private final Waypoint.Type type;
    private final long createdAtEpochMs;
    private final String initialGroup;
    private final boolean initialVisible;
    private final CreateTarget createTarget;
    private final SharedWaypointClient sharedWaypoints;
    private final LocalWaypointListModel localModel;
    private final SharedWaypointListModel sharedModel;
    private final WaypointStore boundLocalStore;
    private final Supplier<WaypointStore> localStoreSupplier;
    /** True when an archived/view world's store was explicitly bound instead of the live session. */
    private final boolean explicitLocalStore;
    private final boolean openedFromHotkey;
    /** Unified-template row of the waypoint being edited; the model routes updates by id. */
    private final WaypointRow editingRow;
    /** Travel-node seed from the right-click location menu; non-null enables the unified modal tabs. */
    private final TravelNode travelSeed;
    private final WorldIdentity travelOwner;
    private final TravelNetwork travelSnapshot;
    private String initialWaypointX;
    private String initialWaypointY;
    private String initialWaypointZ;
    private String initialTravelX;
    private String initialTravelY;
    private String initialTravelZ;
    private CreateTab createTab = CreateTab.WAYPOINT;
    private TravelNode.Kind travelKind;
    private DimensionId travelDimension;
    private UUID travelPartnerId;
    private String travelDraftName;
    private String travelDraftX;
    private String travelDraftY;
    private String travelDraftZ;
    /** Current auto-filled travel default label ("Nether portal"/"Bedrock hole"). */
    private String travelAutoName;
    private String travelErrorKey;
    private boolean travelWriteFailed;

    private TextFieldWidget nameField;
    private TextFieldWidget markerLabelField;
    private TextFieldWidget xField;
    private TextFieldWidget yField;
    private TextFieldWidget zField;
    private TextFieldWidget crossDimensionYField;
    private ButtonWidget setButton;
    private ButtonWidget groupButton;
    private ButtonWidget markerModeButton;
    private ButtonWidget iconButton;
    private ButtonWidget clearIconButton;
    private ButtonWidget deleteButton;
    private ButtonWidget doneButton;
    private ButtonWidget detailsButton;
    private ButtonWidget imagePreviewButton;
    private TextFieldWidget travelNameField;
    private TextFieldWidget travelXField;
    private TextFieldWidget travelYField;
    private TextFieldWidget travelZField;
    private ButtonWidget travelTypeButton;
    private ButtonWidget travelDimensionButton;
    private ButtonWidget travelPairButton;
    private WaypointEditLayout.TravelRows travelRowLayout;
    private final WaypointPhotoPreview imagePreview = new WaypointPhotoPreview();
    private List<String> setNames = List.of(WaypointSet.DEFAULT_NAME);
    private List<GroupRef> sharedGroups = List.of();
    private int selectedSetIndex;
    private int selectedGroupIndex;
    private final WaypointColorSelection colorSelection;
    private boolean crossDimensionVisible;
    private String selectedIconItemId = "";
    private String draftName;
    private String draftX;
    private String draftY;
    private String draftZ;
    private String draftGroup;
    private String draftMarkerLabel = "";
    private String draftCrossDimensionY = "";
    private boolean temporary;
    private WaypointMarkerMode markerMode = WaypointMarkerMode.TEXT;
    private boolean deleteConfirmationPending;
    private String errorKey;
    /** Row geometry for the current GUI height; rebuilt by every init(). */
    private WaypointEditLayout.Rows rowLayout;
    private WaypointEditLayout.DetailsRows detailsLayout;
    private int formScroll, productPage;
    private boolean productsExpanded = true;
    private final List<ProductSlot> productSlots = new ArrayList<>();
    private ProductSlot hoveredProduct;
    private CompactWaypointPanelLayout productPanel;
    private int productHoverX, productHoverY;
    private long productHoverUntil;

    private WaypointEditScreen(
        final Screen parent,
        final UUID editingId,
        final DimensionId dimensionId,
        final Waypoint.Type type,
        final long createdAtEpochMs,
        final String name,
        final double x,
        final double y,
        final double z,
        final int color,
        final String group,
        final boolean visible,
        final boolean crossDimensionVisible,
        final CreateTarget createTarget,
        final Supplier<WaypointStore> localStoreSupplier,
        final boolean openedFromHotkey,
        final WaypointRow editingRow,
        final TravelNode travelSeed
    ) {
        super(Texts.translatable(titleKey(editingId, createTarget)));
        this.parent = parent;
        this.editingId = editingId;
        this.metadataId = editingId == null ? UUID.randomUUID() : editingId;
        this.dimensionId = dimensionId;
        this.type = type;
        this.createdAtEpochMs = createdAtEpochMs;
        this.initialGroup = group == null ? WaypointSet.DEFAULT_NAME : group;
        this.initialVisible = visible;
        this.crossDimensionVisible = crossDimensionVisible;
        this.createTarget = createTarget;
        this.temporary = type == Waypoint.Type.TEMPORARY;
        this.openedFromHotkey = openedFromHotkey;
        this.editingRow = editingRow;
        this.travelSeed = travelSeed;
        this.initialWaypointX = formatCoord(x);
        this.initialWaypointY = formatCoord(y);
        this.initialWaypointZ = formatCoord(z);
        final ConfluxMapClient app = ConfluxMapClient.get();
        this.metadataWorld = app.waypointLibraryService().world();
        this.sharedWaypoints = app.sharedWaypoints();
        this.localModel = app.localWaypointListModel();
        this.sharedModel = app.sharedWaypointListModel();
        this.explicitLocalStore = createTarget == CreateTarget.LOCAL && localStoreSupplier != null;
        this.localStoreSupplier = createTarget == CreateTarget.LOCAL
            ? localStoreSupplier == null
                ? () -> app.waypointService().current()
                : localStoreSupplier
            : () -> null;
        this.boundLocalStore = this.localStoreSupplier.get();
        if (!explicitLocalStore && metadataWorld != null) {
            metadataDraft = app.waypointLibraryService().library().get(metadataId, createTarget == CreateTarget.PUBLIC);
        }
        if (travelSeed != null) {
            this.travelOwner = app.gameBridge().session().world();
            this.travelSnapshot = app.navigation().store().network();
            this.travelKind = travelSeed.kind();
            this.travelDimension = travelSeed.dimension();
            this.travelDraftName = travelSeed.name();
            this.travelAutoName = travelSeed.name();
            this.initialTravelX = Integer.toString(travelSeed.x());
            this.initialTravelY = Integer.toString(travelSeed.y());
            this.initialTravelZ = Integer.toString(travelSeed.z());
            this.travelDraftX = this.initialTravelX;
            this.travelDraftY = this.initialTravelY;
            this.travelDraftZ = this.initialTravelZ;
        } else {
            this.travelOwner = null;
            this.travelSnapshot = null;
            this.initialTravelX = "";
            this.initialTravelY = "";
            this.initialTravelZ = "";
        }
        this.colorSelection = new WaypointColorSelection(color);
        this.draftName = name;
        this.draftX = this.initialWaypointX;
        this.draftY = this.initialWaypointY;
        this.draftZ = this.initialWaypointZ;
        this.draftGroup = this.initialGroup;
    }

    /** Prefilled with {@code x/y/z}, taken as-is in the dimension the player is currently viewing/standing in. */
    public static WaypointEditScreen forCreate(
        final Screen parent, final DimensionId dimensionId, final double x, final double y, final double z
    ) {
        return forCreate(parent, dimensionId, x, y, z, WaypointSet.DEFAULT_NAME);
    }

    /** Local create form preselecting one of the current world's waypoint sets. */
    public static WaypointEditScreen forCreate(
        final Screen parent,
        final DimensionId dimensionId,
        final double x,
        final double y,
        final double z,
        final String initialSetName
    ) {
        return new WaypointEditScreen(
            parent, null, dimensionId, Waypoint.Type.NORMAL, System.currentTimeMillis(),
            "", x, y, z, PRESET_COLORS[5], initialSetName, true, false,
            CreateTarget.LOCAL, null, false, null, null
        );
    }

    /**
     * Local create form bound to an explicitly selected archived world's store. A non-null
     * {@code travelSeed} turns the dialog into the unified location creation modal: its
     * [Waypoint] / [Travel Node] tab switch starts on Waypoint and offers a new travel node
     * prefilled with the seed's location.
     */
    static WaypointEditScreen forCreate(
        final Screen parent,
        final DimensionId dimensionId,
        final double x,
        final double y,
        final double z,
        final Supplier<WaypointStore> localStoreSupplier,
        final TravelNode travelSeed
    ) {
        return new WaypointEditScreen(
            parent, null, dimensionId, Waypoint.Type.NORMAL, System.currentTimeMillis(),
            "", x, y, z, PRESET_COLORS[5], WaypointSet.DEFAULT_NAME, true, false,
            CreateTarget.LOCAL, localStoreSupplier, false, null, travelSeed
        );
    }

    /** Local create form opened directly by the gameplay hotkey. */
    public static WaypointEditScreen forHotkeyCreate(
        final DimensionId dimensionId,
        final double x,
        final double y,
        final double z
    ) {
        return new WaypointEditScreen(
            null, null, dimensionId, Waypoint.Type.NORMAL, System.currentTimeMillis(),
            "", x, y, z, PRESET_COLORS[5], WaypointSet.DEFAULT_NAME, true, false,
            CreateTarget.LOCAL, null, true, null, null
        );
    }

    /** Prefilled import form; saving still requires an explicit user action. */
    public static WaypointEditScreen forCreate(
        final Screen parent,
        final DimensionId dimensionId,
        final String name,
        final double x,
        final double y,
        final double z
    ) {
        return new WaypointEditScreen(
            parent, null, dimensionId, Waypoint.Type.NORMAL, System.currentTimeMillis(),
            name, x, y, z, PRESET_COLORS[5], "", true, false,
            CreateTarget.LOCAL, null, false, null, null
        );
    }

    public static WaypointEditScreen forPublicCreate(
        final Screen parent, final DimensionId dimensionId, final double x, final double y, final double z
    ) {
        return new WaypointEditScreen(
            parent, null, dimensionId, Waypoint.Type.NORMAL, System.currentTimeMillis(),
            "", x, y, z, PRESET_COLORS[5], "", true, false, CreateTarget.PUBLIC, null, false, null, null
        );
    }

    public static WaypointEditScreen forEdit(final Screen parent, final Waypoint waypoint) {
        final WaypointEditScreen screen = new WaypointEditScreen(
            parent, waypoint.id, waypoint.dimensionId, waypoint.type, waypoint.createdAtEpochMs,
            waypoint.name, waypoint.x, waypoint.y, waypoint.z, waypoint.colorArgb, waypoint.group,
            waypoint.visible, waypoint.crossDimensionVisible,
            CreateTarget.LOCAL, null, false, wrapLocal(waypoint), null
        );
        return withCrossDimensionY(withMarkerStyle(screen, waypoint.iconItemId, waypoint.markerLabel),
            waypoint.crossDimensionY
        );
    }

    static WaypointEditScreen forEdit(
        final Screen parent,
        final Waypoint waypoint,
        final Supplier<WaypointStore> localStoreSupplier
    ) {
        final WaypointEditScreen screen = new WaypointEditScreen(
            parent, waypoint.id, waypoint.dimensionId, waypoint.type, waypoint.createdAtEpochMs,
            waypoint.name, waypoint.x, waypoint.y, waypoint.z, waypoint.colorArgb, waypoint.group,
            waypoint.visible, waypoint.crossDimensionVisible,
            CreateTarget.LOCAL, localStoreSupplier, false, wrapLocal(waypoint), null
        );
        return withCrossDimensionY(withMarkerStyle(screen, waypoint.iconItemId, waypoint.markerLabel),
            waypoint.crossDimensionY
        );
    }

    public static WaypointEditScreen forPublicEdit(final Screen parent, final WaypointRow row) {
        final WaypointEditScreen screen = new WaypointEditScreen(
            parent, row.id(), row.dimensionId(), row.type(), System.currentTimeMillis(),
            row.name(), row.x(), row.y(), row.z(), row.colorArgb(), row.groupKey(),
            true, row.crossDimensionVisible(),
            CreateTarget.PUBLIC, null, false, row, null
        );
        return withCrossDimensionY(withMarkerStyle(screen, row.iconItemId(), row.markerLabel()),
            ConfluxMapClient.get().config().sharedWaypointCrossDimensionY(row.id())
        );
    }

    public static WaypointEditScreen forPublicEdit(final Screen parent, final SharedWaypoint waypoint) {
        final ConfluxMapClient app = ConfluxMapClient.get();
        return forPublicEdit(parent, new WaypointRow(
            waypoint.id(), waypoint.name(), "", waypoint.dimensionId(),
            waypoint.x(), waypoint.y(), waypoint.z(), waypoint.colorArgb(), waypoint.type(),
            waypoint.iconItemId(), waypoint.markerLabel(),
            waypoint.groupId() == null ? GroupRef.UNGROUPED_KEY : waypoint.groupId().toString(),
            false, false,
            app.config().isSharedWaypointCrossDimensionVisible(waypoint.id()),
            ""
        ));
    }

    /** The model routes updates by id; the wrapper only carries identity and ownership. */
    private static WaypointRow wrapLocal(final Waypoint waypoint) {
        return new WaypointRow(
            waypoint.id, waypoint.name, "", waypoint.dimensionId,
            waypoint.x, waypoint.y, waypoint.z, waypoint.colorArgb, waypoint.type,
            waypoint.iconItemId, waypoint.markerLabel, waypoint.group,
            !waypoint.visible, false, waypoint.crossDimensionVisible, ""
        );
    }

    private static WaypointEditScreen withMarkerStyle(
        final WaypointEditScreen screen,
        final String iconItemId,
        final String markerLabel
    ) {
        screen.selectedIconItemId = iconItemId;
        screen.draftMarkerLabel = markerLabel;
        screen.markerMode = WaypointMarkerMode.initial(iconItemId);
        return screen;
    }

    private static WaypointEditScreen withCrossDimensionY(
        final WaypointEditScreen screen,
        final Double crossDimensionY
    ) {
        screen.draftCrossDimensionY =
            crossDimensionY != null && Double.isFinite(crossDimensionY)
                ? formatCoord(crossDimensionY)
                : "";
        return screen;
    }

    private static String titleKey(final UUID editingId, final CreateTarget target) {
        if (editingId != null) {
            return "confluxmap.screen.waypoint.edit";
        }
        return switch (target) {
            case LOCAL -> "confluxmap.screen.waypoint.create";
            case PUBLIC -> "confluxmap.screen.waypoint.create_public";
        };
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (isTravelTabActive()) {
            initTravelNodeForm();
            return;
        }
        initWaypointForm();
    }

    /** Builds the waypoint edit/create form, including the unified modal's tabs when offered. */
    private void initWaypointForm() {
        clearTravelWidgets();
        final int centerX = width / 2;
        addCreateTabs();
        final boolean showImages = ConfluxMapClient.get().waypointListMemory().options().images && supportsPrivateAttachments();
        detailsLayout = detailsSupported()
            ? WaypointEditLayout.detailsRows(height, showImages, hasTravelTab()) : null;
        formScroll = detailsLayout == null ? 0 : Math.min(formScroll, detailsLayout.maxScroll());
        rowLayout = detailsLayout == null
            ? WaypointEditLayout.rows(height, showImages, hasTravelTab())
            : detailsLayout.form(formScroll);
        final WaypointEditLayout.Rows rows = rowLayout;
        productSlots.clear();
        hoveredProduct = null;
        productPanel = null;

        nameField = new TextFieldWidget(
            this.textRenderer,
            centerX - WaypointEditLayout.FORM_WIDTH / 2,
            rows.nameFieldY(),
            WaypointEditLayout.FORM_WIDTH,
            FIELD_HEIGHT,
            Text.of("")
        );
        nameField.setMaxLength(64);
        nameField.setText(draftName);
        addDrawableChild(nameField);
        if (openedFromHotkey) {
            deferInitialFocusUntilNextTick(nameField);
        } else {
            setInitialFocus(nameField);
        }

        final int coordWidth = WaypointEditLayout.COORD_WIDTH;
        final int coordGap = WaypointEditLayout.COORD_GAP;
        final int coordsLeft = centerX - (coordWidth * 3 + coordGap * 2) / 2;
        xField = numericField(coordsLeft, rows.coordsY(), coordWidth, draftX);
        yField = numericField(coordsLeft + coordWidth + coordGap, rows.coordsY(), coordWidth, draftY);
        zField = numericField(coordsLeft + (coordWidth + coordGap) * 2, rows.coordsY(), coordWidth, draftZ);
        addDrawableChild(xField);
        addDrawableChild(yField);
        addDrawableChild(zField);

        setButton = null;
        groupButton = null;
        if (createTarget == CreateTarget.LOCAL) {
            setNames = localSetNames();
            selectedSetIndex = Math.max(0, setNames.indexOf(draftGroup));
            // DEATH keeps the full-width cycler (its type is fixed at creation);
            // every other local form splits the row with the temporary toggle.
            final boolean typeSwitchable = type != Waypoint.Type.DEATH;
            final int setWidth = typeSwitchable
                ? WaypointEditLayout.SET_SELECTOR_WIDTH
                : WaypointEditLayout.FORM_WIDTH;
            setButton = addDrawableChild(Widgets.button(
                centerX - WaypointEditLayout.FORM_WIDTH / 2,
                rows.groupY(),
                setWidth,
                FIELD_HEIGHT,
                selectedSetLabel(),
                button -> selectNextSet()
            ));
            if (typeSwitchable) {
                final ButtonWidget temporaryButton = addDrawableChild(Widgets.button(
                    centerX - WaypointEditLayout.FORM_WIDTH / 2 + setWidth
                        + WaypointEditLayout.OPTION_GAP,
                    rows.groupY(),
                    WaypointEditLayout.TEMPORARY_WIDTH,
                    FIELD_HEIGHT,
                    temporaryLabel(),
                    button -> {
                        temporary = !temporary;
                        button.setMessage(temporaryLabel());
                    }
                ));
                setHoverTooltip(temporaryButton, "confluxmap.screen.waypoint.temporary_hint");
            }
        } else if (createTarget == CreateTarget.PUBLIC) {
            sharedGroups = sharedModel.groupsForDisplay();
            selectedGroupIndex = Math.max(0, indexOfGroupKey(draftGroup));
            groupButton = addDrawableChild(Widgets.button(
                centerX - WaypointEditLayout.FORM_WIDTH / 2,
                rows.groupY(),
                WaypointEditLayout.FORM_WIDTH,
                FIELD_HEIGHT,
                selectedGroupLabel(),
                button -> selectNextSharedGroup()
            ));
            final boolean supported = sharedModel.supportsInFormGroupSelection();
            groupButton.active = supported;
            if (!supported) {
                setDisabledTooltip(groupButton, "confluxmap.shared_waypoints.group_mutations_unsupported");
            }
        }

        // The preset swatches and the custom color cell form one centered grid.
        final int swatchLeft =
            centerX - WaypointEditLayout.swatchRowWidth(PRESET_COLORS.length) / 2;
        for (int i = 0; i < PRESET_COLORS.length; i++) {
            final int color = PRESET_COLORS[i];
            final int x = swatchLeft + i * (SWATCH_SIZE + SWATCH_GAP);
            addColorSwatch(x, rows.swatchesY(), () -> color, () -> colorSelection.selectPreset(color));
        }
        addColorSwatch(
            swatchLeft + PRESET_COLORS.length * (SWATCH_SIZE + SWATCH_GAP),
            rows.swatchesY(),
            colorSelection::custom,
            colorSelection::selectCustom
        );

        // One options row below the grid: the custom color button, then the cross-dimension
        // toggle with its Y override beside it. The Y field keeps a fixed slot (hidden while
        // the toggle is off) so flipping the toggle never reflows the form.
        final int optionsLeft = centerX - WaypointEditLayout.optionsRowWidth() / 2;
        addDrawableChild(Widgets.button(
            optionsLeft,
            rows.optionsY(),
            CUSTOM_COLOR_WIDTH,
            FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.color_custom"),
            button -> openColorPicker()
        ));

        addDrawableChild(Widgets.button(
            optionsLeft + CUSTOM_COLOR_WIDTH + OPTION_GAP,
            rows.optionsY(),
            CROSS_DIMENSION_WIDTH,
            FIELD_HEIGHT,
            crossDimensionLabel(),
            button -> {
                crossDimensionVisible = !crossDimensionVisible;
                button.setMessage(crossDimensionLabel());
                updateCrossDimensionYVisibility();
            }
        ));
        crossDimensionYField = numericField(
            optionsLeft + CUSTOM_COLOR_WIDTH + OPTION_GAP + CROSS_DIMENSION_WIDTH + OPTION_GAP,
            rows.optionsY(),
            CROSS_DIMENSION_Y_WIDTH,
            draftCrossDimensionY
        );
        addDrawableChild(crossDimensionYField);
        setHoverTooltip(
            crossDimensionYField,
            "confluxmap.screen.waypoint.cross_dimension_y"
        );
        updateCrossDimensionYVisibility();

        final boolean markerStyleSupported = createTarget == CreateTarget.LOCAL
            || sharedWaypoints.supportsMarkerStyle();
        markerModeButton = addDrawableChild(Widgets.button(
            centerX - WaypointEditLayout.FORM_WIDTH / 2,
            rows.markerY(),
            WaypointEditLayout.MARKER_MODE_WIDTH,
            FIELD_HEIGHT,
            markerModeLabel(),
            ignored -> selectNextMarkerMode()
        ));
        markerModeButton.active = markerStyleSupported;
        markerLabelField = new TextFieldWidget(
            this.textRenderer,
            centerX + WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP
                - WaypointEditLayout.FORM_WIDTH / 2,
            rows.markerY(),
            WaypointEditLayout.MARKER_CONTROL_WIDTH,
            FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.marker_label")
        );
        markerLabelField.setMaxLength(6);
        markerLabelField.setText(draftMarkerLabel);
        final String[] lastValidMarkerLabel = {draftMarkerLabel};
        Widgets.setChangedListener(markerLabelField, value -> {
            if (validMarkerLabel(value)) {
                lastValidMarkerLabel[0] = value;
            } else {
                Widgets.setText(markerLabelField, lastValidMarkerLabel[0]);
            }
        });
        addDrawableChild(markerLabelField);
        iconButton = addDrawableChild(Widgets.button(
            centerX + WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP
                - WaypointEditLayout.FORM_WIDTH / 2,
            rows.markerY(),
            WaypointEditLayout.MARKER_ICON_WIDTH,
            FIELD_HEIGHT,
            iconButtonMessage(),
            ignored -> openIconPicker()
        ));
        clearIconButton = addDrawableChild(Widgets.button(
            centerX + WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP
                - WaypointEditLayout.FORM_WIDTH / 2 + WaypointEditLayout.MARKER_ICON_WIDTH
                + WaypointEditLayout.MARKER_GAP,
            rows.markerY(),
            WaypointEditLayout.MARKER_CLEAR_WIDTH,
            FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.icon_clear"),
            button -> {
                selectedIconItemId = "";
                button.active = false;
            }
        ));
        updateMarkerControls(markerStyleSupported);
        if (!markerStyleSupported) {
            setDisabledTooltip(markerModeButton, "confluxmap.screen.waypoint.marker_style_unsupported");
            setDisabledTooltip(markerLabelField, "confluxmap.screen.waypoint.marker_style_unsupported");
            setDisabledTooltip(iconButton, "confluxmap.screen.waypoint.marker_style_unsupported");
            setDisabledTooltip(clearIconButton, "confluxmap.screen.waypoint.marker_style_unsupported");
        }

        imagePreviewButton = null;
        if (showImages) {
            final int left = centerX - WaypointEditLayout.FORM_WIDTH / 2;
            final var insert = addDrawableChild(Widgets.button(left, rows.imageY(), WaypointEditLayout.MARKER_MODE_WIDTH, FIELD_HEIGHT,
                WaypointImagesScreen.label("insert"), button -> openImages()));
            insert.active = editingId != null && metadataAvailable();
            if (editingId == null) setDisabledTooltip(insert, "confluxmap.photos.save_first");
            if (insert.active) {
                imagePreview.show(new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService.Key(
                    metadataWorld, createTarget == CreateTarget.PUBLIC, metadataId));
                imagePreviewButton = addDrawableChild(Widgets.button(
                    left + WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP, rows.imageY(),
                    36, FIELD_HEIGHT, Texts.literal(""), button -> openImages()));
                Widgets.setVisible(imagePreviewButton, false);
            }
        }

        final int footerLeft = centerX - WaypointEditLayout.FORM_WIDTH / 2;
        detailsButton = null;
        if (detailsLayout != null) {
            detailsButton = addDrawableChild(Widgets.button(
                footerLeft, detailsLayout.noteY() - formScroll, WaypointEditLayout.MARKER_MODE_WIDTH, FIELD_HEIGHT,
                Texts.translatable("confluxmap.waypoint_details.open"), button -> openDetails()
            ));
            detailsButton.active = metadataAvailable();
            setDisabledTooltip(detailsButton, "confluxmap.screen.waypoints.star_read_only");
            addProductRow(footerLeft, detailsLayout.productY() - formScroll);
            for (var child : children()) {
                if (child instanceof ClickableWidget widget) Widgets.setVisible(widget, Widgets.isVisible(widget) && inForm(widget));
            }
            if (!Widgets.isVisible(nameField)) setFocused(null);
        }
        if (createTarget == CreateTarget.PUBLIC && editingId != null && metadataWorld != null
            && WebMapClient.flag("albumUpload")) {
            addDrawableChild(Widgets.button(
                Math.max(4, width - 112), 4, 108, FIELD_HEIGHT,
                Texts.translatable("confluxmap.webmap.image_upload"), button ->
                    openWebPhotoSelection()
            ));
        }
        final int footerY = WaypointEditLayout.footerY(height);
        final boolean editing = editingId != null;
        final int footerButtonWidth = editing ? WaypointEditLayout.FOOTER_EDIT_WIDTH : WaypointEditLayout.FOOTER_CREATE_WIDTH;
        final int footerGap = editing ? WaypointEditLayout.FOOTER_GAP : WaypointEditLayout.FOOTER_CREATE_GAP;
        if (editing) {
            deleteButton = addDrawableChild(Widgets.button(
                footerLeft,
                footerY,
                footerButtonWidth,
                FIELD_HEIGHT,
                deleteButtonMessage(),
                ignored -> onDelete()
            ));
            refreshDeleteButton();
        } else {
            deleteButton = null;
        }
        final int doneX = editing ? footerLeft + footerButtonWidth + footerGap : footerLeft;
        doneButton = addDrawableChild(Widgets.button(
            doneX, footerY, footerButtonWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.done"), b -> onDone()
        ));
        if (createTarget == CreateTarget.LOCAL) {
            final WaypointListModel.Permission localWrite = localWritePermission();
            doneButton.active = localWrite.granted();
            setDisabledTooltip(doneButton, localWrite.reasonKey());
        } else if (createTarget == CreateTarget.PUBLIC) {
            updatePublicDoneButton();
        }
        final int cancelX = doneX + footerButtonWidth + footerGap;
        addDrawableChild(Widgets.button(
            cancelX, footerY, footerButtonWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.cancel"), b -> onCancel()
        ));
        setEnterAction(() -> doneButton != null && doneButton.active, this::onDone);
    }

    /** True when this dialog is the unified location creation modal with the Travel Node tab. */
    private boolean hasTravelTab() {
        return travelSeed != null && editingId == null;
    }

    private boolean isTravelTabActive() {
        return hasTravelTab() && createTab == CreateTab.TRAVEL_NODE;
    }

    private void clearTravelWidgets() {
        travelNameField = null;
        travelXField = null;
        travelYField = null;
        travelZField = null;
        travelTypeButton = null;
        travelDimensionButton = null;
        travelPairButton = null;
        travelRowLayout = null;
    }

    /**
     * Sharp rectangular tab buttons in the same style as the config/waypoint list tabs:
     * the active tab is bracketed. They replace the title band so the form rows keep their
     * existing clearance at the 240px GUI floor.
     */
    private void addCreateTabs() {
        if (!hasTravelTab()) {
            return;
        }
        final int left = width / 2 - WaypointEditLayout.FORM_WIDTH / 2;
        for (final CreateTab tab : CreateTab.values()) {
            final Text label = Texts.translatable(tab.labelKey());
            final Text shown = tab == createTab
                ? Texts.literal(MarkerCreateDraft.tabLabel(label.getString(), true))
                : label;
            addDrawableChild(Widgets.button(
                left + tab.ordinal() * (WaypointEditLayout.CREATE_TAB_WIDTH + WaypointEditLayout.CREATE_TAB_GAP),
                WaypointEditLayout.CREATE_TAB_Y,
                WaypointEditLayout.CREATE_TAB_WIDTH,
                WaypointEditLayout.CREATE_TAB_HEIGHT,
                shown,
                ignored -> selectCreateTab(tab)
            ));
        }
    }

    private void selectCreateTab(final CreateTab next) {
        if (next == createTab || !hasTravelTab()) {
            return;
        }
        captureActiveDraft();
        if (createTab == CreateTab.WAYPOINT && next == CreateTab.TRAVEL_NODE) {
            travelDraftName = MarkerCreateDraft.nameToTravel(draftName, travelDraftName, travelAutoName);
            travelDraftX = MarkerCreateDraft.coordinateToTravel(draftX, initialWaypointX, travelDraftX);
            travelDraftY = MarkerCreateDraft.coordinateToTravel(draftY, initialWaypointY, travelDraftY);
            travelDraftZ = MarkerCreateDraft.coordinateToTravel(draftZ, initialWaypointZ, travelDraftZ);
            initialWaypointX = draftX == null ? "" : draftX.strip();
            initialWaypointY = draftY == null ? "" : draftY.strip();
            initialWaypointZ = draftZ == null ? "" : draftZ.strip();
            initialTravelX = travelDraftX;
            initialTravelY = travelDraftY;
            initialTravelZ = travelDraftZ;
        } else if (createTab == CreateTab.TRAVEL_NODE && next == CreateTab.WAYPOINT) {
            draftName = MarkerCreateDraft.nameToWaypoint(travelDraftName, draftName, travelAutoName);
            draftX = MarkerCreateDraft.coordinateToWaypoint(travelDraftX, initialTravelX, draftX);
            draftY = MarkerCreateDraft.coordinateToWaypoint(travelDraftY, initialTravelY, draftY);
            draftZ = MarkerCreateDraft.coordinateToWaypoint(travelDraftZ, initialTravelZ, draftZ);
            initialTravelX = travelDraftX == null ? "" : travelDraftX.strip();
            initialTravelY = travelDraftY == null ? "" : travelDraftY.strip();
            initialTravelZ = travelDraftZ == null ? "" : travelDraftZ.strip();
            initialWaypointX = draftX;
            initialWaypointY = draftY;
            initialWaypointZ = draftZ;
        }
        createTab = next;
        errorKey = null;
        travelErrorKey = null;
        setFocused(null);
        clearChildren();
        init();
    }

    /** Builds the Travel Node creation form at the same pre-filled location as the Waypoint tab. */
    private void initTravelNodeForm() {
        nameField = null;
        markerLabelField = null;
        xField = null;
        yField = null;
        zField = null;
        crossDimensionYField = null;
        setButton = null;
        groupButton = null;
        markerModeButton = null;
        iconButton = null;
        clearIconButton = null;
        deleteButton = null;
        doneButton = null;
        detailsButton = null;
        imagePreviewButton = null;
        rowLayout = null;
        detailsLayout = null;
        productSlots.clear();
        hoveredProduct = null;
        productPanel = null;
        productPage = 0;

        addCreateTabs();
        travelRowLayout = WaypointEditLayout.travelRows(height);
        final int centerX = width / 2;
        final int left = centerX - WaypointEditLayout.FORM_WIDTH / 2;
        final int stride = WaypointEditLayout.COORD_WIDTH + WaypointEditLayout.COORD_GAP;
        travelNameField = travelField(left, travelRowLayout.nameY(), WaypointEditLayout.FORM_WIDTH,
            Texts.translatable("confluxmap.screen.waypoint.name"), travelDraftName);
        travelXField = travelField(left, travelRowLayout.coordsY(), WaypointEditLayout.COORD_WIDTH,
            Texts.literal("X"), travelDraftX);
        travelYField = travelField(left + stride, travelRowLayout.coordsY(), WaypointEditLayout.COORD_WIDTH,
            Texts.literal("Y"), travelDraftY);
        travelZField = travelField(left + 2 * stride, travelRowLayout.coordsY(), WaypointEditLayout.COORD_WIDTH,
            Texts.literal("Z"), travelDraftZ);
        travelTypeButton = addDrawableChild(Widgets.button(left, travelRowLayout.typeY(),
            WaypointEditLayout.FORM_WIDTH, FIELD_HEIGHT, travelTypeLabel(), button -> toggleTravelKind()));
        travelDimensionButton = addDrawableChild(Widgets.button(left, travelRowLayout.dimensionY(),
            WaypointEditLayout.FORM_WIDTH, FIELD_HEIGHT, travelDimensionLabel(), button -> toggleTravelDimension()));
        travelPairButton = addDrawableChild(Widgets.button(left, travelRowLayout.pairingY(),
            WaypointEditLayout.FORM_WIDTH, FIELD_HEIGHT, travelPairLabel(), button -> cycleTravelPartner()));
        final int footerY = WaypointEditLayout.footerY(height);
        doneButton = addDrawableChild(Widgets.button(left, footerY,
            WaypointEditLayout.FOOTER_CREATE_WIDTH, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.done"), b -> onDone()));
        addDrawableChild(Widgets.button(left + WaypointEditLayout.FOOTER_CREATE_WIDTH
                + WaypointEditLayout.FOOTER_CREATE_GAP,
            footerY, WaypointEditLayout.FOOTER_CREATE_WIDTH, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.cancel"), b -> onCancel()));
        setEnterAction(() -> doneButton != null && doneButton.active, this::onDone);
        if (openedFromHotkey) {
            deferInitialFocusUntilNextTick(travelNameField);
        } else {
            setInitialFocus(travelNameField);
        }
        refreshTravelControls();
    }

    private TextFieldWidget travelField(
        final int x,
        final int y,
        final int width,
        final Text label,
        final String initial
    ) {
        final TextFieldWidget field = addDrawableChild(
            new TextFieldWidget(this.textRenderer, x, y, width, FIELD_HEIGHT, label)
        );
        field.setMaxLength(64);
        Widgets.setText(field, initial == null ? "" : initial);
        Widgets.setChangedListener(field, ignored -> validateTravelForm());
        return field;
    }

    private void toggleTravelKind() {
        final String previousAuto = travelAutoName;
        travelKind = travelKind == TravelNode.Kind.PORTAL
            ? TravelNode.Kind.HOLE : TravelNode.Kind.PORTAL;
        if (travelKind == TravelNode.Kind.HOLE) {
            travelDimension = DimensionId.NETHER;
        }
        final String nextAuto = travelTypeLabel().getString();
        if (travelNameField != null && Widgets.text(travelNameField).equals(previousAuto)) {
            Widgets.setText(travelNameField, nextAuto);
            travelDraftName = nextAuto;
        }
        travelAutoName = nextAuto;
        travelPartnerId = null;
        refreshTravelControls();
    }

    private void toggleTravelDimension() {
        if (travelKind != TravelNode.Kind.PORTAL) {
            return;
        }
        travelDimension = DimensionId.NETHER.equals(travelDimension)
            ? DimensionId.OVERWORLD : DimensionId.NETHER;
        travelPartnerId = null;
        refreshTravelControls();
    }

    private void cycleTravelPartner() {
        if (travelKind != TravelNode.Kind.PORTAL || travelSnapshot == null) {
            return;
        }
        final List<TravelNode> candidates = travelSnapshot.nodes().values().stream()
            .filter(node -> node.kind() == TravelNode.Kind.PORTAL
                && !node.id().equals(travelSeed.id())
                && !node.dimension().equals(travelDimension))
            .filter(node -> travelSnapshot.partner(node.id()) == null)
            .toList();
        int current = -1;
        if (travelPartnerId != null) {
            for (int index = 0; index < candidates.size(); index++) {
                if (candidates.get(index).id().equals(travelPartnerId)) {
                    current = index;
                    break;
                }
            }
        }
        final int next = current + 1;
        travelPartnerId = next < candidates.size() ? candidates.get(next).id() : null;
        refreshTravelControls();
    }

    private Text travelTypeLabel() {
        return Texts.translatable(travelKind == TravelNode.Kind.PORTAL
            ? "confluxmap.travel.portal" : "confluxmap.travel.hole");
    }

    private Text travelDimensionLabel() {
        return Texts.translatable(DimensionId.NETHER.equals(travelDimension)
            ? "confluxmap.dimension.the_nether" : "confluxmap.dimension.overworld");
    }

    private Text travelPairLabel() {
        if (travelKind == TravelNode.Kind.HOLE) {
            return Texts.translatable("confluxmap.travel.layers");
        }
        final TravelNode partner = travelPartnerId == null || travelSnapshot == null
            ? null : travelSnapshot.nodes().get(travelPartnerId);
        if (partner == null) {
            return Texts.translatable("confluxmap.travel.unpaired");
        }
        return Texts.literal(trimWithEllipsis(
            "↔ " + TravelNodeEditScreen.coordinates(partner) + " · " + partner.name(),
            WaypointEditLayout.FORM_WIDTH - 12
        ));
    }

    private void refreshTravelControls() {
        if (travelTypeButton != null) {
            travelTypeButton.setMessage(travelTypeLabel());
        }
        if (travelDimensionButton != null) {
            travelDimensionButton.setMessage(travelDimensionLabel());
            travelDimensionButton.active = travelKind == TravelNode.Kind.PORTAL;
        }
        if (travelPairButton != null) {
            travelPairButton.setMessage(travelPairLabel());
            travelPairButton.active = travelKind == TravelNode.Kind.PORTAL;
        }
        validateTravelForm();
    }

    private boolean validateTravelForm() {
        if (travelNameField == null || travelXField == null || travelYField == null
            || travelZField == null) {
            return false;
        }
        final TravelStore store = ConfluxMapClient.get().navigation().store();
        if (!store.writable()) {
            travelErrorKey = "confluxmap.travel.read_only";
        } else if (travelSnapshot != store.network()) {
            travelErrorKey = "confluxmap.travel.changed";
        } else if (Widgets.text(travelNameField).isBlank()) {
            travelErrorKey = "confluxmap.screen.waypoint.error.name_required";
        } else if (MarkerCreateDraft.parseCoordinate(Widgets.text(travelXField)) == null
            || MarkerCreateDraft.parseCoordinate(Widgets.text(travelYField)) == null
            || MarkerCreateDraft.parseCoordinate(Widgets.text(travelZField)) == null) {
            travelErrorKey = "confluxmap.screen.waypoint.error.invalid_coordinates";
        } else {
            travelErrorKey = null;
        }
        if (doneButton != null) {
            doneButton.active = travelErrorKey == null;
        }
        return travelErrorKey == null;
    }

    private void commitTravelNode() {
        if (!validateTravelForm() || isClosing()) {
            return;
        }
        final ConfluxMapClient app = ConfluxMapClient.get();
        final TravelStore store = app.navigation().store();
        if (!app.companionSession().waypointsAllowed() || !store.writable()
            || !TravelNode.supported(travelDimension)
            || (travelKind == TravelNode.Kind.HOLE && !DimensionId.NETHER.equals(travelDimension))) {
            validateTravelForm();
            return;
        }
        final Integer parsedX = MarkerCreateDraft.parseCoordinate(Widgets.text(travelXField));
        final Integer parsedY = MarkerCreateDraft.parseCoordinate(Widgets.text(travelYField));
        final Integer parsedZ = MarkerCreateDraft.parseCoordinate(Widgets.text(travelZField));
        if (parsedX == null || parsedY == null || parsedZ == null) {
            validateTravelForm();
            return;
        }
        final TravelNode node = new TravelNode(
            travelSeed.id(), Widgets.text(travelNameField), travelKind, travelDimension,
            parsedX, parsedY, parsedZ
        );
        if (store.update(travelOwner, travelSnapshot, travelSnapshot.save(node, travelPartnerId))) {
            requestClose(parent);
        } else {
            validateTravelForm();
        }
    }

    private void tickTravelTab() {
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (travelOwner == null || !travelOwner.equals(app.gameBridge().session().world())
            || !app.companionSession().waypointsAllowed()) {
            requestClose(parent);
            return;
        }
        if (app.navigation().store().consumeWriteFailure()) {
            travelWriteFailed = true;
        }
        Widgets.tick(travelNameField);
        Widgets.tick(travelXField);
        Widgets.tick(travelYField);
        Widgets.tick(travelZField);
        validateTravelForm();
    }

    private void addProductRow(int left, int y) {
        int labelWidth = WaypointEditLayout.MARKER_MODE_WIDTH - FIELD_HEIGHT - WaypointEditLayout.MARKER_GAP;
        addDrawableChild(Widgets.button(left, y, labelWidth, FIELD_HEIGHT,
            Texts.translatable(productsExpanded ? "confluxmap.waypoint_details.products_expanded"
                : "confluxmap.waypoint_details.products_collapsed"), button -> {
                productsExpanded = !productsExpanded;
                rebuildForm();
            }));
        var plus = addDrawableChild(Widgets.button(left + labelWidth + WaypointEditLayout.MARKER_GAP, y,
            FIELD_HEIGHT, FIELD_HEIGHT, Texts.literal("+"), b -> openProductPicker()));
        plus.active = metadataAvailable();
        setHoverTooltip(plus, "confluxmap.waypoint_details.add_product");

        if (!productsExpanded || !detailsLayout.contains(y, FIELD_HEIGHT)) return;
        List<String> items = new ArrayList<>(metadataDraft.resourceItems());
        int x = left + WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP;
        int capacity = productCapacity(items.size());
        int pages = Math.max(1, (items.size() + capacity - 1) / capacity);
        productPage = Math.min(productPage, pages - 1);
        int start = productPage * capacity;
        for (int i = start; i < Math.min(items.size(), start + capacity); i++) {
            String id = items.get(i);
            int cellX = x + (i - start) * PRODUCT_CELL_WIDTH;
            productSlots.add(new ProductSlot(id, new Cell(i, cellX, y, PRODUCT_CELL_WIDTH - 2, FIELD_HEIGHT)));
            var slot = new ConfluxTextButton(cellX, y, PRODUCT_CELL_WIDTH - 2, FIELD_HEIGHT,
                Texts.literal(WaypointDetailsText.itemName(id)), b -> openProductAmount(id)) {
                @Override protected void drawForeground(GuiDraw draw) { }
            };
            addDrawableChild(slot).active = metadataAvailable();
        }
        if (pages > 1) {
            int arrows = left + WaypointEditLayout.FORM_WIDTH - 2 * PRODUCT_PAGER_WIDTH - 2;
            addDrawableChild(Widgets.button(arrows, y, PRODUCT_PAGER_WIDTH, FIELD_HEIGHT, Texts.literal("<"),
                b -> { productPage--; rebuildForm(); })).active = productPage > 0;
            addDrawableChild(Widgets.button(arrows + PRODUCT_PAGER_WIDTH + 2, y, PRODUCT_PAGER_WIDTH, FIELD_HEIGHT, Texts.literal(">"),
                b -> { productPage++; rebuildForm(); })).active = productPage + 1 < pages;
        }
    }

    private static int productCapacity(int items) {
        int available = WaypointEditLayout.FORM_WIDTH - WaypointEditLayout.MARKER_MODE_WIDTH - WaypointEditLayout.MARKER_GAP;
        int full = available / PRODUCT_CELL_WIDTH;
        return items <= full ? full : (available - 2 * PRODUCT_PAGER_WIDTH - 2) / PRODUCT_CELL_WIDTH;
    }

    private boolean inForm(ClickableWidget widget) {
        return detailsLayout == null || detailsLayout.contains(Widgets.y(widget), widget.getHeight());
    }

    private void rebuildForm() {
        captureDraft();
        setFocused(null);
        clearChildren();
        init();
    }

    private TextFieldWidget numericField(final int x, final int y, final int w, final String initial) {
        final TextFieldWidget field = new TextFieldWidget(this.textRenderer, x, y, w, FIELD_HEIGHT, Text.of(""));
        field.setMaxLength(32);
        //#if MC>=260100
        //$$ // 26.1 removed EditBox's text predicate. The responder plus a last-good value gives the
        //$$ // same "reject the keystroke" behaviour: setValue re-enters once with a valid string,
        //$$ // which takes the accepting branch and stops there.
        //$$ final String[] lastValid = {initial};
        //$$ field.setResponder(s -> {
        //$$     if (NUMERIC.matcher(s).matches()) {
        //$$         lastValid[0] = s;
        //$$     } else {
        //$$         field.setValue(lastValid[0]);
        //$$     }
        //$$ });
        //#else
        field.setTextPredicate(s -> NUMERIC.matcher(s).matches());
        //#endif
        field.setText(initial);
        return field;
    }

    private void addColorSwatch(
        final int x,
        final int y,
        final IntSupplier color,
        final Runnable onPress
    ) {
        //#if MC>=260400
        //$$ addRenderableWidget(new Button(
        //$$     x, y, SWATCH_SIZE, SWATCH_SIZE, Texts.literal(""),
        //$$     b -> onPress.run(), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void extractContents(final GuiGraphicsExtractor context) {
        //$$         if (useVanillaButtonStyle()) {
        //$$             extractDefaultSprite(context);
        //$$         }
        //$$         renderColorSwatch(GuiDraw.of(context), this, color.getAsInt());
        //$$     }
        //$$ });
        //#elseif MC>=260100
        //$$ addRenderableWidget(new Button(
        //$$     x, y, SWATCH_SIZE, SWATCH_SIZE, Texts.literal(""),
        //$$     b -> onPress.run(), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void extractContents(
        //$$         final GuiGraphicsExtractor context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (useVanillaButtonStyle()) {
        //$$             extractDefaultSprite(context);
        //$$         }
        //$$         renderColorSwatch(GuiDraw.of(context), this, color.getAsInt());
        //$$     }
        //$$ });
        //#elseif MC>=12111
        //$$ addDrawableChild(new ButtonWidget(
        //$$     x, y, SWATCH_SIZE, SWATCH_SIZE, Texts.literal(""),
        //$$     b -> onPress.run(), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void drawIcon(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (useVanillaButtonStyle()) {
        //$$             drawButton(context);
        //$$         }
        //$$         renderColorSwatch(GuiDraw.of(context), this, color.getAsInt());
        //$$     }
        //$$ });
        //#elseif MC>=12002
        //$$ addDrawableChild(new ButtonWidget(
        //$$     x, y, SWATCH_SIZE, SWATCH_SIZE, Text.of(""),
        //$$     b -> onPress.run(), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void renderWidget(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (useVanillaButtonStyle()) {
        //$$             super.renderWidget(context, mouseX, mouseY, delta);
        //$$         }
        //$$         renderColorSwatch(GuiDraw.of(context), this, color.getAsInt());
        //$$     }
        //$$ });
        //#elseif MC>=12000
        //$$ addDrawableChild(new ButtonWidget(
        //$$     x, y, SWATCH_SIZE, SWATCH_SIZE, Text.of(""),
        //$$     b -> onPress.run(), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void renderButton(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (useVanillaButtonStyle()) {
        //$$             super.renderButton(context, mouseX, mouseY, delta);
        //$$         }
        //$$         renderColorSwatch(GuiDraw.of(context), this, color.getAsInt());
        //$$     }
        //$$ });
        //#else
        addDrawableChild(new ButtonWidget(
            x, y, SWATCH_SIZE, SWATCH_SIZE, Text.of(""), b -> onPress.run()
        ) {
            @Override
            public void renderButton(
                final MatrixStack matrices,
                final int mouseX,
                final int mouseY,
                final float delta
            ) {
                if (useVanillaButtonStyle()) {
                    super.renderButton(matrices, mouseX, mouseY, delta);
                }
                renderColorSwatch(GuiDraw.of(matrices), this, color.getAsInt());
            }
        });
        //#endif
    }

    private void renderColorSwatch(final GuiDraw draw, final ButtonWidget button, final int color) {
        final MatrixStack matrices = draw.matrices();
        final int x = Widgets.x(button);
        final int y = Widgets.y(button);
        if (useVanillaButtonStyle()) {
            final int inset = 3;
            final int swatchSize = button.getWidth() - inset * 2;
            GuiShapes.fillRect(
                matrices, x + inset, y + inset, swatchSize, swatchSize,
                color | 0xFF000000
            );
            if (color == colorSelection.selected()) {
                GuiShapes.fillRect(
                    matrices, x + inset, y + inset, swatchSize, 1, 0xFFFFFFFF
                );
                GuiShapes.fillRect(
                    matrices, x + inset, y + inset + swatchSize - 1,
                    swatchSize, 1, 0xFFFFFFFF
                );
                GuiShapes.fillRect(
                    matrices, x + inset, y + inset, 1, swatchSize, 0xFFFFFFFF
                );
                GuiShapes.fillRect(
                    matrices, x + inset + swatchSize - 1, y + inset,
                    1, swatchSize, 0xFFFFFFFF
                );
            }
            return;
        }
        GuiShapes.fillRect(matrices, x, y, button.getWidth(), button.getHeight(), color | 0xFF000000);
        if (color == colorSelection.selected()) {
            GuiShapes.fillRect(matrices, x - 2, y - 2, button.getWidth() + 4, 2, 0xFFFFFFFF);
            GuiShapes.fillRect(matrices, x - 2, y + button.getHeight(), button.getWidth() + 4, 2, 0xFFFFFFFF);
            GuiShapes.fillRect(matrices, x - 2, y - 2, 2, button.getHeight() + 4, 0xFFFFFFFF);
            GuiShapes.fillRect(matrices, x + button.getWidth(), y - 2, 2, button.getHeight() + 4, 0xFFFFFFFF);
        }
    }

    private static boolean useVanillaButtonStyle() {
        final ConfluxMapClient app = ConfluxMapClient.get();
        return app != null && app.uiResourceTheme() != null
            && app.uiResourceTheme().useVanillaButtonStyle();
    }

    private List<String> localSetNames() {
        final List<String> names = new ArrayList<>();
        names.add(WaypointSet.DEFAULT_NAME);
        final WaypointStore store = boundLocalStore;
        if (store != null) {
            for (final WaypointSet set : store.sets()) {
                if (!names.contains(set.name())) {
                    names.add(set.name());
                }
            }
        }
        if (!initialGroup.isEmpty() && !names.contains(initialGroup)) {
            names.add(initialGroup);
        }
        return List.copyOf(names);
    }

    private void selectNextSet() {
        selectedSetIndex = (selectedSetIndex + 1) % setNames.size();
        if (setButton != null) {
            setButton.setMessage(selectedSetLabel());
        }
    }

    private Text selectedSetLabel() {
        final String name = selectedSetName();
        if (name.isEmpty()) {
            return Texts.translatable("confluxmap.screen.waypoint.set_default");
        }
        return Text.of(trimWithEllipsis(name, WaypointEditLayout.SET_SELECTOR_WIDTH - 8));
    }

    private void selectNextSharedGroup() {
        selectedGroupIndex = (selectedGroupIndex + 1) % sharedGroups.size();
        if (groupButton != null) {
            groupButton.setMessage(selectedGroupLabel());
        }
    }

    private Text selectedGroupLabel() {
        final GroupRef group = sharedGroups.get(selectedGroupIndex);
        return group.isUngrouped()
            ? Texts.translatable("confluxmap.screen.waypoints.group_ungrouped")
            : Text.of(group.displayName());
    }

    private int indexOfGroupKey(final String key) {
        for (int index = 0; index < sharedGroups.size(); index++) {
            if (sharedGroups.get(index).key().equals(key)) {
                return index;
            }
        }
        return -1;
    }

    private Text markerModeLabel() {
        return Texts.translatable(markerMode.translationKey());
    }

    private static Text iconButtonMessage() {
        return Texts.literal("");
    }

    private void selectNextMarkerMode() {
        markerMode = markerMode.next();
        markerModeButton.setMessage(markerModeLabel());
        updateMarkerControls(markerModeButton.active);
    }

    private void updateMarkerControls(final boolean markerStyleSupported) {
        final boolean textMode = markerMode == WaypointMarkerMode.TEXT;
        markerLabelField.active = markerStyleSupported;
        Widgets.setVisible(markerLabelField, textMode && inForm(markerLabelField));
        iconButton.active = markerStyleSupported;
        Widgets.setVisible(iconButton, !textMode && inForm(iconButton));
        clearIconButton.active = markerStyleSupported && !selectedIconItemId.isEmpty();
        Widgets.setVisible(clearIconButton, !textMode && inForm(clearIconButton));
    }

    private void openColorPicker() {
        openChild(() -> new WaypointColorPickerScreen(this, colorSelection.custom(), colorSelection::updateCustom));
    }

    private void openIconPicker() {
        openChild(() -> new WaypointIconPickerScreen(this, itemId -> selectedIconItemId = itemId));
    }

    private void openChild(final Supplier<Screen> child) {
        // Returning from a child reinitializes the edit form from its draft.
        captureDraft();
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), child.get());
    }

    private void updateCrossDimensionYVisibility() {
        if (crossDimensionYField != null) {
            // The field keeps its slot so the options row stays symmetric when the toggle is
            // off; it just stops being editable. active alone does not stop older
            // TextFieldWidget input handling - setEditable does (see SliderInput.setActive).
            crossDimensionYField.active = crossDimensionVisible;
            crossDimensionYField.setEditable(crossDimensionVisible);
        }
    }

    private void captureDraft() {
        if (nameField == null) {
            return;
        }
        draftName = nameField.getText();
        draftX = xField.getText();
        draftY = yField.getText();
        draftZ = zField.getText();
        draftGroup = selectedDraftGroup();
        draftMarkerLabel = markerLabelField.getText();
        if (crossDimensionYField != null) {
            draftCrossDimensionY = crossDimensionYField.getText();
        }
    }

    private void captureTravelDraft() {
        if (travelNameField == null) {
            return;
        }
        travelDraftName = Widgets.text(travelNameField);
        travelDraftX = Widgets.text(travelXField);
        travelDraftY = Widgets.text(travelYField);
        travelDraftZ = Widgets.text(travelZField);
    }

    private void captureActiveDraft() {
        if (isTravelTabActive()) {
            captureTravelDraft();
        } else {
            captureDraft();
        }
    }

    private boolean supportsPrivateAttachments() {
        return !explicitLocalStore && (createTarget == CreateTarget.LOCAL || editingId != null);
    }

    private boolean detailsSupported() {
        return ConfluxMapClient.get().waypointListMemory().options().details && supportsPrivateAttachments();
    }

    private boolean metadataAvailable() {
        final var library = ConfluxMapClient.get().waypointLibraryService();
        return supportsPrivateAttachments() && metadataWorld != null && metadataWorld.equals(library.world())
            && library.writable() && (createTarget != CreateTarget.LOCAL || boundLocalStore == localStoreSupplier.get());
    }

    private void openWebPhotoSelection() {
        openChild(() -> {
            var album = new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService.Key(
                metadataWorld, true, metadataId
            );
            return new WebMapImageScreen(this, album, List.of(),
                selected -> WebMapClient.upload(editingId, album, selected), true
            );
        });
    }

    private void openImages() {
        if (editingId == null || !metadataAvailable() || !ConfluxMapClient.get().waypointListMemory().options().images) return;
        openChild(() -> new WaypointImagesScreen(this,
            new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService.Key(
                metadataWorld, createTarget == CreateTarget.PUBLIC, metadataId), this::metadataAvailable));
    }

    private void openDetails() {
        if (!detailsSupported() || !metadataAvailable()) return;
        openChild(() -> new WaypointDetailsEditorScreen(
            this, metadataDraft, this::metadataAvailable, next -> {
                metadataDraft = next;
                metadataDirty = true;
            }
        ).withImages(editingId == null ? null : new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService.Key(
            metadataWorld, createTarget == CreateTarget.PUBLIC, metadataId)));
    }

    private void openProductPicker() {
        if (!detailsSupported() || !metadataAvailable()) return;
        openChild(() -> WaypointIconPickerScreen.forResources(this, item -> {
            if (!metadataAvailable()) return;
            var items = new LinkedHashSet<>(metadataDraft.resourceItems());
            if (items.add(item)) setProducts(items, metadataDraft.resourceAmounts());
            productsExpanded = true;
            productPage = new ArrayList<>(items).indexOf(item) / productCapacity(items.size());
        }));
    }

    private void openProductAmount(String item) {
        if (!detailsSupported() || !metadataAvailable() || !metadataDraft.resourceItems().contains(item)) return;
        openChild(() -> new WaypointProductAmountScreen(this, item,
            metadataDraft.resourceAmounts().get(item), amount -> {
                if (!metadataAvailable() || !metadataDraft.resourceItems().contains(item)) return;
                var amounts = new LinkedHashMap<>(metadataDraft.resourceAmounts());
                if (amount == null) amounts.remove(item);
                else amounts.put(item, amount);
                setProducts(metadataDraft.resourceItems(), amounts);
            }));
    }

    private void removeProduct(String item) {
        if (!detailsSupported() || !metadataAvailable()) return;
        var items = new LinkedHashSet<>(metadataDraft.resourceItems());
        if (!items.remove(item)) return;
        setProducts(items, metadataDraft.resourceAmounts());
        rebuildForm();
    }

    private void setProducts(java.util.Set<String> items, java.util.Map<String, Integer> amounts) {
        metadataDraft = new WaypointMetadata(metadataDraft.note(), metadataDraft.tags(), metadataDraft.starred(),
            metadataDraft.collections(), items, amounts);
        metadataDirty = true;
    }

    private void saveMetadataDraft() {
        if (!metadataDirty || !metadataAvailable()) {
            return;
        }
        final var library = ConfluxMapClient.get().waypointLibraryService();
        final boolean shared = createTarget == CreateTarget.PUBLIC;
        final WaypointMetadata current = library.library().get(metadataId, shared);
        library.library().put(metadataId, shared, new WaypointMetadata(metadataDraft.note(), metadataDraft.tags(),
            current.starred(), current.collections(), metadataDraft.resourceItems(), metadataDraft.resourceAmounts()));
        library.save();
    }

    @Override
    //#if MC>=12111
    //$$ public void resize(final int width, final int height) {
    //#else
    public void resize(final MinecraftClient client, final int width, final int height) {
    //#endif
        if (isTravelTabActive()) {
            if (travelNameField != null) {
                captureTravelDraft();
            }
        } else if (nameField != null) {
            captureDraft();
        }
        //#if MC>=12111
        //$$ super.resize(width, height);
        //#else
        super.resize(client, width, height);
        //#endif
    }

    private String selectedSetName() {
        if (createTarget != CreateTarget.LOCAL || setNames.isEmpty()) {
            return WaypointSet.DEFAULT_NAME;
        }
        return setNames.get(selectedSetIndex);
    }

    private String selectedGroupKey() {
        if (createTarget != CreateTarget.PUBLIC || sharedGroups.isEmpty()) {
            return GroupRef.UNGROUPED_KEY;
        }
        return sharedGroups.get(selectedGroupIndex).key();
    }

    private String selectedDraftGroup() {
        return createTarget == CreateTarget.PUBLIC ? selectedGroupKey() : selectedSetName();
    }

    private static String formatCoord(final double value) {
        if (!Double.isFinite(value)) {
            return "";
        }
        if (value == 0.0) {
            return "0";
        }
        final String plain = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
        return plain.length() <= 24 ? plain : Double.toString(value);
    }

    private WaypointListModel.Permission localWritePermission() {
        if (explicitLocalStore) {
            return LocalWaypointListModel.writePermission(boundLocalStore);
        }
        return editingRow == null
            ? localModel.canCreateWaypoint()
            : localModel.canEditWaypoint(editingRow);
    }

    private WaypointListModel.Permission publicWritePermission() {
        return editingRow == null
            ? sharedModel.canCreateWaypoint()
            : sharedModel.canEditWaypoint(editingRow);
    }

    private Waypoint buildWaypoint(
        final WaypointFormValidation.Values values,
        final String iconItemId,
        final String markerLabel,
        final String groupKey,
        final Double crossDimensionY
    ) {
        final Waypoint waypoint = new Waypoint(
            metadataId,
            values.name(), dimensionId, values.x(), values.y(), values.z(),
            colorSelection.selected(), groupKey,
            initialVisible, crossDimensionVisible, draftType(), createdAtEpochMs
        );
        waypoint.crossDimensionY = crossDimensionY;
        waypoint.iconItemId = iconItemId;
        waypoint.markerLabel = markerLabel;
        return waypoint;
    }

    private void onDone() {
        if (isTravelTabActive()) {
            commitTravelNode();
            return;
        }
        if (metadataDirty && !metadataAvailable()) {
            errorKey = "confluxmap.screen.waypoints.star_read_only";
            return;
        }
        if (createTarget == CreateTarget.LOCAL) {
            if (!localWritePermission().granted()) {
                return;
            }
        } else if (createTarget == CreateTarget.PUBLIC && !publicWritePermission().granted()) {
            return;
        }
        final var validationError = WaypointFormValidation.error(
            nameField.getText(), xField.getText(), yField.getText(), zField.getText()
        );
        if (validationError.isPresent()) {
            errorKey = validationError.get() == WaypointFormValidation.Error.NAME_REQUIRED
                ? "confluxmap.screen.waypoint.error.name_required"
                : "confluxmap.screen.waypoint.error.invalid_coordinates";
            return;
        }
        errorKey = null;
        if (crossDimensionYField != null
            && !WaypointFormValidation.optionalCoordinateValid(crossDimensionYField.getText())) {
            errorKey = "confluxmap.screen.waypoint.error.invalid_cross_dimension_y";
            return;
        }
        final WaypointFormValidation.Values values = WaypointFormValidation.values(
            nameField.getText(), xField.getText(), yField.getText(), zField.getText()
        );
        final Double crossDimensionY = crossDimensionVisible && crossDimensionYField != null
            ? WaypointFormValidation.optionalCoordinate(crossDimensionYField.getText())
            : null;
        final String iconItemId;
        final String markerLabel;
        try {
            iconItemId = WaypointMarkerStyle.iconItemId(markerMode.iconItemId(selectedIconItemId));
            markerLabel = WaypointMarkerStyle.markerLabel(markerMode.markerLabel(markerLabelField.getText()));
        } catch (final IllegalArgumentException e) {
            errorKey = "confluxmap.screen.waypoint.error.invalid_marker_label";
            return;
        }
        final String groupKey = selectedDraftGroup();
        if (editingId == null && createTarget == CreateTarget.PUBLIC) {
            // Creates for an outward audience still cross the share/publish confirm boundary;
            // the public draft carries the selected group into the publish action.
            final Waypoint preview = buildWaypoint(values, iconItemId, markerLabel, groupKey, crossDimensionY);
            final EditDraft publicDraft = new EditDraft(
                values.name(), dimensionId, values.x(), values.y(), values.z(),
                colorSelection.selected(), type, iconItemId, markerLabel,
                crossDimensionVisible, crossDimensionY, groupKey
            );
            MinecraftAccess.setScreen(
                MinecraftClient.getInstance(),
                new WaypointShareConfirmScreen(parent, preview, WaypointShareConfirmScreen.Target.PUBLIC, publicDraft)
            );
            return;
        }
        final EditDraft draft = new EditDraft(
            values.name(), dimensionId, values.x(), values.y(), values.z(),
            colorSelection.selected(), draftType(), iconItemId, markerLabel,
            crossDimensionVisible, crossDimensionY, groupKey
        );
        if (createTarget == CreateTarget.PUBLIC) {
            if (!sharedModel.updateWaypoint(editingRow, draft)) {
                final WaypointListModel.Permission permission = publicWritePermission();
                errorKey = permission.granted()
                    ? "confluxmap.screen.waypoint.public_unavailable"
                    : permission.reasonKey();
                return;
            }
            saveMetadataDraft();
            requestClose(parent);
            return;
        }
        if (explicitLocalStore) {
            // The bound store is an archived world's, outside the local model's session store.
            final WaypointStore store = boundLocalStore;
            if (store != null) {
                final Waypoint waypoint =
                    buildWaypoint(values, iconItemId, markerLabel, groupKey, crossDimensionY);
                if (editingId == null) {
                    store.add(waypoint);
                } else {
                    store.update(waypoint);
                }
            }
            requestClose(parent);
            return;
        }
        final boolean applied = editingId == null
            ? localModel.createWaypoint(metadataId, draft)
            : localModel.updateWaypoint(editingRow, draft);
        if (applied) {
            saveMetadataDraft();
        }
        if (!applied && !localWritePermission().granted()) {
            errorKey = localWritePermission().reasonKey();
            return;
        }
        // An applied=false with permission granted means the target vanished mid-edit;
        // closing mirrors the store's historical silent no-op update.
        requestClose(parent);
    }

    private void onCancel() {
        requestClose(parent);
    }

    @Override
    public void onClose() {
        requestClose(parent);
    }

    private Text deleteButtonMessage() {
        return Texts.translatable(
            deleteConfirmationPending
                ? "confluxmap.screen.waypoints.confirm"
                : "confluxmap.screen.waypoints.delete"
        );
    }

    private void onDelete() {
        if (!deleteConfirmationPending) {
            deleteConfirmationPending = true;
            deleteButton.setMessage(deleteButtonMessage());
            return;
        }
        if (createTarget == CreateTarget.PUBLIC) {
            if (!sharedModel.deleteWaypoint(editingRow)) {
                final WaypointListModel.Permission permission = sharedModel.canDeleteWaypoint(editingRow);
                errorKey = permission.granted()
                    ? "confluxmap.screen.waypoint.public_unavailable"
                    : permission.reasonKey();
                deleteConfirmationPending = false;
                deleteButton.setMessage(deleteButtonMessage());
                refreshDeleteButton();
                return;
            }
        } else if (explicitLocalStore) {
            final WaypointStore store = boundLocalStore;
            if (store == null || store != localStoreSupplier.get() || !store.persistenceWritable()) {
                refreshDeleteButton();
                return;
            }
            store.remove(editingId);
        } else {
            localModel.deleteWaypoint(editingRow);
        }
        requestClose(parent);
    }

    @Override
    public void tick() {
        super.tick();
        if (createTarget == CreateTarget.LOCAL
            && boundLocalStore != localStoreSupplier.get()) {
            requestClose(parent);
            return;
        }
        if (isTravelTabActive()) {
            tickTravelTab();
            return;
        }
        if (createTarget == CreateTarget.PUBLIC) {
            final SharedWaypointAvailability availability = sharedWaypoints.availability();
            if (!availability.visible()) {
                requestClose(parent);
                return;
            }
            updatePublicDoneButton();
        }
        refreshDeleteButton();
        refreshDoneButton();
        if (detailsButton != null) {
            detailsButton.active = metadataAvailable();
        }
    }

    private void refreshDeleteButton() {
        if (deleteButton == null) {
            return;
        }
        if (createTarget == CreateTarget.PUBLIC) {
            final WaypointListModel.Permission permission = sharedModel.canDeleteWaypoint(editingRow);
            deleteButton.active = permission.granted();
            setDisabledTooltip(deleteButton, permission.reasonKey());
            return;
        }
        deleteButton.active = localWritePermission().granted();
    }

    private void refreshDoneButton() {
        if (doneButton == null || nameField == null || xField == null || yField == null
            || zField == null || markerLabelField == null) {
            return;
        }
        final boolean localAvailable = createTarget != CreateTarget.LOCAL || localWritePermission().granted();
        final boolean publicAvailable = createTarget != CreateTarget.PUBLIC
            || publicWritePermission().granted();
        doneButton.active = localAvailable && publicAvailable
            && WaypointFormValidation.error(
                nameField.getText(), xField.getText(), yField.getText(), zField.getText()
            ).isEmpty()
            && (crossDimensionYField == null
                || WaypointFormValidation.optionalCoordinateValid(crossDimensionYField.getText()))
            && validMarkerLabel(markerMode.markerLabel(markerLabelField.getText()));
    }

    private static boolean validMarkerLabel(final String value) {
        try {
            WaypointMarkerStyle.markerLabel(value);
            return true;
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    private void updatePublicDoneButton() {
        final WaypointListModel.Permission permission = publicWritePermission();
        doneButton.active = permission.granted();
        setDisabledTooltip(doneButton, permission.reasonKey());
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float tickDelta) {
        if (isTravelTabActive()) {
            renderTravelContents(draw, mouseX, mouseY, tickDelta);
            return;
        }
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        if (!hasTravelTab() && (errorKey == null || rowLayout.titleY() != rowLayout.statusY())) {
            drawCenteredLabel(draw, getTitle().getString(), rowLayout.titleY());
        }
        if (imagePreviewButton != null) {
            imagePreview.show(new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService.Key(
                metadataWorld, createTarget == CreateTarget.PUBLIC, metadataId));
            Widgets.setVisible(imagePreviewButton, inForm(imagePreviewButton) && imagePreview.ready());
        }
        drawFormLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.name").getString(),
            WaypointEditLayout.labelY(rowLayout.nameFieldY())
        );
        drawFormLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.coords").getString(),
            WaypointEditLayout.labelY(rowLayout.coordsY())
        );
        if (createTarget == CreateTarget.LOCAL) {
            drawFormLabel(
                draw,
                Texts.translatable("confluxmap.screen.waypoint.set").getString(),
                WaypointEditLayout.labelY(rowLayout.groupY())
            );
        } else if (createTarget == CreateTarget.PUBLIC) {
            drawFormLabel(
                draw,
                Texts.translatable("confluxmap.screen.waypoint.group").getString(),
                WaypointEditLayout.labelY(rowLayout.groupY())
            );
        }
        drawFormLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.color").getString(),
            WaypointEditLayout.labelY(rowLayout.swatchesY())
        );
        drawFormLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.marker_style").getString(),
            WaypointEditLayout.labelY(rowLayout.markerY())
        );
    }

    private void renderTravelContents(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta
    ) {
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        drawCenteredLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.name").getString(),
            WaypointEditLayout.labelY(travelRowLayout.nameY())
        );
        drawCenteredLabel(
            draw,
            Texts.translatable("confluxmap.screen.waypoint.coords").getString(),
            WaypointEditLayout.labelY(travelRowLayout.coordsY())
        );
        drawCenteredLabel(
            draw,
            Texts.translatable("confluxmap.travel.type").getString(),
            WaypointEditLayout.labelY(travelRowLayout.typeY())
        );
        drawCenteredLabel(
            draw,
            Texts.translatable("confluxmap.travel.dimension").getString(),
            WaypointEditLayout.labelY(travelRowLayout.dimensionY())
        );
        drawCenteredLabel(
            draw,
            Texts.translatable("confluxmap.travel.link").getString(),
            WaypointEditLayout.labelY(travelRowLayout.pairingY())
        );
    }

    @Override
    protected void renderAfterWidgets(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta
    ) {
        if (isTravelTabActive()) {
            final String statusKey = travelErrorKey != null ? travelErrorKey
                : (travelWriteFailed ? "confluxmap.travel.write_failed" : null);
            if (statusKey != null) {
                drawCenteredLabel(
                    draw, Texts.translatable(statusKey).getString(),
                    travelRowLayout.statusY(), 0xFFFF6666
                );
            }
            return;
        }
        // Drawn after the widgets so the error is always readable: at the 240px
        // GUI floor the form leaves no room for the reserved slot and the line
        // crowds the footer edge instead of hiding behind the last row, which
        // is where the old pre-widget draw left it.
        if (errorKey != null) {
            drawCenteredLabel(draw, Texts.translatable(errorKey).getString(), rowLayout.statusY());
        }
        drawSelectedItemIcon(draw);
        if (imagePreviewButton != null && Widgets.isVisible(imagePreviewButton)) {
            imagePreview.draw(draw, Widgets.x(imagePreviewButton) + 2, Widgets.y(imagePreviewButton) + 2, 32, FIELD_HEIGHT - 4);
        }
        drawFormScrollbar(draw);
        drawProducts(draw, mouseX, mouseY);
    }

    private void drawFormLabel(GuiDraw draw, String text, int y) {
        if (detailsLayout == null || detailsLayout.contains(y, WaypointEditLayout.LABEL_HEIGHT)) {
            drawCenteredLabel(draw, text, y);
        }
    }

    private void drawFormScrollbar(GuiDraw draw) {
        if (detailsLayout == null || detailsLayout.maxScroll() == 0) return;
        int w = 3;
        int x = width / 2 + WaypointEditLayout.FORM_WIDTH / 2 + 4;
        int top = detailsLayout.top(), bottom = detailsLayout.bottom(), track = bottom - top;
        if (track <= 0 || x + w > width) return;
        int thumb = Math.max(8, track * track / (track + detailsLayout.maxScroll()));
        int y = top + (track - thumb) * formScroll / detailsLayout.maxScroll();
        draw.fill(x, top, x + w, bottom, 0x88404040);
        draw.fill(x, y, x + w, y + thumb, 0xFFAAAAAA);
    }

    private void drawProducts(GuiDraw draw, int mx, int my) {
        for (ProductSlot slot : productSlots) {
            Cell cell = slot.cell();
            ItemStack stack = WaypointMarkerRenderer.itemIcon(slot.item());
            if (stack.isEmpty()) {
                draw.drawTextWithShadow(this.textRenderer, "?", cell.x() + 9, cell.y() + 6, 0xFFFFFFFF);
            } else {
                draw.drawItemIcon(MinecraftClient.getInstance(), stack, cell.x() + cell.width() / 2f, cell.y() + 9, 14);
            }
            Integer amount = metadataDraft.resourceAmounts().get(slot.item());
            if (amount != null) {
                String count = WaypointDetailsText.compactAmount(amount);
                int textWidth = this.textRenderer.getWidth(count);
                float scale = Math.min(1f, (cell.width() - 2f) / textWidth);
                draw.pushTransform();
                draw.translate(cell.x() + cell.width() - 1 - textWidth * scale,
                    cell.y() + FIELD_HEIGHT - 1 - this.textRenderer.fontHeight * scale);
                draw.scale(scale, scale);
                draw.drawTextWithShadow(this.textRenderer, count, 0, 0, 0xFFFFFFFF);
                draw.popTransform();
            }
        }

        if (!metadataAvailable() || isClosing()) {
            hoveredProduct = null;
            productPanel = null;
            return;
        }
        long now = System.nanoTime();
        if (productPanel != null && productPanel.contains(mx, my)) {
            productHoverUntil = now + 250_000_000L;
        } else if (hoveredProduct != null && hoveredProduct.cell().contains(mx, my)
            || productPanel == null || now > productHoverUntil
            || !productPanel.onApproach(hoveredProduct.cell(), productHoverX, productHoverY, mx, my)) {
            hoveredProduct = productSlots.stream().filter(slot -> slot.cell().contains(mx, my)).findFirst().orElse(null);
            if (hoveredProduct != null) {
                productHoverX = mx;
                productHoverY = my;
                productHoverUntil = now + 250_000_000L;
            }
        }
        productPanel = hoveredProduct == null ? null : CompactWaypointPanelLayout.place(
            hoveredProduct.cell(), width, height - (WaypointEditLayout.FOOTER_MARGIN - 28), PRODUCT_PANEL_HEIGHT);
        if (productPanel == null) return;

        int x = productPanel.x(), y = productPanel.y(), w = productPanel.width();
        String item = hoveredProduct.item();
        draw.fill(x, y, x + w, y + productPanel.height(), 0xF0202020);
        draw.drawTextWithShadow(this.textRenderer, this.textRenderer.trimToWidth(WaypointDetailsText.itemName(item), w - 8),
            x + 4, y + 4, 0xFFFFFFFF);
        Integer amount = metadataDraft.resourceAmounts().get(item);
        Text quantity = amount == null ? Texts.translatable("confluxmap.waypoint_details.amount_unset")
            : Texts.translatable("confluxmap.waypoint_details.amount_value", amount);
        draw.drawTextWithShadow(this.textRenderer, this.textRenderer.trimToWidth(quantity.getString(), w - 8),
            x + 4, y + 15, 0xFFDDDDDD);
        drawProductAction(draw, true, mx, my);
        drawProductAction(draw, false, mx, my);
    }

    private void drawProductAction(GuiDraw draw, boolean editAmount, int mx, int my) {
        Cell bounds = productAction(editAmount);
        Text label = Texts.translatable(editAmount ? "confluxmap.waypoint_details.set_amount"
            : "confluxmap.screen.waypoints.delete");
        new ConfluxTextButton(bounds.x(), bounds.y(), bounds.width(), bounds.height(), label, ignored -> {})
            .drawStandalone(draw, bounds.contains(mx, my));
    }

    private Cell productAction(boolean editAmount) {
        int buttonWidth = (productPanel.width() - 12) / 2;
        int x = productPanel.x() + (editAmount ? 4 : buttonWidth + 8);
        return new Cell(0, x, productPanel.y() + 27, buttonWidth, FIELD_HEIGHT);
    }

    private boolean clickProductPanel(double x, double y, int button) {
        if (productPanel == null || !productPanel.contains(x, y)) return false;
        if (!isClosing() && button == MouseButtons.LEFT && hoveredProduct != null) {
            String item = hoveredProduct.item();
            if (productAction(true).contains(x, y)) openProductAmount(item);
            else if (productAction(false).contains(x, y)) removeProduct(item);
        }
        return true;
    }

    @Override
    //#if MC>=12109
    //$$ public boolean mouseClicked(Click click, boolean doubleClick) {
    //$$     return clickProductPanel(click.x(), click.y(), click.button()) || super.mouseClicked(click, doubleClick);
    //#else
    public boolean mouseClicked(double x, double y, int button) {
        return clickProductPanel(x, y, button) || super.mouseClicked(x, y, button);
    //#endif
    }

    @Override
    //#if MC>=12002
    //$$ public boolean mouseScrolled(double mx, double my, double horizontal, double amount) {
    //#else
    public boolean mouseScrolled(double mx, double my, double amount) {
    //#endif
        if (!isClosing() && amount != 0 && detailsLayout != null && detailsLayout.maxScroll() > 0
            && mx >= width / 2.0 - WaypointEditLayout.FORM_WIDTH / 2.0
            && mx <= width / 2.0 + WaypointEditLayout.FORM_WIDTH / 2.0 + 8
            && my >= detailsLayout.top() && my < detailsLayout.bottom()) {
            int next = Math.max(0, Math.min(detailsLayout.maxScroll(), formScroll - (amount > 0 ? 23 : -23)));
            if (next != formScroll) {
                formScroll = next;
                rebuildForm();
            }
            return true;
        }
        //#if MC>=12002
        //$$ return super.mouseScrolled(mx, my, horizontal, amount);
        //#else
        return super.mouseScrolled(mx, my, amount);
        //#endif
    }

    @Override public void removed() {
        imagePreview.close();
        super.removed();
    }

    private void drawSelectedItemIcon(final GuiDraw draw) {
        if (iconButton == null || !Widgets.isVisible(iconButton)) {
            return;
        }
        final ItemStack stack = WaypointMarkerRenderer.itemIcon(selectedIconItemId);
        if (stack.isEmpty()) {
            return;
        }
        draw.drawItemIcon(
            MinecraftClient.getInstance(),
            stack,
            Widgets.x(iconButton) + iconButton.getWidth() / 2f,
            Widgets.y(iconButton) + iconButton.getHeight() / 2f,
            16
        );
    }

    private void drawCenteredLabel(final GuiDraw draw, final String text, final int y) {
        drawCenteredLabel(draw, text, y, 0xFFFFFFFF);
    }

    private void drawCenteredLabel(final GuiDraw draw, final String text, final int y, final int color) {
        final int textWidth = this.textRenderer.getWidth(text);
        draw.drawTextWithShadow(this.textRenderer, text, width / 2f - textWidth / 2f, y, color);
    }

    private Text crossDimensionLabel() {
        return Texts.translatable(
            "confluxmap.screen.waypoint.cross_dimension",
            Texts.translatable(
                crossDimensionVisible ? "confluxmap.value.on" : "confluxmap.value.off"
            ).getString()
        );
    }

    private Text temporaryLabel() {
        return Texts.translatable(
            "confluxmap.screen.waypoint.temporary",
            Texts.translatable(temporary ? "confluxmap.value.on" : "confluxmap.value.off").getString()
        );
    }

    private Waypoint.Type draftType() {
        return resolveDraftType(type, temporary);
    }

    /** The draft's type: TEMPORARY while the toggle is on, else the base type;
     *  a temporary base falls back to NORMAL so the toggle can convert back. */
    static Waypoint.Type resolveDraftType(final Waypoint.Type baseType, final boolean temporary) {
        if (temporary) {
            return Waypoint.Type.TEMPORARY;
        }
        return baseType == Waypoint.Type.TEMPORARY ? Waypoint.Type.NORMAL : baseType;
    }
}
