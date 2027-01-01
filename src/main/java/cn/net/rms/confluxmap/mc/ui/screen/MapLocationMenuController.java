package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.api.ConfluxMapEvents;
import cn.net.rms.confluxmap.core.api.ConfluxMapApiImpl;
import cn.net.rms.confluxmap.core.annotation.AnnotationTool;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueProjection;
import cn.net.rms.confluxmap.core.predict.StructureIndex;
import cn.net.rms.confluxmap.core.radar.ServerPlayerRadarState;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import cn.net.rms.confluxmap.core.waypoint.list.LocalWaypointListModel;
import cn.net.rms.confluxmap.mc.teleport.TeleportCommandAccess;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.anim.PopupReveal;
import cn.net.rms.confluxmap.mc.ui.anim.PopupRevealFrame;
import cn.net.rms.confluxmap.mc.ui.anim.UiMotion;
import cn.net.rms.confluxmap.mc.ui.world.WaypointHighlightState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
//#if MC>=12000
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
//#if MC>=12109
//$$ import net.minecraft.client.gui.Click;
//$$ import net.minecraft.client.input.KeyInput;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.*;

/**
 * The right-click location menu: target capture, button specs, action dispatch
 * (waypoint edit/share/delete, highlight, teleport), and its panel/hotkey drawing.
 */
final class MapLocationMenuController {
    private static final int TEMPORARY_LOCATION_COLOR = 0xFF3498DB;

    private final FullscreenMapScreen screen;
    MapLocationMenuController(final FullscreenMapScreen screen) {
        this.screen = screen;
    }

    private FullscreenMapLocationMenu.Bounds locationMenuBounds;
    private FullscreenMapLocationMenu.Target locationMenuTarget;
    private WaypointRenderEntry locationMenuWaypoint;
    private UUID locationMenuPlayerId;
    private StructureIndex.Marker locationMenuStructure;
    private List<FullscreenMapLocationMenu.ButtonSpec> locationMenuSpecs = List.of();
    private FullscreenMapLocationMenu.Action pendingLocationAction;
    private final DeleteConfirmationGuard deleteConfirm = new DeleteConfirmationGuard();
    /** Reveal of the menu panel; lives here so widget-list rebuilds cannot drop it. */
    private final PopupReveal reveal = new PopupReveal();
    /** Panel geometry kept across a dismiss so the close fade keeps drawing it. */
    private FullscreenMapLocationMenu.Bounds fadingMenuBounds;
    /** The menu's current buttons, so the reveal frame fades them with the panel. */
    private final List<ButtonWidget> menuButtons = new ArrayList<>();
    private ButtonWidget setWaypointLocationButton;
    private ButtonWidget shareLocationButton;
    private ButtonWidget teleportLocationButton;
    private String teleportLocationUnavailableKey;
    private final Map<ButtonWidget, String> locationActionTooltips = new LinkedHashMap<>();

    boolean ownsTooltipWidget(final ClickableWidget widget) {
        return locationActionTooltips.containsKey(widget);
    }

    boolean hoverContains(final double mouseX, final double mouseY) {
        return locationMenuBounds != null && locationMenuBounds.contains(mouseX, mouseY);
    }

    boolean hotkeyPressed(final int keyCode) {
        if (locationMenuBounds == null) {
            return false;
        }
        final FullscreenMapLocationMenu.Action action =
            FullscreenMapLocationMenu.actionForHotkey(locationMenuSpecs, keyCode);
        if (action == null) {
            return false;
        }
        pendingLocationAction = action;
        performPendingLocationAction(keyCode);
        return true;
    }

    void hotkeyReleased(final int keyCode) {
        deleteConfirm.onKeyReleased(keyCode);
    }

    void onFocusLost() {
        if (deleteConfirm.isPending()) {
            deleteConfirm.reset();
            if (isOpen()) {
                screen.rebuildWaypointControls();
            }
        }
    }

    boolean isOpen() {
        return locationMenuBounds != null;
    }

    void reset() {
        locationMenuBounds = null;
        locationMenuTarget = null;
        locationMenuWaypoint = null;
        locationMenuPlayerId = null;
        locationMenuStructure = null;
        pendingLocationAction = null;
        deleteConfirm.reset();
        // A reset invalidates the panel's whole context, so it snaps instead of fading.
        reveal.finishNow();
        fadingMenuBounds = null;
    }

    void clearButtons() {
        setWaypointLocationButton = null;
        shareLocationButton = null;
        teleportLocationButton = null;
        teleportLocationUnavailableKey = null;
        menuButtons.clear();
        locationActionTooltips.clear();
    }

    boolean refreshGroundTarget() {
        if (locationMenuTarget == null || locationMenuTarget.groundKnown()) {
            return false;
        }
        final ColumnStore.SurfaceLookup ground = screen.groundAt(
            locationMenuTarget.blockX(), locationMenuTarget.blockZ()
        );
        if (!ground.known()) {
            return false;
        }
        locationMenuTarget = FullscreenMapLocationMenu.targetAt(
            locationMenuTarget.blockX(), ground, locationMenuTarget.blockZ()
        );
        return true;
    }

    void drawHotkeyHints(final GuiDraw draw) {
        if (locationMenuBounds != null) {
            FullscreenMapLocationMenu.drawHotkeyHints(
                draw, screen.font(), locationMenuBounds, locationMenuSpecs
            );
        }
    }

    Text teleportUnavailableTooltip() {
        if (teleportLocationButton == null
            || !Widgets.isHoveredOrFocused(teleportLocationButton)
            || teleportLocationButton.active) {
            return null;
        }
        return Texts.translatable(
            teleportLocationUnavailableKey == null
                ? "confluxmap.map.location_menu.teleport_unavailable"
                : teleportLocationUnavailableKey
        );
    }

        void addLocationMenuButtons() {
        final List<FullscreenMapLocationMenu.ButtonSpec> specs = locationMenuButtonSpecs(
            locationMenuTarget, locationMenuWaypoint, locationMenuPlayerId,
            deleteConfirm.isPending(), locationMenuStructure
        );
        locationMenuSpecs = specs;
        for (int index = 0; index < specs.size(); index++) {
            final FullscreenMapLocationMenu.ButtonSpec spec = specs.get(index);
            final ButtonWidget button = screen.addWidget(Widgets.button(
                locationMenuBounds.buttonX(),
                locationMenuBounds.buttonY(index),
                locationMenuBounds.buttonWidth(),
                FullscreenMapLocationMenu.BUTTON_HEIGHT,
                Texts.translatable(spec.labelKey()),
                ignored -> pendingLocationAction = spec.action()
            ));
            locationActionTooltips.put(button, spec.tooltipKey());
            menuButtons.add(button);
            button.active = spec.active();
            switch (spec.action()) {
                case SET_WAYPOINT -> setWaypointLocationButton = button;
                case SHARE_LOCATION -> shareLocationButton = button;
                case TELEPORT -> teleportLocationButton = button;
                case EDIT_WAYPOINT, DELETE_WAYPOINT, SHARE_WAYPOINT, HIGHLIGHT, HIGHLIGHT_WAYPOINT,
                     CLEAR_HIGHLIGHT, HIGHLIGHT_PLAYER, CLEAR_PLAYER_HIGHLIGHT, LOOT, ADD_NODE, NAVIGATE, CANCEL_NAVIGATION -> {
                }
            }
        }
    }

    /**
     * Resolves the location menu's buttons for one captured target. Shared with the embedded
     * split-map menu so both host the same actions, enablement, and tooltips.
     */
    List<FullscreenMapLocationMenu.ButtonSpec> locationMenuButtonSpecs(
        final FullscreenMapLocationMenu.Target target,
        final WaypointRenderEntry waypoint,
        final UUID playerId,
        final boolean deletePending,
        final StructureIndex.Marker structure
    ) {
        final MinecraftClient client = MinecraftClient.getInstance();
        final boolean playerPresent = client.player != null;
        final TeleportCommandAccess.Result teleportAccess = evaluateTeleportAccess(target);
        final boolean teleportCommandAvailable = teleportAccess.available();
        teleportLocationUnavailableKey = teleportAccess.reasonKey();
        final boolean existingWaypoint = FullscreenMapLocationMenu.isSavedWaypoint(
            playerId == null ? waypoint : null
        );
        final boolean waypointEditable = existingWaypoint && waypointEditable(waypoint);
        final String waypointDeleteUnavailableKey = existingWaypoint
            ? waypointDeleteUnavailableKey(waypoint) : null;
        final boolean waypointDeletable = existingWaypoint && waypointDeleteUnavailableKey == null;
        final List<FullscreenMapLocationMenu.Action> actions = menuActions(
            waypoint, playerId, structure, locationMenuTargetHighlighted(waypoint, target, playerId)
        );
        final List<FullscreenMapLocationMenu.ButtonSpec> specs = new ArrayList<>(actions.size());
        for (final FullscreenMapLocationMenu.Action action : actions) {
            boolean active = FullscreenMapLocationMenu.actionEnabled(
                action, playerPresent, teleportCommandAvailable,
                waypointEditable, waypointDeletable
            );
            String tooltipKey = actionTooltipKey(action);
            if (action == FullscreenMapLocationMenu.Action.DELETE_WAYPOINT
                && !active && waypointDeleteUnavailableKey != null) {
                tooltipKey = waypointDeleteUnavailableKey;
            }
            if (!screen.viewingLiveWorld()
                && (action == FullscreenMapLocationMenu.Action.SHARE_LOCATION
                    || action == FullscreenMapLocationMenu.Action.SHARE_WAYPOINT)) {
                active = false;
            }
            if (action == FullscreenMapLocationMenu.Action.HIGHLIGHT
                || action == FullscreenMapLocationMenu.Action.HIGHLIGHT_WAYPOINT
                || action == FullscreenMapLocationMenu.Action.HIGHLIGHT_PLAYER) {
                active = (playerId != null
                    ? screen.viewingLiveWorld() : screen.viewingLiveSession())
                    && (waypoint != null || target != null);
            } else if (action == FullscreenMapLocationMenu.Action.CLEAR_HIGHLIGHT) {
                active = screen.waypointHighlightState.active();
            } else if (action == FullscreenMapLocationMenu.Action.CLEAR_PLAYER_HIGHLIGHT) {
                active = playerId != null && screen.serverPlayerRadar.isHighlighted(playerId);
            } else if (action == FullscreenMapLocationMenu.Action.LOOT) {
                // Loot rolls the viewed session's marker state, so browse views grey it out.
                active = screen.viewingLiveSession();
            }
            specs.add(new FullscreenMapLocationMenu.ButtonSpec(
                action,
                action == FullscreenMapLocationMenu.Action.DELETE_WAYPOINT && deletePending
                    ? "confluxmap.screen.waypoints.confirm"
                    : action.translationKey(),
                tooltipKey,
                active
            ));
        }
        return specs;
    }

    private List<FullscreenMapLocationMenu.Action> menuActions(
        final WaypointRenderEntry waypoint, final UUID playerId,
        final StructureIndex.Marker structure, final boolean highlighted
    ) {
        final boolean existingWaypoint = playerId == null && FullscreenMapLocationMenu.isSavedWaypoint(waypoint);
        final List<FullscreenMapLocationMenu.Action> actions = new ArrayList<>(
            FullscreenMapLocationMenu.actions(
                existingWaypoint,
                highlighted,
                playerId != null,
                FullscreenMapLocationMenu.lootEntryShown(
                    structure, screen.structureMarkers::lootSupported
                )
            )
        );
        // A seed-sibling waypoint belongs to another world namespace: teleport and highlight
        // still make sense (same seed, same terrain), but editing, deleting, and publishing
        // must go through its owning session.
        if (existingWaypoint && waypoint.sibling()) {
            actions.removeIf(action -> action == FullscreenMapLocationMenu.Action.EDIT_WAYPOINT
                || action == FullscreenMapLocationMenu.Action.DELETE_WAYPOINT
                || action == FullscreenMapLocationMenu.Action.SHARE_WAYPOINT);
        }
        final var app = ConfluxMapClient.get();
        if (playerId == null && screen.viewingLiveWorld() && app.companionSession().waypointsAllowed()
            && TravelNode.supported(screen.viewSession().dimension())) {
            if (!existingWaypoint && app.navigation().store().writable()) {
                actions.add(FullscreenMapLocationMenu.Action.ADD_NODE);
            } else if (existingWaypoint && !waypoint.sibling() && TravelNode.supported(waypoint.dimensionId())
                && TravelNode.supported(screen.gameBridge.session().dimension())) {
                actions.add(app.navigation().navigatingTo(waypoint)
                    ? FullscreenMapLocationMenu.Action.CANCEL_NAVIGATION : FullscreenMapLocationMenu.Action.NAVIGATE);
            }
        }
        if (app.navigation().isActive() && !actions.contains(FullscreenMapLocationMenu.Action.CANCEL_NAVIGATION)) {
            actions.add(FullscreenMapLocationMenu.Action.CANCEL_NAVIGATION);
        }
        return actions;
    }

    // The generic teleport target uses the roof surface even while viewing a lower floor.
    private int travelNodeY(final FullscreenMapLocationMenu.Target target, final int playerY) {
        final MapLayer layer = screen.viewLayer();
        final int candidateY;
        if (layer.type().isNetherFloor()) {
            final var world = screen.viewMapWorlds().current();
            final int fallback = layer.type() == MapLayer.Type.NETHER_SLICE ? layer.param() : playerY;
            final int y = world == null ? fallback : world.store(layer)
                .surfaceAt(target.blockX(), target.blockZ()).surfaceY().orElse(fallback - 1) + 1;
            candidateY = Math.min(RoutePlanner.ROOF_Y - 1, y);
        } else {
            final int y = target.placementY(playerY);
            candidateY = layer.equals(MapLayer.NETHER_CEILING) ? Math.max(RoutePlanner.ROOF_Y, y) : y;
        }
        if (screen.viewingLiveSession()) {
            final Integer portalY = cn.net.rms.confluxmap.mc.navigation.PortalContact.findPortalBaseY(
                MinecraftClient.getInstance().world, target.blockX(), candidateY, target.blockZ()
            );
            if (portalY != null) {
                return portalY;
            }
        }
        return candidateY;
    }

    private boolean locationMenuTargetHighlighted(
        final WaypointRenderEntry waypoint,
        final FullscreenMapLocationMenu.Target target,
        final UUID playerId
    ) {
        if (!screen.viewingLiveWorld()) {
            return false;
        }
        if (playerId != null) {
            return screen.serverPlayerRadar.isHighlighted(playerId);
        }
        if (waypoint != null) {
            return screen.waypointHighlightState.matchesEntry(waypoint, screen.viewSession().dimension());
        }
        return target != null && screen.waypointHighlightState.matches(
            target.blockX() + 0.5,
            target.blockZ() + 0.5,
            screen.viewSession().dimension()
        );
    }
    void openLocationMenu(final double mouseX, final double mouseY) {
        screen.annotations.closeColorMenu();
        final boolean closingDrawing = screen.toolPanel.isOpen(FullscreenMapToolPanel.Group.DRAWING);
        screen.toolPanel.close();
        if (closingDrawing) {
            screen.annotations.selectAnnotationTool(AnnotationTool.SELECT);
        }
        final FullscreenMapLocationMenu.Capture capture = captureLocationMenu(
            mouseX, mouseY, screen.width / 2.0, screen.height / 2.0,
            screen.width - MARGIN - CONTROL_SIZE - CONTROL_GAP, screen.height,
            screen.isObliqueMode()
        );
        locationMenuBounds = capture.bounds();
        locationMenuTarget = capture.target();
        locationMenuWaypoint = capture.waypoint();
        locationMenuPlayerId = capture.playerId();
        locationMenuStructure = capture.structure();
        pendingLocationAction = null;
        deleteConfirm.reset();
        reveal.setOpen(true);
        screen.mapPointerPress = false;
        screen.rebuildWaypointControls();
    }
    FullscreenMapLocationMenu.Capture captureLocationMenu(
        final double mouseX,
        final double mouseY,
        final double mapCenterX,
        final double mapCenterY,
        final int viewportWidth,
        final int viewportHeight,
        final boolean oblique
    ) {
        final ServerPlayerRadarState.PlayerView playerTarget = screen.hoveredRadarPlayer;
        final ObliqueProjection.PickHit obliqueHit = oblique && playerTarget == null
            ? screen.cursorPickHit((int) Math.floor(mouseX), (int) Math.floor(mouseY))
            : null;
        final double worldX;
        final double worldZ;
        if (playerTarget != null) {
            worldX = playerTarget.x();
            worldZ = playerTarget.z();
        } else if (obliqueHit != null) {
            worldX = obliqueHit.blockX() + 0.5;
            worldZ = obliqueHit.blockZ() + 0.5;
        } else if (oblique) {
            final MapProjection.WorldPoint wp =
                screen.projection().screenToWorldAtReferenceY(mouseX, mouseY);
            worldX = wp.x();
            worldZ = wp.z();
        } else {
            worldX = screen.centerX() + (mouseX - mapCenterX) * screen.scale();
            worldZ = screen.centerZ() + (mouseY - mapCenterY) * screen.scale();
        }
        final StructureIndex.Marker structure = playerTarget == null
            ? screen.hoveredStructure : null;
        final FullscreenMapLocationMenu.Point point = FullscreenMapLocationMenu.pointAt(
            worldX, worldZ, structure
        );
        final int blockX = point.blockX();
        final int blockZ = point.blockZ();
        final WaypointRenderEntry waypoint = playerTarget == null ? screen.hoveredWaypoint : null;
        final FullscreenMapLocationMenu.Bounds bounds = FullscreenMapLocationMenu.place(
            (int) Math.floor(mouseX), (int) Math.floor(mouseY), viewportWidth, viewportHeight,
            menuActions(waypoint, playerTarget == null ? null : playerTarget.playerId(), structure, false).size()
        );
        final ColumnStore.SurfaceLookup surfaceLookup;
        if (playerTarget != null) {
            surfaceLookup = new ColumnStore.SurfaceLookup(
                true, OptionalInt.of((int) Math.floor(playerTarget.y()) - 1)
            );
        } else if (obliqueHit != null && structure == null) {
            surfaceLookup = new ColumnStore.SurfaceLookup(
                true, OptionalInt.of(obliqueHit.blockY())
            );
        } else {
            surfaceLookup = screen.groundAt(blockX, blockZ);
        }
        final FullscreenMapLocationMenu.Target target = FullscreenMapLocationMenu.targetAt(
            blockX,
            surfaceLookup,
            blockZ
        );
        return new FullscreenMapLocationMenu.Capture(
            bounds, target, waypoint,
            playerTarget == null ? null : playerTarget.playerId(),
            structure
        );
    }
    void performPendingLocationAction() {
        performPendingLocationAction(null);
    }

    private void performPendingLocationAction(final Integer triggerKeyCode) {
        final FullscreenMapLocationMenu.Action action = pendingLocationAction;
        final FullscreenMapLocationMenu.Target target = locationMenuTarget;
        final WaypointRenderEntry waypoint = locationMenuWaypoint;
        final UUID playerId = locationMenuPlayerId;
        final StructureIndex.Marker structure = locationMenuStructure;
        if (action == null || target == null) {
            return;
        }
        if (action == FullscreenMapLocationMenu.Action.DELETE_WAYPOINT) {
            final boolean wasPending = deleteConfirm.isPending();
            if (!deleteConfirm.tryConfirm(triggerKeyCode)) {
                pendingLocationAction = null;
                if (!wasPending) {
                    screen.rebuildWaypointControls();
                }
                return;
            }
        }
        dismissLocationMenu();
        runLocationAction(action, target, waypoint, playerId, structure, screen);
    }
    /**
     * Runs one captured location-menu action. Embedded split-map hosts pass themselves as
     * {@code returnTo} so the edit/share screens they open come back to them.
     */
    void runLocationAction(
        final FullscreenMapLocationMenu.Action action,
        final FullscreenMapLocationMenu.Target target,
        final WaypointRenderEntry waypoint,
        final UUID playerId,
        final StructureIndex.Marker structure,
        final Screen returnTo
    ) {
        switch (action) {
            case HIGHLIGHT, HIGHLIGHT_WAYPOINT -> {
                screen.serverPlayerRadar.clearHighlight();
                if (waypoint != null) {
                    if (WaypointHighlightState.SELECTED_LOCATION_ID.equals(waypoint.id())) {
                        screen.waypointHighlightState.target()
                            .filter(existing -> existing.waypointId() == null)
                            .ifPresentOrElse(
                                screen.waypointHighlightState::select,
                                () -> selectLocationHighlight(target)
                            );
                    } else {
                        screen.waypointHighlightState.selectWaypoint(
                            waypoint, screen.viewSession().dimension()
                        );
                    }
                } else if (target != null) {
                    selectLocationHighlight(target);
                }
            }
            case CLEAR_HIGHLIGHT -> screen.waypointHighlightState.clear();
            case HIGHLIGHT_PLAYER -> {
                if (playerId != null && screen.serverPlayerRadar.highlight(playerId)) {
                    screen.waypointHighlightState.clear();
                }
            }
            case CLEAR_PLAYER_HIGHLIGHT -> screen.serverPlayerRadar.clearHighlight();
            case NAVIGATE -> {
                if (screen.viewingLiveWorld()) {
                    ConfluxMapClient.get().navigation().start(waypoint);
                }
            }
            case CANCEL_NAVIGATION -> ConfluxMapClient.get().navigation().cancel();
            case ADD_NODE -> {
                final var app = ConfluxMapClient.get();
                if (screen.viewingLiveWorld() && app.companionSession().waypointsAllowed()
                    && app.navigation().store().writable()
                    && TravelNode.supported(screen.viewSession().dimension())) {
                    screen.gameBridge.player().ifPresent(player -> screen.openChildScreen(
                        new TravelNodeEditScreen(returnTo, new TravelNode(
                            UUID.randomUUID(), Texts.translatable("confluxmap.travel.portal").getString(),
                            TravelNode.Kind.PORTAL, screen.viewSession().dimension(), target.blockX(),
                            travelNodeY(target, player.blockY()), target.blockZ()
                        ))
                    ));
                }
            }
            case SET_WAYPOINT -> {
                if (!ConfluxMapClient.get().companionSession().waypointsAllowed()) {
                    return;
                }
                screen.gameBridge.player().ifPresent(player -> screen.openChildScreen(
                    WaypointEditScreen.forCreate(
                        returnTo,
                        screen.viewSession().dimension(),
                        target.blockX(),
                        target.placementY(player.blockY()),
                        target.blockZ(),
                        screen::viewWaypointStore
                    )
                ));
            }
            case EDIT_WAYPOINT -> {
                if (waypoint != null) {
                    openWaypointFromLocationMenu(waypoint, returnTo);
                }
            }
            case DELETE_WAYPOINT -> {
                if (waypoint != null) {
                    deleteWaypointFromLocationMenu(waypoint);
                }
            }
            case SHARE_LOCATION -> screen.gameBridge.player().ifPresent(
                player -> shareTemporaryLocation(target, target.placementY(player.blockY()), returnTo)
            );
            case SHARE_WAYPOINT -> {
                if (waypoint != null) {
                    shareWaypoint(waypoint, returnTo);
                }
            }
            case TELEPORT -> {
                final SessionGuard.Session viewed = screen.viewSession();
                screen.groundTeleport.teleport(
                    target.blockX(), target.blockZ(),
                    landingWithExternalOverride(target, viewed),
                    target.ground(),
                    viewed.dimension(), viewed.world()
                );
                if (screen.config.teleportCloseMap) {
                    screen.onClose();
                }
            }
            case LOOT -> {
                if (structure != null) {
                    screen.openChildScreen(
                        StructureLootScreen.create(structure, screen.structureMarkers)
                    );
                }
            }
        }
        fireLocationActionPerformed(action, target);
    }

    /**
     * The captured ground for the teleport, upgraded by the API landing resolver when the
     * mod has no landing answer of its own: a browsed (non-live) session whose column is
     * unknown. A resolver answer becomes a synthesized captured surface, so the teleport
     * lands at the supplied screen.height in one command. Live sessions and known columns keep
     * the two-stage policy untouched.
     */
    private ColumnStore.SurfaceLookup landingWithExternalOverride(
        final FullscreenMapLocationMenu.Target target,
        final SessionGuard.Session viewed
    ) {
        final ColumnStore.SurfaceLookup captured = screen.capturedGroundAt(target.blockX(), target.blockZ());
        if (captured.known()
            || FullscreenMapLocationMenu.teleportPositionKnown(target, screen.viewingLiveSession())) {
            return captured;
        }
        final ConfluxMapApiImpl api = ConfluxMapClient.get().api();
        final OptionalInt override = api == null
            ? OptionalInt.empty()
            : api.resolveTeleportLanding(target.blockX(), target.blockZ(), viewed.dimension(), false);
        return override.isPresent()
            ? new ColumnStore.SurfaceLookup(true, OptionalInt.of(override.getAsInt() - 1))
            : captured;
    }

    /** Menu-gating variant of the teleport position answer, including API-supplied landings. */
    private boolean teleportPositionKnownForMenu(final FullscreenMapLocationMenu.Target target) {
        if (FullscreenMapLocationMenu.teleportPositionKnown(target, screen.viewingLiveSession())) {
            return true;
        }
        final ConfluxMapApiImpl api = ConfluxMapClient.get().api();
        return api != null && api.resolveTeleportLanding(
            target.blockX(), target.blockZ(), screen.viewSession().dimension(), false
        ).isPresent();
    }

    /**
     * Teleport permission for one captured target. Shared by the location menu's TELEPORT button
     * and the keyboard snap shortcut so singleplayer/server permissions behave identically.
     */
    private TeleportCommandAccess.Result evaluateTeleportAccess(
        final FullscreenMapLocationMenu.Target target
    ) {
        final MinecraftClient client = MinecraftClient.getInstance();
        final SessionGuard.Session viewed = screen.viewSession();
        final SessionGuard.Session live = screen.gameBridge.session();
        return TeleportCommandAccess.evaluate(
            client,
            screen.config.teleportCommand,
            live,
            viewed.world(),
            viewed.dimension(),
            // A live session can always resolve the landing after the target chunk loads
            // (ground, or void at the pre-teleport Y); only a browsed session needs a
            // known screen.height up front, and an API landing resolver can supply one.
            teleportPositionKnownForMenu(target)
        );
    }

    private FullscreenMapLocationMenu.Target targetAtColumn(final int blockX, final int blockZ) {
        return FullscreenMapLocationMenu.targetAt(
            blockX, screen.groundAt(blockX, blockZ), blockZ
        );
    }

    /**
     * Keyboard shortcut: teleport to the snapped waypoint through the same target, permission
     * and action path as the location menu's Teleport action.
     */
    boolean teleportToWaypoint(final WaypointRenderEntry waypoint) {
        if (waypoint == null) {
            return false;
        }
        final FullscreenMapLocationMenu.Target target = targetAtColumn(
            (int) Math.floor(waypoint.x()), (int) Math.floor(waypoint.z())
        );
        return teleportToTarget(target, waypoint);
    }

    /** Whether the keyboard snap hint should advertise teleporting to this waypoint. */
    boolean canTeleportToWaypoint(final WaypointRenderEntry waypoint) {
        if (waypoint == null) {
            return false;
        }
        return evaluateTeleportAccess(targetAtColumn(
            (int) Math.floor(waypoint.x()), (int) Math.floor(waypoint.z())
        )).available();
    }

    /** Keyboard shortcut fallback: teleport to the map center under the active crosshair. */
    boolean teleportToMapCenter() {
        return teleportToTarget(targetAtColumn(
            (int) Math.floor(screen.centerX()), (int) Math.floor(screen.centerZ())
        ), null);
    }

    private boolean teleportToTarget(
        final FullscreenMapLocationMenu.Target target,
        final WaypointRenderEntry waypoint
    ) {
        if (!evaluateTeleportAccess(target).available()) {
            return false;
        }
        runLocationAction(
            FullscreenMapLocationMenu.Action.TELEPORT, target, waypoint, null, null, screen
        );
        return true;
    }

    /** Reports an executed location action to API listeners; skips coordinate-less calls. */
    private void fireLocationActionPerformed(
        final FullscreenMapLocationMenu.Action action,
        final FullscreenMapLocationMenu.Target target
    ) {
        if (target == null) {
            return;
        }
        final ConfluxMapApiImpl api = ConfluxMapClient.get().api();
        if (api == null) {
            return;
        }
        final ConfluxMapEvents.LocationAction mapped = switch (action) {
            case SET_WAYPOINT -> ConfluxMapEvents.LocationAction.SET_WAYPOINT;
            case EDIT_WAYPOINT -> ConfluxMapEvents.LocationAction.EDIT_WAYPOINT;
            case DELETE_WAYPOINT -> ConfluxMapEvents.LocationAction.DELETE_WAYPOINT;
            case SHARE_LOCATION -> ConfluxMapEvents.LocationAction.SHARE_LOCATION;
            case SHARE_WAYPOINT -> ConfluxMapEvents.LocationAction.SHARE_WAYPOINT;
            case TELEPORT -> ConfluxMapEvents.LocationAction.TELEPORT;
            case HIGHLIGHT -> ConfluxMapEvents.LocationAction.HIGHLIGHT;
            case HIGHLIGHT_WAYPOINT -> ConfluxMapEvents.LocationAction.HIGHLIGHT_WAYPOINT;
            case CLEAR_HIGHLIGHT -> ConfluxMapEvents.LocationAction.CLEAR_HIGHLIGHT;
            case HIGHLIGHT_PLAYER -> ConfluxMapEvents.LocationAction.HIGHLIGHT_PLAYER;
            case CLEAR_PLAYER_HIGHLIGHT -> ConfluxMapEvents.LocationAction.CLEAR_PLAYER_HIGHLIGHT;
            // Client-only actions without a public LocationAction counterpart.
            case LOOT, ADD_NODE, NAVIGATE, CANCEL_NAVIGATION -> null;
        };
        if (mapped == null) {
            return;
        }
        api.fireLocationActionPerformed(
            mapped, target.blockX(), target.blockZ(), screen.viewSession().dimension(), target.groundKnown()
        );
    }

    private void selectLocationHighlight(final FullscreenMapLocationMenu.Target target) {
        final boolean yKnown = target.blockY().isPresent();
        screen.waypointHighlightState.select(WaypointHighlightState.Target.location(
            screen.viewSession().dimension(), target.blockX() + 0.5,
            yKnown ? target.blockY().getAsInt() : WaypointHighlightState.DEFAULT_LOCATION_Y,
            target.blockZ() + 0.5, yKnown
        ));
    }

    private void shareTemporaryLocation(
        final FullscreenMapLocationMenu.Target target,
        final int y,
        final Screen returnTo
    ) {
        final MinecraftClient client = MinecraftClient.getInstance();
        final String name = Texts.translatable("confluxmap.map.location_menu.temporary_name").getString();
        final Waypoint temporary = new Waypoint(
            UUID.randomUUID(),
            name,
            screen.viewSession().dimension(),
            target.blockX(),
            y,
            target.blockZ(),
            TEMPORARY_LOCATION_COLOR,
            "",
            true,
            Waypoint.Type.NORMAL,
            System.currentTimeMillis()
        );
        screen.openChildScreen(new WaypointShareConfirmScreen(
            returnTo, temporary, WaypointShareConfirmScreen.Target.CHAT
        ));
    }

    private void shareWaypoint(final WaypointRenderEntry waypoint, final Screen returnTo) {
        if (waypoint.local()) {
            screen.viewWaypointService().list().stream()
                .filter(local -> local.id.equals(waypoint.id()))
                .findFirst()
                .ifPresent(local -> screen.openChildScreen(
                    new WaypointShareConfirmScreen(
                        returnTo, local, WaypointShareConfirmScreen.Target.CHAT
                    )
                ));
            return;
        }
        screen.sharedWaypoints.find(waypoint.id()).ifPresent(shared ->
            screen.openChildScreen(
                WaypointShareConfirmScreen.forSharedWaypoint(
                    returnTo,
                    shared
                )
            )
        );
    }

    void dismissLocationMenu() {
        fadingMenuBounds = locationMenuBounds;
        locationMenuBounds = null;
        locationMenuTarget = null;
        locationMenuWaypoint = null;
        locationMenuPlayerId = null;
        locationMenuStructure = null;
        locationMenuSpecs = List.of();
        pendingLocationAction = null;
        deleteConfirm.reset();
        reveal.setOpen(false);
        screen.rebuildWaypointControls();
    }

    private boolean waypointEditable(final WaypointRenderEntry waypoint) {
        if (waypoint == null || waypoint.sibling()) {
            return false;
        }
        if (waypoint.local()) {
            final WaypointStore store = screen.viewWaypointStore();
            return store != null && store.persistenceWritable();
        }
        return screen.sharedWaypoints.find(waypoint.id()).map(screen.sharedWaypoints::canUpdate).orElse(false);
    }

    private String waypointDeleteUnavailableKey(final WaypointRenderEntry waypoint) {
        if (waypoint == null) {
            return "confluxmap.screen.waypoint.public_unavailable";
        }
        if (waypoint.sibling()) {
            return "confluxmap.screen.waypoints.cross_world_read_only";
        }
        if (waypoint.local()) {
            return LocalWaypointListModel.writePermission(screen.viewWaypointStore()).reasonKey();
        }
        final var shared = screen.sharedWaypoints.find(waypoint.id());
        return shared.isPresent()
            ? screen.sharedWaypoints.deleteDisabledReasonKey(shared.get())
            : "confluxmap.screen.waypoint.public_unavailable";
    }

    private void openWaypointFromLocationMenu(
        final WaypointRenderEntry waypoint,
        final Screen returnTo
    ) {
        if (waypoint.local()) {
            screen.viewWaypointService().list().stream()
                .filter(local -> local.id.equals(waypoint.id()))
                .findFirst()
                .ifPresent(local -> screen.openChildScreen(
                    WaypointEditScreen.forEdit(
                        returnTo, local, screen::viewWaypointStore
                    )
                ));
            return;
        }
        screen.sharedWaypoints.find(waypoint.id())
            .filter(screen.sharedWaypoints::canUpdate)
            .ifPresent(shared -> screen.openChildScreen(
                WaypointEditScreen.forPublicEdit(returnTo, shared)
            ));
    }

    private void deleteWaypointFromLocationMenu(final WaypointRenderEntry waypoint) {
        if (waypoint.local()) {
            final WaypointStore store = screen.viewWaypointStore();
            if (store != null && store.persistenceWritable()) {
                store.remove(waypoint.id());
            }
            return;
        }
        screen.sharedWaypoints.find(waypoint.id())
            .filter(screen.sharedWaypoints::canDelete)
            .ifPresent(screen.sharedWaypoints::delete);
    }
    void drawLocationMenu(final GuiDraw draw) {
        reveal.tick(
            screen.config.uiTransitionsEnabled,
            UiMotion.durationSeconds(screen.config.uiTransitionSpeed)
        );
        final FullscreenMapLocationMenu.Bounds bounds = locationMenuBounds != null
            ? locationMenuBounds
            : reveal.fadeVisible(screen.config.uiTransitionsEnabled) ? fadingMenuBounds : null;
        if (bounds == null) {
            return;
        }
        // The menu opens through user input, long after the screen's own open reveal has
        // settled, so installing this alpha never overlaps the one ConfluxScreen holds.
        try (PopupRevealFrame frame = PopupRevealFrame.fadeAndSlide(
            draw, reveal.fadeVisible(screen.config.uiTransitionsEnabled), reveal.eased(),
            0f, PopupRevealFrame.ANCHOR_SLIDE_PIXELS, menuButtons
        )) {
            FullscreenMapLocationMenu.drawPanel(draw, bounds);
        }
    }
    Text hoveredLocationActionTooltip() {
        for (final Map.Entry<ButtonWidget, String> entry : locationActionTooltips.entrySet()) {
            if (Widgets.isHoveredOrFocused(entry.getKey())) {
                return Texts.translatable(entry.getValue());
            }
        }
        return null;
    }

    private static String actionTooltipKey(final FullscreenMapLocationMenu.Action action) {
        return switch (action) {
            case SET_WAYPOINT -> "confluxmap.map.location_menu.set_waypoint.tooltip";
            case EDIT_WAYPOINT -> "confluxmap.map.location_menu.edit_waypoint.tooltip";
            case DELETE_WAYPOINT -> "confluxmap.map.location_menu.delete_waypoint.tooltip";
            case SHARE_LOCATION -> "confluxmap.map.location_menu.share_location.tooltip";
            case SHARE_WAYPOINT -> "confluxmap.map.location_menu.share_waypoint.tooltip";
            case TELEPORT -> "confluxmap.map.location_menu.teleport.tooltip";
            case HIGHLIGHT -> "confluxmap.map.location_menu.highlight.tooltip";
            case HIGHLIGHT_WAYPOINT -> "confluxmap.map.location_menu.highlight_waypoint.tooltip";
            case CLEAR_HIGHLIGHT -> "confluxmap.map.location_menu.clear_highlight.tooltip";
            case HIGHLIGHT_PLAYER -> "confluxmap.map.location_menu.highlight_player.tooltip";
            case CLEAR_PLAYER_HIGHLIGHT -> "confluxmap.map.location_menu.clear_player_highlight.tooltip";
            case LOOT -> "confluxmap.map.location_menu.loot.tooltip";
            case ADD_NODE -> "confluxmap.travel.add.tooltip";
            case NAVIGATE -> "confluxmap.travel.start.tooltip";
            case CANCEL_NAVIGATION -> "confluxmap.travel.cancel.tooltip";
        };
    }
    boolean locationActionHeightUnavailable() {
        if (locationMenuTarget == null || locationMenuTarget.blockY().isPresent()) {
            return false;
        }
        return (setWaypointLocationButton != null && Widgets.isHoveredOrFocused(setWaypointLocationButton))
            || (shareLocationButton != null && Widgets.isHoveredOrFocused(shareLocationButton));
    }
}
