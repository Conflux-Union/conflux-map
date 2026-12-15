package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportPathLines;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportService;
import cn.net.rms.confluxmap.core.export.MapExportSizeEstimate;
import cn.net.rms.confluxmap.core.export.MapExportStatus;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.EnumMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;

/** Coordinate/resolution form and non-pausing progress screen for one PNG export. */
class MapExportScreen extends ConfluxScreen {
    private static final Pattern INTEGER = Pattern.compile("-?[0-9]*");
    private static final int FIELD_WIDTH = 92;
    private static final int FIELD_HEIGHT = 20;

    private final FullscreenMapScreen parent;
    private final MapExportService exports;
    private final MapExportDesktopActions desktopActions = MapExportDesktopActions.system();
    private MapExportRequest renderSnapshot;
    private MapExportBounds bounds;
    private MapExportResolution resolution;
    private TextFieldWidget firstXField;
    private TextFieldWidget firstZField;
    private TextFieldWidget secondXField;
    private TextFieldWidget secondZField;
    private ButtonWidget exportButton;
    private final Map<MapExportResolution, ButtonWidget> resolutionButtons =
        new EnumMap<>(MapExportResolution.class);
    private ButtonWidget drawingsButton;
    private boolean includeDrawings = true;
    private boolean submitted;
    private MapExportStatus.State renderedState;
    private java.nio.file.Path clipboardRequestedOutput;

    MapExportScreen(
        final FullscreenMapScreen parent,
        final MapExportBounds initialBounds,
        final MapExportResolution initialResolution
    ) {
        super(Texts.translatable("confluxmap.screen.map_export.title"));
        this.parent = parent;
        this.bounds = initialBounds;
        this.resolution = initialResolution;
        this.exports = ConfluxMapClient.get().mapExportService();
        this.renderSnapshot = parent.createExportRequest(initialBounds, initialResolution);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        submitted |= status().active();
        rebuild();
    }

    // The flat service and the 26.3 relief exporter share the form and the entire status flow.
    MapExportStatus status() { return exports.status(); }
    void cancelJob() { exports.cancel(); }
    void startJob(MapExportRequest request) { exports.start(request); }
    record ImageSize(int width, int height) {}
    ImageSize imageSize(MapExportBounds selection, MapExportResolution quality) {
        return new ImageSize(selection.pixelWidth(quality), selection.pixelHeight(quality));
    }
    boolean canSubmit() { return true; }
    boolean angled() { return false; }
    boolean editing() { return !submitted; }
    MapExportResolution quality() { return resolution; }
    MapExportRequest requestFor(MapExportBounds selected) {
        var request = renderSnapshot.withSelection(selected, resolution);
        return includeDrawings ? request : request.withAnnotations(List.of());
    }
    String invalidSizeKey() { return "confluxmap.screen.map_export.invalid_size"; }

    private void rebuild() {
        clearChildren();
        clearEnterAction();
        final MapExportStatus status = status();
        renderedState = status.state();
        if (submitted || status.active()) {
            addStatusControls();
        } else {
            addFormControls();
        }
    }

    private void addFormControls() {
        resolutionButtons.clear();
        final int left = width / 2 - FIELD_WIDTH - 6;
        final int right = width / 2 + 6;
        firstXField = numericField(left, 58, bounds.minX());
        firstZField = numericField(right, 58, bounds.minZ());
        secondXField = numericField(left, 94, bounds.maxX());
        secondZField = numericField(right, 94, bounds.maxZ());
        addDrawableChild(firstXField);
        addDrawableChild(firstZField);
        addDrawableChild(secondXField);
        addDrawableChild(secondZField);

        final MapExportResolution[] resolutions = MapExportResolution.values();
        final int resolutionGap = 3;
        final int resolutionRowWidth = Math.min(280, Math.max(196, width - 24));
        final int resolutionWidth = (resolutionRowWidth - resolutionGap * (resolutions.length - 1))
            / resolutions.length;
        int resolutionX = width / 2 - resolutionRowWidth / 2;
        for (final MapExportResolution candidate : resolutions) {
            final ButtonWidget button = addDrawableChild(Widgets.button(
                resolutionX,
                130,
                resolutionWidth,
                FIELD_HEIGHT,
                resolutionOptionLabel(candidate),
                ignored -> selectResolution(candidate)
            ));
            resolutionButtons.put(candidate, button);
            resolutionX += resolutionWidth + resolutionGap;
        }
        drawingsButton = addDrawableChild(Widgets.button(
            width / 2 - 98, 156, 95, FIELD_HEIGHT,
            drawingsLabel(),
            ignored -> {
                includeDrawings = !includeDrawings;
                drawingsButton.setMessage(drawingsLabel());
                refreshExportButton();
            }
        ));
        addDrawableChild(Widgets.button(
            width / 2 + 3, 156, 95, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.map_export.select_on_map"),
            ignored -> selectOnMap()
        ));
        exportButton = addDrawableChild(Widgets.button(
            width / 2 - 104, height - 32, 100, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.map_export.export"),
            ignored -> submit()
        ));
        addDrawableChild(Widgets.button(
            width / 2 + 4, height - 32, 100, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.cancel"),
            ignored -> onClose()
        ));
        setEnterAction(() -> exportButton != null && exportButton.active, this::submit);
        refreshExportButton();
    }

    private void addStatusControls() {
        final MapExportStatus status = status();
        if (status.active()) {
            addDrawableChild(Widgets.button(
                width / 2 - 50, height - 32, 100, FIELD_HEIGHT,
                Texts.translatable("confluxmap.screen.map_export.cancel"),
                ignored -> cancelJob()
            ));
            return;
        }
        addDrawableChild(Widgets.button(
            status.state() == MapExportStatus.State.COMPLETED ? width / 2 - 148 : width / 2 - 104,
            height - 32,
            status.state() == MapExportStatus.State.COMPLETED ? 94 : 100,
            FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.map_export.new_export"),
            ignored -> {
                submitted = false;
                handOffToSelection();
            }
        ));
        if (status.state() == MapExportStatus.State.COMPLETED && status.output() != null) {
            addDrawableChild(Widgets.button(
                width / 2 - 47, height - 32, 94, FIELD_HEIGHT,
                Texts.translatable("confluxmap.screen.map_export.open_folder"),
                ignored -> desktopActions.openDirectory(status.output())
            ));
        }
        addDrawableChild(Widgets.button(
            status.state() == MapExportStatus.State.COMPLETED ? width / 2 + 54 : width / 2 + 4,
            height - 32,
            status.state() == MapExportStatus.State.COMPLETED ? 94 : 100,
            FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.map_export.back_to_map"),
            ignored -> returnToMap()
        ));
    }

    private TextFieldWidget numericField(final int x, final int y, final int value) {
        final TextFieldWidget field = new TextFieldWidget(
            this.textRenderer, x, y, FIELD_WIDTH, FIELD_HEIGHT, Texts.literal("")
        );
        field.setMaxLength(11);
        //#if MC>=260100
        //$$ final String[] lastValid = {Integer.toString(value)};
        //$$ field.setResponder(text -> {
        //$$     if (INTEGER.matcher(text).matches()) {
        //$$         lastValid[0] = text;
        //$$     } else {
        //$$         field.setValue(lastValid[0]);
        //$$     }
        //$$ });
        //#else
        field.setTextPredicate(text -> INTEGER.matcher(text).matches());
        //#endif
        field.setText(Integer.toString(value));
        return field;
    }

    private void selectOnMap() {
        final MapExportBounds parsed = parsedBounds();
        if (parsed != null) {
            bounds = parsed;
        }
        handOffToSelection();
    }

    private void handOffToSelection() {
        parent.beginExportSelection(this);
    }

    void applySelection(final MapExportBounds selected) {
        bounds = selected;
        renderSnapshot = parent.createExportRequest(selected, resolution);
    }

    private void submit() {
        final MapExportBounds parsed = parsedBounds();
        if (parsed == null) {
            return;
        }
        bounds = parsed;
        MapExportRequest request = requestFor(bounds);
        clipboardRequestedOutput = null;
        desktopActions.resetForExport();
        startJob(request);
        submitted = true;
        rebuild();
    }

    MapExportBounds parsedBounds() {
        try {
            return MapExportBounds.between(
                Integer.parseInt(firstXField.getText()),
                Integer.parseInt(firstZField.getText()),
                Integer.parseInt(secondXField.getText()),
                Integer.parseInt(secondZField.getText())
            );
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    private void refreshExportButton() {
        if (exportButton == null) {
            return;
        }
        final MapExportBounds parsed = parsedBounds();
        if (parsed == null) {
            exportButton.active = false;
            return;
        }
        try {
            final ImageSize size = imageSize(parsed, resolution);
            Math.multiplyExact((long)size.width() * size.height(), 4L);
            exportButton.active = canSubmit();
        } catch (final IllegalArgumentException | ArithmeticException e) {
            exportButton.active = false;
        }
    }

    private net.minecraft.text.Text resolutionOptionLabel(final MapExportResolution candidate) {
        final String value = MapExportQuality.fraction(candidate);
        return Texts.literal(candidate == resolution ? "[" + value + "]" : value);
    }

    private void selectResolution(final MapExportResolution selected) {
        resolution = selected;
        for (final Map.Entry<MapExportResolution, ButtonWidget> entry : resolutionButtons.entrySet()) {
            entry.getValue().setMessage(resolutionOptionLabel(entry.getKey()));
        }
        refreshExportButton();
    }

    private net.minecraft.text.Text drawingsLabel() {
        return Texts.translatable(
            "confluxmap.screen.map_export.drawings",
            Texts.translatable(
                includeDrawings ? "confluxmap.value.on" : "confluxmap.value.off"
            ).getString()
        );
    }

    @Override
    public void tick() {
        super.tick();
        if (!submitted) {
            Widgets.tick(firstXField);
            Widgets.tick(firstZField);
            Widgets.tick(secondXField);
            Widgets.tick(secondZField);
            refreshExportButton();
            return;
        }
        final MapExportStatus status = status();
        if (status.state() == MapExportStatus.State.COMPLETED
            && status.output() != null
            && !status.output().equals(clipboardRequestedOutput)) {
            clipboardRequestedOutput = status.output();
            desktopActions.copyImage(status.output());
        }
        if (renderedState != status.state()) {
            rebuild();
        }
    }

    @Override
    public void onClose() {
        if (status().active()) {
            cancelJob();
        }
        returnToMap();
    }

    private void returnToMap() {
        requestClose(parent);
    }

    @Override
    protected void renderContents(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta
    ) {
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        drawCentered(draw, getTitle().getString(), 24, 0xFFFFFFFF);
        if (!submitted) {
            drawCentered(draw, Texts.translatable("confluxmap.screen.map_export.first_corner").getString(), 44, 0xFFBBBBBB);
            drawCentered(draw, Texts.translatable("confluxmap.screen.map_export.second_corner").getString(), 80, 0xFFBBBBBB);
            drawCentered(
                draw,
                Texts.translatable("confluxmap.screen.map_export.quality").getString(),
                116,
                0xFFBBBBBB
            );
            final MapExportBounds parsed = parsedBounds();
            if (parsed == null) {
                drawCentered(
                    draw,
                    Texts.translatable("confluxmap.screen.map_export.invalid_coordinates").getString(),
                    184,
                    0xFFFF7777
                );
            } else {
                try {
                    final ImageSize dimensions = imageSize(parsed, resolution);
                    final int pixelWidth = dimensions.width();
                    final int pixelHeight = dimensions.height();
                    final String size = String.format(
                        Locale.ROOT,
                        "%d × %d px",
                        pixelWidth,
                        pixelHeight
                    );
                    drawCentered(draw, size, 184, 0xFFB8B8B8);
                    final String estimate = MapExportSizeEstimate.formatBytes(
                        MapExportSizeEstimate.estimatedMaximumPngBytes(
                            pixelWidth, pixelHeight
                        )
                    );
                    drawCentered(
                        draw,
                        Texts.translatable(
                            "confluxmap.screen.map_export.estimated_size", estimate
                        ).getString(),
                        198,
                        0xFFB8B8B8
                    );
                } catch (final IllegalArgumentException | ArithmeticException ignored) {
                    drawCentered(draw, Texts.translatable(invalidSizeKey()).getString(), 184, 0xFFFF7777);
                }
            }
            return;
        }
        drawStatus(draw, status());
    }

    private void drawStatus(final GuiDraw draw, final MapExportStatus status) {
        final String state = Texts.translatable(
            "confluxmap.screen.map_export.state." + status.state().name().toLowerCase(Locale.ROOT)
        ).getString();
        drawCentered(draw, state, 66, status.state() == MapExportStatus.State.FAILED ? 0xFFFF7777 : 0xFFFFFFFF);
        if (status.total() > 0L && status.active()) {
            final long percent = Math.min(100L, status.completed() * 100L / status.total());
            drawCentered(draw, percent + "%", 86, 0xFFB8B8B8);
        }
        if (status.output() != null) {
            int lineY = 108;
            for (final String line : MapExportPathLines.wrap(
                status.output().toString(), Math.max(40, width - 32), this::textWidth
            )) {
                drawCentered(draw, line, lineY, 0xFFB8B8B8);
                lineY += 11;
            }
        }
        if (status.error() != null) {
            drawCentered(draw, fitToWidth(
                status.error(), Math.max(40, width - 32)
            ), 108, 0xFFFF7777);
        }
        drawDesktopStatus(draw);
    }

    private void drawDesktopStatus(final GuiDraw draw) {
        final String key = switch (desktopActions.copyState()) {
            case COPYING -> "confluxmap.screen.map_export.clipboard.copying";
            case COPIED -> "confluxmap.screen.map_export.clipboard.copied";
            case FAILED -> "confluxmap.screen.map_export.clipboard.failed";
            default -> null;
        };
        if (key != null) {
            drawCentered(
                draw,
                Texts.translatable(key).getString(),
                152,
                desktopActions.copyState() == MapExportDesktopActions.CopyState.COPIED
                    ? 0xFF77DD88 : 0xFFFFAA66
            );
        }
        if (desktopActions.openState() == MapExportDesktopActions.OpenState.FAILED) {
            drawCentered(
                draw,
                fitToWidth(
                    Texts.translatable("confluxmap.screen.map_export.open_folder_failed").getString()
                        + ": " + desktopActions.openError(),
                    Math.max(40, width - 32)
                ),
                166,
                0xFFFF7777
            );
        }
    }

    private String fitToWidth(final String text, final int maxWidth) {
        //#if MC>=260100
        //$$ return this.font.plainSubstrByWidth(text, maxWidth);
        //#else
        return this.textRenderer.trimToWidth(text, maxWidth);
        //#endif
    }

    private int textWidth(final String text) {
        //#if MC>=260100
        //$$ return this.font.width(text);
        //#else
        return this.textRenderer.getWidth(text);
        //#endif
    }

    final void drawCentered(final GuiDraw draw, final String text, final int y, final int color) {
        draw.drawTextWithShadow(
            this.textRenderer,
            text,
            width / 2f - this.textRenderer.getWidth(text) / 2f,
            y,
            color
        );
    }
}
