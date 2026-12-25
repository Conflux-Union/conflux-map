package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.annotation.AnnotationPoint;
import cn.net.rms.confluxmap.core.annotation.RectangleAnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.RectangleSizeUnit;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.Locale;
import java.util.regex.Pattern;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/**
 * Non-pausing size form for a rectangle drawn by typed size; the map stays live behind it and
 * previews the rectangle as the numbers change.
 */
final class AnnotationRectangleSizeScreen extends ConfluxScreen {
    /** No side can meaningfully exceed the world's width of 60,000,000 blocks. */
    private static final int WORLD_DIAMETER_BLOCKS = 60_000_000;
    private static final Pattern DIGITS = Pattern.compile("[0-9]{0,8}");
    private static final int GAP = 6;
    private static final int FIELD_HEIGHT = 20;
    private static final int PANEL_PADDING = 10;
    private static final int PANEL_COLOR = 0xF023272B;
    private static final int INVALID_COLOR = 0xFFFF8888;
    /** Row tops below the panel's top edge; the panel spans {@link #PANEL_HEIGHT} rows in total. */
    private static final int TITLE_ROW = 9;
    private static final int LABEL_ROW = 28;
    private static final int FIELD_ROW = 41;
    private static final int UNIT_ROW = 67;
    private static final int ACTION_ROW = 93;
    private static final int INVALID_ROW = 119;
    private static final int PANEL_HEIGHT = 133;

    private final FullscreenMapScreen parent;
    private final AnnotationPoint anchor;
    private final double anchorScreenY;
    private String widthText;
    private String heightText;
    private RectangleSizeUnit unit;
    private int fieldWidth;
    private int panelLeft;
    private int panelTop;
    private TextFieldWidget widthField;
    private TextFieldWidget heightField;
    private ButtonWidget unitButton;
    private ButtonWidget drawButton;
    /** The typed size and the rectangle it describes, or null while either side is invalid. */
    private TypedSize typed;

    private record TypedSize(int widthCells, int heightCells, RectangleAnnotationGeometry geometry) {
    }

    AnnotationRectangleSizeScreen(
        final FullscreenMapScreen parent,
        final AnnotationPoint anchor,
        final double anchorScreenY,
        final int initialWidth,
        final int initialHeight,
        final RectangleSizeUnit initialUnit
    ) {
        super(Texts.translatable("confluxmap.screen.annotation.rectangle.title"));
        this.parent = parent;
        this.anchor = anchor;
        this.anchorScreenY = anchorScreenY;
        this.widthText = Integer.toString(initialWidth);
        this.heightText = Integer.toString(initialHeight);
        this.unit = initialUnit;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        fieldWidth = Math.min(100, (width - GAP * 3) / 2);
        panelLeft = (width - fieldWidth * 2 - GAP) / 2;
        panelTop = panelTop(height, anchorScreenY);
        widthField = addField(panelLeft, widthText);
        heightField = addField(panelLeft + fieldWidth + GAP, heightText);
        unitButton = addDrawableChild(Widgets.button(
            panelLeft, panelTop + UNIT_ROW, width - panelLeft * 2, FIELD_HEIGHT,
            unitLabel(), ignored -> toggleUnit()
        ));
        drawButton = addDrawableChild(Widgets.button(
            panelLeft, panelTop + ACTION_ROW, fieldWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.annotation.rectangle.draw"), button -> draw()
        ));
        addDrawableChild(Widgets.button(
            panelLeft + fieldWidth + GAP, panelTop + ACTION_ROW, fieldWidth, FIELD_HEIGHT,
            Texts.translatable("confluxmap.screen.waypoint.cancel"), button -> requestClose(parent)
        ));
        setEnterAction(() -> typed != null, this::draw);
        updatePreview();
        //#if MC>=11903
        //$$ setInitialFocus(widthField);
        //#else
        setFocused(widthField);
        //#endif
        // Both fields start fully selected, so typing replaces the prefilled number.
        Widgets.selectAll(widthField);
        Widgets.selectAll(heightField);
    }

    private TextFieldWidget addField(final int x, final String value) {
        final TextFieldWidget field = addDrawableChild(new TextFieldWidget(
            this.textRenderer, x, panelTop + FIELD_ROW, fieldWidth, FIELD_HEIGHT, Texts.literal("")
        ));
        field.setMaxLength(8);
        Widgets.setText(field, value);
        //#if MC>=260100
        //$$ final String[] lastValid = {value};
        //$$ field.setResponder(text -> {
        //$$     if (DIGITS.matcher(text).matches()) {
        //$$         lastValid[0] = text;
        //$$     } else {
        //$$         field.setValue(lastValid[0]);
        //$$     }
        //$$     updatePreview();
        //$$ });
        //#else
        field.setTextPredicate(text -> DIGITS.matcher(text).matches());
        Widgets.setChangedListener(field, ignored -> updatePreview());
        //#endif
        return field;
    }

    /** A typed side length in the given unit, or null when it is not 1 up to the world's width. */
    static Integer parseSize(final String text, final RectangleSizeUnit unit) {
        if (text.isEmpty() || !DIGITS.matcher(text).matches()) {
            return null;
        }
        final int value = Integer.parseInt(text);
        return value >= 1 && value <= maxSize(unit) ? value : null;
    }

    static int maxSize(final RectangleSizeUnit unit) {
        return WORLD_DIAMETER_BLOCKS / unit.blocksPerCell();
    }

    /**
     * Centers the panel in the half of the screen the click is not in, so the clicked corner and
     * the preview growing from it stay visible; a screen too short for that centers it instead.
     */
    static int panelTop(final int screenHeight, final double clickY) {
        final int half = screenHeight / 2;
        if (half < PANEL_HEIGHT) {
            return Math.max(0, (screenHeight - PANEL_HEIGHT) / 2);
        }
        final int withinHalf = (half - PANEL_HEIGHT) / 2;
        return clickY >= half ? withinHalf : half + withinHalf;
    }

    private static String unitName(final RectangleSizeUnit unit) {
        return Texts.translatable(
            "confluxmap.value.annotation_unit." + unit.name().toLowerCase(Locale.ROOT)
        ).getString();
    }

    private void updatePreview() {
        widthText = Widgets.text(widthField);
        heightText = Widgets.text(heightField);
        final Integer parsedWidth = parseSize(widthText, unit);
        final Integer parsedHeight = parseSize(heightText, unit);
        typed = parsedWidth == null || parsedHeight == null
            ? null
            : new TypedSize(
                parsedWidth, parsedHeight, RectangleAnnotationGeometry.sized(anchor, parsedWidth, parsedHeight, unit)
            );
        drawButton.active = typed != null;
        parent.annotations.previewSizedRectangle(typed == null ? null : typed.geometry());
    }

    private Text unitLabel() {
        return Texts.translatable("confluxmap.screen.annotation.rectangle.unit", unitName(unit));
    }

    /** The numbers stay; only what they count changes. */
    private void toggleUnit() {
        unit = unit == RectangleSizeUnit.CHUNKS ? RectangleSizeUnit.BLOCKS : RectangleSizeUnit.CHUNKS;
        unitButton.setMessage(unitLabel());
        updatePreview();
    }

    private void draw() {
        if (typed == null) {
            return;
        }
        parent.annotations.commitSizedRectangle(typed.geometry(), typed.widthCells(), typed.heightCells(), unit);
        requestClose(parent);
    }

    @Override
    public void tick() {
        super.tick();
        Widgets.tick(widthField);
        Widgets.tick(heightField);
    }

    @Override
    public void onClose() {
        requestClose(parent);
    }

    @Override
    public void removed() {
        parent.annotations.previewSizedRectangle(null);
        super.removed();
    }

    @Override
    protected boolean usesVanillaBackground() {
        return false;
    }

    @Override
    protected void renderBackdrop(final GuiDraw draw, final float tickDelta) {
        parent.renderMapBackdrop(draw, width, height, tickDelta);
        draw.fillPopup(0, 0, width, height, 0x35000000);
    }

    @Override
    protected void renderContents(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float delta
    ) {
        draw.fillPopup(
            panelLeft - PANEL_PADDING, panelTop, width - panelLeft + PANEL_PADDING,
            panelTop + PANEL_HEIGHT, PANEL_COLOR
        );
        drawCentered(
            draw, getTitle().getString(), width / 2, panelTop + TITLE_ROW, 0xFFFFFFFF
        );
        drawCentered(
            draw,
            Texts.translatable("confluxmap.screen.annotation.rectangle.width").getString(),
            panelLeft + fieldWidth / 2, panelTop + LABEL_ROW, 0xFFFFFFFF
        );
        drawCentered(
            draw,
            Texts.translatable("confluxmap.screen.annotation.rectangle.height").getString(),
            panelLeft + fieldWidth + GAP + fieldWidth / 2, panelTop + LABEL_ROW, 0xFFFFFFFF
        );
        if (typed == null) {
            drawCentered(
                draw,
                Texts.translatable(
                    "confluxmap.screen.annotation.rectangle.invalid",
                    String.format(Locale.ROOT, "%,d", maxSize(unit)), unitName(unit)
                ).getString(),
                width / 2, panelTop + INVALID_ROW, INVALID_COLOR
            );
        }
    }

    private void drawCentered(
        final GuiDraw draw,
        final String text,
        final int centerX,
        final int y,
        final int color
    ) {
        draw.drawTextWithShadow(
            this.textRenderer, text, centerX - this.textRenderer.getWidth(text) / 2, y, color
        );
    }
}
