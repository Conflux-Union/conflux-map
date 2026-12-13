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
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.List;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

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
    private ButtonWidget typeButton, dimensionButton, pairButton, save;
    private int left, top, span;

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
        span = Math.min(width - 32, 320);
        left = (width - span) / 2;
        top = Math.max(4, (height - 166) / 2);
        final int unit = (span - 8) / 3;
        name = field(name, left, top + 24, span, Texts.translatable("confluxmap.screen.waypoint.name"), original.name());
        x = field(x, left, top + 88, unit, Texts.literal("X"), Integer.toString(original.x()));
        y = field(y, left + unit + 4, top + 88, unit, Texts.literal("Y"), Integer.toString(original.y()));
        z = field(z, left + 2 * unit + 8, top + 88, unit, Texts.literal("Z"), Integer.toString(original.z()));
        typeButton = addDrawableChild(Widgets.button(left, top + 48, span / 2 - 2, 20, typeLabel(), button -> {
            final String oldDefault = typeLabel().getString();
            kind = kind == Kind.PORTAL ? Kind.HOLE : Kind.PORTAL;
            if (kind == Kind.HOLE) dimension = DimensionId.NETHER;
            if (Widgets.text(name).equals(oldDefault)) Widgets.setText(name, typeLabel().getString());
            partner = null;
            refresh();
        }));
        dimensionButton = addDrawableChild(Widgets.button(left + span / 2 + 2, top + 48, span / 2 - 2, 20,
            dimensionLabel(), button -> {
                dimension = dimension.equals(DimensionId.NETHER) ? DimensionId.OVERWORLD : DimensionId.NETHER;
                partner = null;
                refresh();
            }));
        pairButton = addDrawableChild(Widgets.button(left, top + 112, span, 20, pairLabel(), button -> cyclePartner()));
        addDrawableChild(Widgets.button(left, top + 144, span / 2 - 2, 20,
            Texts.translatable("gui.cancel"), button -> onClose()));
        save = addDrawableChild(Widgets.button(left + span / 2 + 2, top + 144, span / 2 - 2, 20,
            Texts.translatable("gui.done"), button -> commit()));
        for (final var field : List.of(name, x, y, z)) {
            Widgets.setChangedListener(field, ignored -> validateForm());
        }
        setEnterAction(() -> save.active, this::commit);
        refresh();
    }

    private TextFieldWidget field(final TextFieldWidget old, final int x, final int y, final int width,
                                  final Text label, final String initial) {
        final var field = addDrawableChild(new TextFieldWidget(this.textRenderer, x, y, width, 20, label));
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
        return Texts.literal(this.textRenderer.trimToWidth("↔ " + coordinates(partner) + " · " + partner.name(), span - 12));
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
        return MapCoordinateJumpScreen.parseCoordinate(Widgets.text(field));
    }

    private void validateForm() {
        save.active = store.writable() && snapshot == store.network() && !Widgets.text(name).isBlank()
            && coordinate(x) != null && coordinate(y) != null && coordinate(z) != null;
    }

    private void commit() {
        if (!save.active || isClosing() || !app.companionSession().waypointsAllowed()) return;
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
        if (snapshot != store.network()) save.active = false;
        Widgets.tick(name);
        Widgets.tick(x);
        Widgets.tick(y);
        Widgets.tick(z);
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        draw.renderBackground(this, mouseX, mouseY, delta);
        final String title = getTitle().getString();
        draw.drawTextWithShadow(this.textRenderer, title, (width - this.textRenderer.getWidth(title)) / 2, top, 0xFFFFFFFF);
        draw.drawTextWithShadow(this.textRenderer, Texts.translatable("confluxmap.screen.waypoint.name").getString(),
            left, top + 13, 0xFFBBBBBB);
        final int stride = (span - 8) / 3 + 4;
        draw.drawTextWithShadow(this.textRenderer, "X", left, top + 76, 0xFFBBBBBB);
        draw.drawTextWithShadow(this.textRenderer, "Y", left + stride, top + 76, 0xFFBBBBBB);
        draw.drawTextWithShadow(this.textRenderer, "Z", left + stride * 2, top + 76, 0xFFBBBBBB);
    }

    @Override public void onClose() { requestClose(parent); }
    @Override public boolean isPauseScreen() { return false; }
}
