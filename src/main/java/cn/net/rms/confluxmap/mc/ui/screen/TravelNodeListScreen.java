package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner;
import cn.net.rms.confluxmap.core.navigation.TravelNetwork;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointDimensionFilter;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import cn.net.rms.confluxmap.core.waypoint.WaypointVerticalRelation;
import cn.net.rms.confluxmap.mc.navigation.PortalContact;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.WaypointMarkerRenderer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

final class TravelNodeListScreen extends WaypointTabScreen {
    private static final int LIST_TOP = 104;
    private final WaypointTabScreen parent;
    private final ConfluxMapClient app = ConfluxMapClient.get();
    private final TravelStore store = app.navigation().store();
    private final WorldIdentity owner = app.gameBridge().session().world();
    private TravelNetwork snapshot;
    private SharedWaypointAvailability availability;
    private DimensionId current;
    private WaypointDimensionFilter filter = WaypointDimensionFilter.all();
    private TextFieldWidget search;
    private String query = "";
    private WaypointListChrome chrome;
    private WaypointRowActionLayout actions;
    private List<Row> rows = List.of();
    private int scroll;
    private int visible;
    private TravelNode deleting;
    private boolean writeFailed;
    private int addButtonWidth;
    private List<Text> tooltip = List.of();

    private record Row(TravelNode node, String name, String details, WaypointRenderEntry icon, List<Text> tooltip) {
    }

    TravelNodeListScreen(final WaypointTabScreen parent) {
        this.parent = parent;
    }

    @Override
    void selectSource(final boolean shared) {
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), parent);
        parent.selectSource(shared);
    }

    @Override
    protected void init() {
        chrome = WaypointListChrome.create(width, height, false);
        actions = WaypointRowActionLayout.create(chrome.left(), chrome.right(), ROW_PADDING, GAP, 3, ROW_ACTION_MAX_WIDTH);
        visible = Math.max(1, (height - BOTTOM_MARGIN - LIST_TOP) / ROW_HEIGHT);
        search = new TextFieldWidget(this.textRenderer, (width - chrome.headerWidth()) / 2, SEARCH_Y,
            chrome.headerWidth(), 20, Texts.translatable("confluxmap.screen.waypoints.search"));
        search.setMaxLength(64);
        Widgets.setText(search, query);
        if (store.consumeWriteFailure()) writeFailed = true;
        refresh();
        setInitialFocus(search);
    }

    private void refresh() {
        snapshot = store.network();
        availability = app.sharedWaypoints().availability();
        current = app.gameBridge().session().dimension();
        filter = filter.normalized(current, List.of(DimensionId.OVERWORLD, DimensionId.NETHER));
        final List<Row> matches = new ArrayList<>();
        final int textX = chrome.left() + ROW_PADDING + MARKER_SIZE + GAP;
        final int available = actions.x(0) - GAP - textX;
        for (final TravelNode node : snapshot.nodes().values()) {
            if (!filter.matches(node.dimension(), current)) {
                continue;
            }
            final boolean portal = node.kind() == TravelNode.Kind.PORTAL;
            final String type = Texts.translatable(portal ? "confluxmap.travel.portal" : "confluxmap.travel.hole").getString();
            final String details = details(node);
            if (WaypointSearch.matches(query, node.name(), type + " " + details,
                dimensionLabel(node.dimension()), node.x(), node.y(), node.z())) {
                final var icon = MapNavigationOverlay.nodeMarker(node, type, false);
                final String name = trimWithEllipsis(node.name(), available);
                final boolean compact = this.textRenderer.getWidth(details) > available;
                final String summary = compact
                    ? trimWithEllipsis(TravelNodeEditScreen.coordinates(node), available) : details;
                final List<Text> tooltip = compact || !name.equals(node.name())
                    ? List.of(Texts.literal(node.name()), Texts.literal(details)) : List.of();
                matches.add(new Row(node, name, summary, icon, tooltip));
            }
        }
        rows = matches;
        rebuild(null);
    }

    private String details(final TravelNode node) {
        final String coordinates = TravelNodeEditScreen.coordinates(node);
        if (node.kind() == TravelNode.Kind.HOLE) {
            return Texts.translatable("confluxmap.travel.hole").getString() + " · " + coordinates;
        }
        final String layer = DimensionId.OVERWORLD.equals(node.dimension()) ? "confluxmap.dimension.overworld"
            : node.y() >= RoutePlanner.ROOF_Y ? "confluxmap.travel.roof" : "confluxmap.travel.lower";
        final TravelNode partner = snapshot.partner(node.id());
        final String status = partner == null ? Texts.translatable("confluxmap.travel.unpaired").getString()
            : Texts.translatable("confluxmap.travel.paired", partner.name()).getString();
        return Texts.translatable(layer).getString() + " · " + coordinates + " · " + status;
    }

    private void rebuild(final TravelNode confirmation) {
        final boolean searchFocused = getFocused() == search;
        clearChildren();
        deleting = confirmation;
        addWaypointTabs(Page.TRAVEL, availability);
        addDrawableChild(search);
        if (searchFocused) {
            setFocused(search);
        } else {
            setFocused(null);
        }
        addDrawableChild(Widgets.button((width - chrome.headerWidth()) / 2, DIMENSION_FILTER_Y, chrome.headerWidth(),
            20, Texts.translatable("confluxmap.screen.waypoints.dimension_filter",
                dimensionFilterLabel(filter, current), rows.size()), button -> {
                final var choices = WaypointDimensionFilter.options(current, List.of(DimensionId.OVERWORLD, DimensionId.NETHER));
                filter = choices.get((choices.indexOf(filter) + 1) % choices.size());
                scroll = 0;
                refresh();
            }));
        scroll = Math.max(0, Math.min(scroll, rows.size() - visible));
        for (int i = scroll; i < Math.min(rows.size(), scroll + visible); i++) {
            addRowActions(rows.get(i).node(), LIST_TOP + (i - scroll) * ROW_HEIGHT + 3);
        }
        final Text addLabel = Texts.translatable("confluxmap.travel.add");
        addButtonWidth = Math.max(96, Math.min(148, this.textRenderer.getWidth(addLabel) + 16));
        final ButtonWidget addButton = addDrawableChild(Widgets.button(chrome.left(), height - 24, addButtonWidth, 20,
            addLabel, button -> openCreateAtPlayer()));
        addButton.active = store.writable() && TravelNode.supported(current) && app.gameBridge().player().isPresent();
        addDrawableChild(Widgets.button(chrome.right() - 80, height - 24, 80, 20,
            Texts.translatable("confluxmap.screen.waypoint.done"), button -> onClose()));
    }

    private void openCreateAtPlayer() {
        if (!store.writable() || !TravelNode.supported(current)) {
            return;
        }
        app.gameBridge().player().ifPresent(player -> {
            final Integer portalY = PortalContact.findPortalBaseY(
                MinecraftClient.getInstance().world, player.blockX(), player.blockY(), player.blockZ()
            );
            final int y = portalY != null ? portalY : player.blockY();
            MapChildLifecycle.openChild(MinecraftClient.getInstance(), this, new TravelNodeEditScreen(
                this,
                new TravelNode(
                    UUID.randomUUID(),
                    Texts.translatable("confluxmap.travel.portal").getString(),
                    TravelNode.Kind.PORTAL,
                    current,
                    player.blockX(),
                    y,
                    player.blockZ()
                )
            ));
        });
    }

    private void addRowActions(final TravelNode node, final int y) {
        addDrawableChild(Widgets.button(actions.x(0), y, actions.width(0), 20,
            Texts.translatable("confluxmap.screen.waypoints.edit"), button ->
                MapChildLifecycle.openChild(MinecraftClient.getInstance(), this, new TravelNodeEditScreen(this, node))));
        addDrawableChild(Widgets.button(actions.x(1), y, actions.width(1), 20, Texts.translatable(
            node == deleting ? "confluxmap.screen.waypoints.confirm" : "confluxmap.screen.waypoints.delete"
        ), button -> {
            if (node == deleting) {
                writeFailed = false;
                store.update(owner, snapshot, snapshot.remove(node.id()));
                refresh();
            } else {
                rebuild(node);
            }
        }));
        addDrawableChild(Widgets.button(actions.x(2), y, actions.width(2), 20,
            Texts.translatable("confluxmap.screen.waypoints.locate"), button ->
                MinecraftAccess.setScreen(MinecraftClient.getInstance(),
                    FullscreenMapScreen.focusedOnWaypoint(node.dimension(), node.x() + 0.5, node.z() + 0.5))));
    }

    @Override
    public void tick() {
        super.tick();
        if (isClosing() || MinecraftAccess.screen(MinecraftClient.getInstance()) != this) return;
        if (!owner.equals(app.gameBridge().session().world()) || !app.companionSession().waypointsAllowed()) {
            requestClose(null);
            return;
        }
        if (store.consumeWriteFailure()) {
            writeFailed = true;
            refresh();
        }
        Widgets.tick(search);
        if (!query.equals(Widgets.text(search))) {
            query = Widgets.text(search);
            scroll = 0;
            refresh();
        } else if (snapshot != store.network() || !current.equals(app.gameBridge().session().dimension())
            || !availability.equals(app.sharedWaypoints().availability())) {
            refresh();
        }
    }

    @Override
    //#if MC>=12002
    //$$ public boolean mouseScrolled(double mx, double my, double horizontal, double amount) {
    //#else
    public boolean mouseScrolled(double mx, double my, double amount) {
    //#endif
        if (isClosing()) return true;
        if (amount != 0 && mx >= chrome.left() && mx <= chrome.right() && my >= LIST_TOP && my < height - BOTTOM_MARGIN) {
            scroll -= (int) Math.signum(amount);
            rebuild(null);
            return true;
        }
        //#if MC>=12002
        //$$ return super.mouseScrolled(mx, my, horizontal, amount);
        //#else
        return super.mouseScrolled(mx, my, amount);
        //#endif
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        draw.renderBackground(this, mouseX, mouseY, delta);
        final String title = getTitle().getString();
        draw.drawTextWithShadow(this.textRenderer, title, (width - this.textRenderer.getWidth(title)) / 2, 10, 0xFFFFFFFF);
        tooltip = List.of();
        final int contentWidth = chrome.right() - chrome.left();
        if (rows.isEmpty()) {
            final String key = !store.writable() ? "confluxmap.travel.read_only"
                : snapshot.nodes().isEmpty() ? "confluxmap.travel.empty" : "confluxmap.travel.no_matches";
            final String hint = this.textRenderer.trimToWidth(Texts.translatable(key).getString(), contentWidth - 16);
            draw.drawTextWithShadow(this.textRenderer, hint, (width - this.textRenderer.getWidth(hint)) / 2,
                LIST_TOP + 6, 0xFFAAAAAA);
        }
        final int iconX = chrome.left() + ROW_PADDING;
        final int textX = iconX + MARKER_SIZE + GAP;
        for (int i = scroll; i < Math.min(rows.size(), scroll + visible); i++) {
            final Row row = rows.get(i);
            final int y = LIST_TOP + (i - scroll) * ROW_HEIGHT;
            final boolean hovered = mouseX >= chrome.left() && mouseX <= chrome.right()
                && mouseY >= y && mouseY < y + ROW_HEIGHT;
            if (hovered && mouseX < actions.x(0)) {
                tooltip = row.tooltip();
            }
            drawRowBackground(draw, chrome.left(), y, contentWidth, hovered);
            WaypointMarkerRenderer.draw(draw, this.textRenderer, row.icon(), iconX + MARKER_SIZE / 2f, y + 13f,
                MARKER_SIZE / 2f - 1f, 1f, hovered, WaypointVerticalRelation.NONE);
            draw.drawTextWithShadow(this.textRenderer, row.name(), textX, y + 4, 0xFFFFFFFF);
            draw.drawTextWithShadow(this.textRenderer, row.details(), textX, y + 15, 0xFFBBBBBB);
        }
        drawListScrollbar(draw, chrome.right() + 3, LIST_TOP, visible * ROW_HEIGHT - 4, rows.size(), visible, scroll);
        if (writeFailed) {
            final int warnLeft = chrome.left() + addButtonWidth + 8;
            final int maxWarningWidth = Math.max(40, chrome.right() - 88 - warnLeft);
            final String warning = trimWithEllipsis(
                Texts.translatable("confluxmap.travel.write_failed").getString(), maxWarningWidth);
            draw.drawTextWithShadow(this.textRenderer, warning, warnLeft, height - 18, 0xFFFF6666);
        }
    }

    @Override
    protected void renderAfterWidgets(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        if (!tooltip.isEmpty()) {
            draw.drawTooltip(this, this.textRenderer, tooltip, mouseX, mouseY);
        }
    }

    @Override public void onClose() { requestClose(parent.closeTarget()); }
    @Override public boolean isPauseScreen() { return false; }
}
