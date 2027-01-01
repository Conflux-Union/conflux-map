package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.navigation.TravelNetwork;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.navigation.TravelNode.Kind;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.util.CoordinateInput;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.List;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import static cn.net.rms.confluxmap.mc.ui.screen.WaypointEditLayout.*;

final class TravelNodeEditScreen extends ConfluxScreen {
    private final Screen parent;
    private final TravelNode original;
    private final ConfluxMapClient app = ConfluxMapClient.get();
    private final TravelStore store = app.navigation().store();
    private final WorldIdentity owner = app.gameBridge().session().world();
    private final TravelNetwork snapshot = store.network();
    private DimensionId dimension;
    private Kind kind;
    private TravelNode partner;
    private TextFieldWidget name, x, y, z;
    private ButtonWidget typeButton, dimensionButton, pairButton, deleteButton, save;
    private WaypointEditLayout.TravelRows rows;
    private boolean confirmDelete;
    private boolean writeFailed;
    private String errorKey;

    TravelNodeEditScreen(final Screen parent, final TravelNode node) {
        super(Texts.translatable(ConfluxMapClient.get().navigation().store().network().nodes().containsKey(node.id())
            ? "confluxmap.travel.edit" : "confluxmap.travel.add"));
        this.parent = parent;
        original = node;
        dimension = node.dimension();
        kind = node.kind();
        partner = snapshot.partner(node.id());
    }

    @Override
    protected void init() {
        rows = travelRows(height);
        final int left = (width - FORM_WIDTH) / 2;
        final int stride = COORD_WIDTH + COORD_GAP;
        name = field(name, left, rows.nameY(), FORM_WIDTH,
            Texts.translatable("confluxmap.screen.waypoint.name"), original.name());
        x = field(x, left, rows.coordsY(), COORD_WIDTH, Texts.literal("X"), Integer.toString(original.x()));
        y = field(y, left + stride, rows.coordsY(), COORD_WIDTH, Texts.literal("Y"), Integer.toString(original.y()));
        z = field(z, left + 2 * stride, rows.coordsY(), COORD_WIDTH, Texts.literal("Z"), Integer.toString(original.z()));
        typeButton = addDrawableChild(Widgets.button(left, rows.typeY(), FORM_WIDTH, FIELD_HEIGHT, typeLabel(), button -> {
            final String oldDefault = typeLabel().getString();
            kind = kind == Kind.PORTAL ? Kind.HOLE : Kind.PORTAL;
            if (kind == Kind.HOLE) dimension = DimensionId.NETHER;
            if (Widgets.text(name).equals(oldDefault)) Widgets.setText(name, typeLabel().getString());
            partner = null;
            refresh();
        }));
        dimensionButton = addDrawableChild(Widgets.button(left, rows.dimensionY(), FORM_WIDTH, FIELD_HEIGHT,
            dimensionLabel(), button -> {
                dimension = dimension.equals(DimensionId.NETHER) ? DimensionId.OVERWORLD : DimensionId.NETHER;
                partner = null;
                refresh();
            }));
        pairButton = addDrawableChild(Widgets.button(left, rows.pairingY(), FORM_WIDTH, FIELD_HEIGHT,
            pairLabel(), button -> cyclePartner()));
        final boolean editing = snapshot.nodes().containsKey(original.id());
        final int buttonWidth = editing ? FOOTER_EDIT_WIDTH : FOOTER_CREATE_WIDTH;
        final int gap = editing ? FOOTER_GAP : FOOTER_CREATE_GAP;
        final int footer = footerY(height);
        confirmDelete = false;
        deleteButton = null;
        if (editing) {
            deleteButton = addDrawableChild(Widgets.button(left, footer, buttonWidth, FIELD_HEIGHT,
                Texts.translatable("confluxmap.screen.waypoints.delete"), button -> {
                    if (!confirmDelete) {
                        confirmDelete = true;
                        button.setMessage(Texts.translatable("confluxmap.screen.waypoints.confirm"));
                    } else if (!isClosing() && app.companionSession().waypointsAllowed()
                        && store.update(owner, snapshot, snapshot.remove(original.id()))) {
                        onClose();
                    }
                }));
        }
        final int doneX = editing ? left + buttonWidth + gap : left;
        save = addDrawableChild(Widgets.button(doneX, footer, buttonWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.done"), button -> commit()));
        addDrawableChild(Widgets.button(doneX + buttonWidth + gap, footer, buttonWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.cancel"), button -> onClose()));
        for (final var field : List.of(name, x, y, z)) {
            Widgets.setChangedListener(field, ignored -> validateForm());
        }
        setEnterAction(() -> save.active, this::commit);
        refresh();
    }

    private TextFieldWidget field(final TextFieldWidget old, final int x, final int y, final int width,
                                  final Text label, final String initial) {
        final var field = addDrawableChild(new TextFieldWidget(this.textRenderer, x, y, width, FIELD_HEIGHT, label));
        field.setMaxLength(64);
        Widgets.setText(field, old == null ? initial : Widgets.text(old));
        return field;
    }

    private Text typeLabel() {
        return Texts.translatable(kind == Kind.PORTAL ? "confluxmap.travel.portal" : "confluxmap.travel.hole");
    }

    private Text dimensionLabel() {
        return Texts.translatable(dimension.equals(DimensionId.NETHER)
            ? "confluxmap.dimension.the_nether" : "confluxmap.dimension.overworld");
    }

    static String coordinates(final TravelNode node) {
        return node.x() + ", " + node.y() + ", " + node.z();
    }

    private Text pairLabel() {
        if (kind == Kind.HOLE) return Texts.translatable("confluxmap.travel.layers");
        if (partner == null) return Texts.translatable("confluxmap.travel.unpaired");
        return Texts.literal(trimWithEllipsis("↔ " + coordinates(partner) + " · " + partner.name(), FORM_WIDTH - 12));
    }

    private void cyclePartner() {
        final List<TravelNode> candidates = snapshot.nodes().values().stream()
            .filter(node -> node.kind() == Kind.PORTAL && !node.id().equals(original.id())
                && !node.dimension().equals(dimension))
            .filter(node -> snapshot.partner(node.id()) == null || original.equals(snapshot.partner(node.id())))
            .toList();
        final int index = partner == null ? 0 : candidates.indexOf(partner) + 1;
        partner = index < candidates.size() ? candidates.get(index) : null;
        refresh();
    }

    private void refresh() {
        typeButton.setMessage(typeLabel());
        dimensionButton.setMessage(dimensionLabel());
        dimensionButton.active = kind == Kind.PORTAL;
        pairButton.setMessage(pairLabel());
        pairButton.active = kind == Kind.PORTAL;
        validateForm();
    }

    private static Integer coordinate(final TextFieldWidget field) {
        return CoordinateInput.parseCoordinate(Widgets.text(field));
    }

    private void validateForm() {
        if (!store.writable()) {
            errorKey = "confluxmap.travel.read_only";
        } else if (snapshot != store.network()) {
            errorKey = "confluxmap.travel.changed";
        } else if (Widgets.text(name).isBlank()) {
            errorKey = "confluxmap.screen.waypoint.error.name_required";
        } else if (coordinate(x) == null || coordinate(y) == null || coordinate(z) == null) {
            errorKey = "confluxmap.screen.waypoint.error.invalid_coordinates";
        } else {
            errorKey = null;
        }
        save.active = errorKey == null;
        if (deleteButton != null) {
            deleteButton.active = store.writable() && snapshot == store.network();
        }
    }

    private void commit() {
        if (!save.active || isClosing() || !app.companionSession().waypointsAllowed()
            || !store.writable() || !TravelNode.supported(dimension)
            || (kind == Kind.HOLE && !DimensionId.NETHER.equals(dimension))) {
            validateForm();
            return;
        }
        final TravelNode node = new TravelNode(original.id(), Widgets.text(name), kind, dimension,
            coordinate(x), coordinate(y), coordinate(z));
        if (store.update(owner, snapshot, snapshot.save(node, partner == null ? null : partner.id()))) {
            onClose();
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (!owner.equals(app.gameBridge().session().world()) || !app.companionSession().waypointsAllowed()) {
            requestClose(null);
            return;
        }
        if (store.consumeWriteFailure()) writeFailed = true;
        if (snapshot != store.network()) validateForm();
        Widgets.tick(name);
        Widgets.tick(x);
        Widgets.tick(y);
        Widgets.tick(z);
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        draw.renderBackground(this, mouseX, mouseY, delta);
        centered(draw, getTitle(), TITLE_Y);
        centered(draw, Texts.translatable("confluxmap.screen.waypoint.name"), labelY(rows.nameY()));
        centered(draw, Texts.translatable("confluxmap.screen.waypoint.coords"), labelY(rows.coordsY()));
        centered(draw, Texts.translatable("confluxmap.travel.type"), labelY(rows.typeY()));
        centered(draw, Texts.translatable("confluxmap.travel.dimension"), labelY(rows.dimensionY()));
        centered(draw, Texts.translatable("confluxmap.travel.link"), labelY(rows.pairingY()));
        final String statusKey = errorKey != null ? errorKey : (writeFailed ? "confluxmap.travel.write_failed" : null);
        if (statusKey != null) {
            centered(draw, Texts.translatable(statusKey), rows.statusY(), 0xFFFF6666);
        }
    }

    private void centered(final GuiDraw draw, final Text label, final int y) {
        centered(draw, label, y, 0xFFFFFFFF);
    }

    private void centered(final GuiDraw draw, final Text label, final int y, final int color) {
        final String text = this.textRenderer.trimToWidth(label.getString(), width - 16);
        draw.drawTextWithShadow(this.textRenderer, text, (width - this.textRenderer.getWidth(text)) / 2, y, color);
    }

    @Override public void onClose() { requestClose(parent); }
    @Override public boolean isPauseScreen() { return false; }
}
