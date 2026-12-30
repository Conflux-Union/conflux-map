package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.DimensionPlan;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.Progress;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.ScanResult;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.State;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Objects;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.util.WorldSavePath;

/**
 * Imports terrain map data from a Xaero's World Map installation for the
 * current world. Discovery runs synchronously when the screen opens (a
 * directory listing, mirroring {@link WaypointImportScreen}); the import
 * itself runs on the import worker with progress polled every tick.
 */
final class XaeroImportScreen extends ConfluxScreen {
    private static final int TEXT_COLOR = 0xFFFFFFFF;
    private static final int MUTED_TEXT_COLOR = 0xFFB8B8B8;
    private static final int SUCCESS_TEXT_COLOR = 0xFF7FFF7F;
    private static final int ERROR_TEXT_COLOR = 0xFFFF7777;
    private static final int ROW_HEIGHT = 24;
    private static final int LIST_TOP = 58;

    private final Screen parent;
    private final XaeroImportService service;
    private final ScanResult scan;
    private final String errorKey;

    private ButtonWidget cancelButton;
    private int scrollOffset;

    XaeroImportScreen(final Screen parent) {
        super(Texts.translatable("confluxmap.screen.map_import.title"));
        this.parent = Objects.requireNonNull(parent, "parent");
        this.service = ConfluxMapClient.get().xaeroImportService();
        this.scan = scan();
        this.errorKey = scan == null ? "confluxmap.screen.map_import.error.not_found" : null;
    }

    private ScanResult scan() {
        final MinecraftClient client = MinecraftClient.getInstance();
        final Path gameDir = FabricLoader.getInstance().getGameDir();
        if (client.isInSingleplayer() && client.getServer() != null) {
            final Path saveRoot = client.getServer().getSavePath(WorldSavePath.ROOT).normalize();
            final Path saveName = saveRoot.getFileName();
            return saveName == null
                ? null
                : service.scan(gameDir, saveName.toString(), true);
        }
        final ServerInfo server = client.getCurrentServerEntry();
        if (server != null) {
            return service.scan(gameDir, server.address, false);
        }
        // Quick-play joins connect without building a server-list entry; the live
        // connection still knows the address it dialed. getHostString can return a
        // reverse-DNS hostname, so prefer the literal address the socket holds.
        if (client.getNetworkHandler() != null && client.getNetworkHandler().getConnection() != null
            && client.getNetworkHandler().getConnection().getAddress() instanceof final InetSocketAddress socket) {
            final String host = socket.getAddress() != null
                ? socket.getAddress().getHostAddress()
                : socket.getHostString();
            return service.scan(gameDir, host + ":" + socket.getPort(), false);
        }
        return null;
    }

    @Override
    protected void init() {
        buildWidgets();
    }

    private void rebuild() {
        clearChildren();
        buildWidgets();
    }

    private void buildWidgets() {
        clearEnterAction();
        final Progress progress = service.progress();
        final boolean running = progress.state() == State.RUNNING;
        final int centerX = width / 2;
        if (scan != null) {
            clampScroll();
            final int rowLeft = centerX - rowWidth() / 2;
            final int visible = visibleRows();
            final int end = Math.min(scan.dimensions().size(), scrollOffset + visible);
            for (int index = scrollOffset; index < end; index++) {
                final DimensionPlan plan = scan.dimensions().get(index);
                final ButtonWidget importButton = addDrawableChild(Widgets.button(
                    rowLeft + rowWidth() - 80,
                    LIST_TOP + (index - scrollOffset) * ROW_HEIGHT,
                    80,
                    20,
                    Texts.translatable("confluxmap.screen.map_import.import_row"),
                    button -> service.start(plan)
                ));
                importButton.active = !running;
            }
        }
        if (running) {
            cancelButton = addDrawableChild(Widgets.button(
                centerX - 60,
                height - 32,
                120,
                20,
                Texts.translatable("confluxmap.screen.waypoint.cancel"),
                button -> service.cancel()
            ));
        } else {
            cancelButton = null;
            addDrawableChild(Widgets.button(
                centerX - 60,
                height - 32,
                120,
                20,
                Texts.translatable("confluxmap.screen.waypoint.done"),
                button -> onClose()
            ));
        }
    }

    @Override
    public void tick() {
        super.tick();
        final Progress progress = service.progress();
        final boolean running = progress.state() == State.RUNNING;
        if (running != (cancelButton != null)) {
            rebuild();
        }
    }

    @Override
    public void onClose() {
        requestClose(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private int visibleRows() {
        return Math.max(0, (height - LIST_TOP - 46) / ROW_HEIGHT);
    }

    private void clampScroll() {
        final int total = scan == null ? 0 : scan.dimensions().size();
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, total - visibleRows())));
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
        if (isClosing()) {
            return true;
        }
        if (scan == null) {
            //#if MC>=12002
            //$$ return super.mouseScrolled(mouseX, mouseY, horizontalAmount, amount);
            //#else
            return super.mouseScrolled(mouseX, mouseY, amount);
            //#endif
        }
        final int rowLeft = width / 2 - rowWidth() / 2;
        final boolean overList = mouseX >= rowLeft
            && mouseX <= rowLeft + rowWidth() + 6
            && mouseY >= LIST_TOP
            && mouseY <= LIST_TOP + visibleRows() * ROW_HEIGHT;
        if (amount != 0 && overList && scan.dimensions().size() > visibleRows()) {
            scrollOffset -= (int) Math.signum(amount);
            clampScroll();
            rebuild();
            return true;
        }
        //#if MC>=12002
        //$$ return super.mouseScrolled(mouseX, mouseY, horizontalAmount, amount);
        //#else
        return super.mouseScrolled(mouseX, mouseY, amount);
        //#endif
    }

    private int rowWidth() {
        return Math.min(360, width - 32);
    }

    private String dimensionLabel(final DimensionPlan plan) {
        return Texts.translatable(
            "confluxmap.screen.map_import.dimension",
            plan.dimension().namespace(),
            plan.dimension().path()
        ).getString();
    }

    private String rowLabel(final DimensionPlan plan) {
        final String layer = plan.layerDisplayName() == null || plan.layerDisplayName().isBlank()
            ? plan.layerId()
            : plan.layerDisplayName();
        final String regions = Texts.translatable(
            "confluxmap.screen.map_import.regions", plan.regionCount()
        ).getString();
        if (scan.containers().size() > 1) {
            return Texts.translatable(
                "confluxmap.screen.map_import.plan_container",
                plan.container(), dimensionLabel(plan), layer, regions
            ).getString();
        }
        return Texts.translatable(
            "confluxmap.screen.map_import.plan",
            dimensionLabel(plan), layer, regions
        ).getString();
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float tickDelta) {
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        drawCentered(draw, getTitle().getString(), 24, TEXT_COLOR);
        if (errorKey != null) {
            drawCentered(
                draw,
                Texts.translatable(errorKey).getString(),
                LIST_TOP + 6,
                MUTED_TEXT_COLOR
            );
        } else {
            drawCentered(
                draw,
                Texts.translatable(
                    "confluxmap.screen.map_import.hint", scan.container()
                ).getString(),
                44,
                MUTED_TEXT_COLOR
            );
            clampScroll();
            final int rowLeft = width / 2 - rowWidth() / 2;
            final int visible = visibleRows();
            final int end = Math.min(scan.dimensions().size(), scrollOffset + visible);
            for (int index = scrollOffset; index < end; index++) {
                final DimensionPlan plan = scan.dimensions().get(index);
                final String label = this.textRenderer.trimToWidth(
                    rowLabel(plan),
                    rowWidth() - 92
                );
                draw.drawTextWithShadow(
                    this.textRenderer, label, rowLeft + 8,
                    LIST_TOP + (index - scrollOffset) * ROW_HEIGHT + 6, TEXT_COLOR
                );
            }
            drawListScrollbar(
                draw,
                width / 2 + rowWidth() / 2 + 3,
                LIST_TOP,
                visible * ROW_HEIGHT - 4,
                scan.dimensions().size(),
                visible,
                scrollOffset
            );
        }
        final Progress progress = service.progress();
        final String statusText = statusText(progress);
        if (statusText != null) {
            drawCentered(
                draw,
                statusText,
                height - 50,
                progress.state() == State.FAILED ? ERROR_TEXT_COLOR : SUCCESS_TEXT_COLOR
            );
        }
    }

    private String statusText(final Progress progress) {
        final XaeroImportStatus.Line line = XaeroImportStatus.line(progress);
        return line == null ? null : Texts.translatable(line.key(), line.args()).getString();
    }

    private void drawCentered(final GuiDraw draw, final String value, final int y, final int color) {
        final String text = this.textRenderer.trimToWidth(value, Math.max(40, width - 32));
        draw.drawTextWithShadow(
            this.textRenderer, text, width / 2f - this.textRenderer.getWidth(text) / 2f, y, color
        );
    }
}
