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
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;

final class TravelNodeListScreen extends ConfluxScreen {
    private static final int ROW_HEIGHT = 32;
    private final Screen parent;
    private final ConfluxMapClient app = ConfluxMapClient.get();
    private final TravelStore store = app.navigation().store();
    private final WorldIdentity owner = app.gameBridge().session().world();
    private TravelNetwork snapshot;
    private List<TravelNode> rows;
    private TravelNode deleting;
    private int page;
    private int left;
    private int right;

    static ButtonWidget tab(final Screen parent, final int x, final int width) {
        return Widgets.button(x, 28, width, 20, Texts.translatable("confluxmap.travel.title"),
            button -> MinecraftAccess.setScreen(MinecraftClient.getInstance(), new TravelNodeListScreen(parent)));
    }

    private TravelNodeListScreen(final Screen parent) {
        super(Texts.translatable("confluxmap.travel.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        rebuild(null);
    }

    private void rebuild(final TravelNode confirmation) {
        clearChildren();
        deleting = confirmation;
        snapshot = store.network();
        final List<TravelNode> all = List.copyOf(snapshot.nodes().values());
        final int size = Math.max(1, (height - 64) / ROW_HEIGHT);
        page = Math.max(0, Math.min(page, Math.max(0, all.size() - 1) / size));
        rows = all.subList(page * size, Math.min(all.size(), (page + 1) * size));
        left = Math.max(16, (width - 640) / 2);
        right = width - left;
        for (int i = 0; i < rows.size(); i++) {
            final TravelNode node = rows.get(i);
            final int y = 32 + i * ROW_HEIGHT;
            addDrawableChild(Widgets.button(right - 118, y, 54, 20,
                Texts.translatable("confluxmap.screen.waypoints.edit"), button ->
                    MinecraftAccess.setScreen(MinecraftClient.getInstance(), new TravelNodeEditScreen(this, node))));
            addDrawableChild(Widgets.button(right - 60, y, 60, 20, Texts.translatable(
                node == deleting ? "confluxmap.screen.waypoints.confirm" : "confluxmap.screen.waypoints.delete"
            ), button -> {
                if (node == deleting) {
                    store.update(owner, snapshot, snapshot.remove(node.id()));
                    rebuild(null);
                } else {
                    rebuild(node);
                }
            }));
        }
        addDrawableChild(Widgets.button(left, height - 26, 32, 20, Texts.literal("<"),
            button -> { page--; rebuild(null); })).active = page > 0;
        addDrawableChild(Widgets.button(left + 36, height - 26, 32, 20, Texts.literal(">"),
            button -> { page++; rebuild(null); })).active = (page + 1) * size < all.size();
        addDrawableChild(Widgets.button(right - 80, height - 26, 80, 20,
            Texts.translatable("gui.done"), button -> onClose()));
    }

    @Override
    public void tick() {
        super.tick();
        if (!owner.equals(app.gameBridge().session().world()) || !app.companionSession().waypointsAllowed()) {
            requestClose(null);
        } else if (snapshot != store.network()) {
            rebuild(null);
        }
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        draw.renderBackground(this, mouseX, mouseY, delta);
        final String title = getTitle().getString();
        draw.drawTextWithShadow(this.textRenderer, title, (width - this.textRenderer.getWidth(title)) / 2, 10, 0xFFFFFFFF);
        if (rows.isEmpty()) {
            final String hint = Texts.translatable(store.writable()
                ? "confluxmap.travel.empty" : "confluxmap.travel.read_only").getString();
            draw.drawTextWithShadow(this.textRenderer, this.textRenderer.trimToWidth(hint, right - left), left, 36, 0xFFBBBBBB);
        }
        for (int i = 0; i < rows.size(); i++) {
            final TravelNode node = rows.get(i);
            final TravelNode partner = snapshot.partner(node.id());
            final String location = DimensionId.OVERWORLD.equals(node.dimension()) ? "confluxmap.dimension.overworld"
                : node.y() >= RoutePlanner.ROOF_Y ? "confluxmap.travel.roof" : "confluxmap.travel.lower";
            final String status = node.kind() == TravelNode.Kind.HOLE
                ? Texts.translatable("confluxmap.travel.hole").getString()
                : Texts.translatable(location).getString() + " ↔ " + (partner == null
                    ? Texts.translatable("confluxmap.travel.unpaired").getString() : partner.name());
            final int y = 32 + i * ROW_HEIGHT;
            final int available = right - left - 124;
            draw.drawTextWithShadow(this.textRenderer, this.textRenderer.trimToWidth(node.name() + " · " + status,
                available), left, y, 0xFFFFFFFF);
            draw.drawTextWithShadow(this.textRenderer, this.textRenderer.trimToWidth(TravelNodeEditScreen.coordinates(node),
                available), left, y + 12, 0xFFBBBBBB);
        }
    }

    @Override public void onClose() { requestClose(parent); }
    @Override public boolean isPauseScreen() { return false; }
}
