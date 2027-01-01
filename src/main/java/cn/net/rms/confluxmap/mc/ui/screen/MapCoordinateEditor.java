package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.ui.CoordinateEditState;
import cn.net.rms.confluxmap.core.ui.CoordinateReadoutLayout;
import cn.net.rms.confluxmap.core.util.CoordinateInput;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.UiIcon;
import cn.net.rms.confluxmap.mc.ui.UiTextureRegion;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/**
 * The fullscreen map's bottom-centre coordinate readout and inline coordinate editor.
 *
 * <p>Normally the footer only shows cursor coordinates (via {@link MapInfoLabels}), with no
 * backdrop so the map stays clean. Hovering it draws a sharp 1px-bordered dark plate and the
 * existing coordinate-jump icon as an affordance; double-clicking swaps it for an inline
 * {@link TextFieldWidget} in the same bottom-centre position. The field is the same vanilla
 * widget the old coordinate dialog used, wrapped in the map's sharp-bordered dark panel style,
 * so colors, text shadows and validation match the rest of the interface.
 */
final class MapCoordinateEditor {
    static final Identifier ICON = Ids.of(
        "confluxmap", "textures/gui/map_coordinate_jump.png"
    );
    private static final String LABEL_KEY = "confluxmap.map.coordinate_jump";
    private static final String HOVER_HINT_KEY = "confluxmap.map.coordinate_jump.hint";
    private static final String INPUT_HINT_KEY = "confluxmap.map.coordinate_jump.input_hint";
    private static final String INVALID_KEY = "confluxmap.map.coordinate_jump.invalid";

    private static final int FIELD_HEIGHT = 20;
    private static final int MAX_LENGTH = 48;
    private static final int PANEL_PADDING = 6;
    private static final int CAPTION_GAP = 3;
    private static final int MIN_FIELD_WIDTH = 220;

    /** Same dark translucent button/plate fill as MapIconButtonVisualState. */
    private static final int HOVER_BACKDROP = 0xE0181818;
    /** Same 1px highlight border as a hovered/focused map icon button. */
    private static final int HOVER_BORDER = 0xFFFFFFFF;
    /** Same dialog panel fill as the map's rectangle-size and old coordinate-jump forms. */
    private static final int PANEL_BACKDROP = 0xF023272B;
    private static final int PANEL_BORDER = 0xFFFFFFFF;
    /** Existing form validation accent (AnnotationRectangleSizeScreen / old coordinate form). */
    private static final int INVALID_COLOR = 0xFFFF8888;
    /** Muted help text, matching ConfigScreen's secondary labels. */
    private static final int HINT_COLOR = 0xFFBBBBBB;

    private final FullscreenMapScreen screen;
    private final CoordinateEditState state = new CoordinateEditState();
    private CoordinateReadoutLayout.Bounds readoutBounds;
    private boolean hovered;
    private TextFieldWidget field;
    private int panelLeft;
    private int panelTop;
    private int panelWidth;
    private int panelHeight;
    private int fieldX;
    private int fieldY;
    private int fieldWidth;

    MapCoordinateEditor(final FullscreenMapScreen screen) {
        this.screen = screen;
    }

    boolean isEditing() {
        return state.isEditing();
    }

    boolean isReadoutHovered() {
        return hovered;
    }

    TextFieldWidget field() {
        return field;
    }

    CoordinateEditState state() {
        return state;
    }

    /** Advances the hidden/shown text field on versions whose field needs ticking. */
    void tick() {
        if (field != null) {
            Widgets.tick(field);
        }
    }

    /** Resets per-frame hover/hit observations at the start of every map render pass. */
    void beginFrame() {
        hovered = false;
        readoutBounds = null;
    }

    /** Drops any open edit when the screen's widget list is about to be rebuilt. */
    void resetForRebuild() {
        state.cancel();
        if (field != null) {
            Widgets.setVisible(field, false);
            field.active = false;
            screen.clearCoordinateFieldFocus();
        }
        field = null;
        beginFrame();
    }

    /**
     * Creates the hidden inline field positioned for the current viewport. It lives in the
     * screen's widget list for the whole life of the layout and is shown only while editing, so
     * no version-specific widget removal is needed when an edit ends.
     */
    void installField() {
        field = null;
        layout();
        final TextFieldWidget created = new CoordinateTextField(
            screen.font(), fieldX, fieldY, fieldWidth, FIELD_HEIGHT,
            Texts.translatable(LABEL_KEY)
        );
        created.setMaxLength(MAX_LENGTH);
        Widgets.setChangedListener(created, state::updateText);
        Widgets.setText(created, state.text());
        created.active = false;
        Widgets.setVisible(created, false);
        field = screen.addWidget(created);
    }

    void clearReadoutObservation() {
        hovered = false;
        readoutBounds = null;
    }

    void resetClickMemory() {
        state.resetClicks();
    }

    /**
     * Handles a left click on the readout. Consumes every click inside the hit box (so the map
     * beneath never starts a pan) and opens the inline editor once the second press of a double
     * click lands.
     */
    boolean handleReadoutClick(final double mouseX, final double mouseY) {
        if (state.isEditing()) {
            return false;
        }
        final CoordinateReadoutLayout.Bounds bounds = readoutBounds != null
            ? readoutBounds
            : CoordinateReadoutLayout.readoutBounds(
                screen.width, screen.height, 0, screen.font().fontHeight,
                FullscreenMapScreen.MARGIN
            );
        if (!bounds.contains(mouseX, mouseY)) {
            return false;
        }
        if (state.click(mouseX, mouseY, System.nanoTime())) {
            beginEditing();
        }
        return true;
    }

    boolean fieldContains(final double mouseX, final double mouseY) {
        return field != null && state.isEditing()
            && mouseX >= fieldX && mouseX < fieldX + fieldWidth
            && mouseY >= fieldY && mouseY < fieldY + FIELD_HEIGHT;
    }

    boolean panelContains(final double mouseX, final double mouseY) {
        return state.isEditing()
            && mouseX >= panelLeft && mouseX < panelLeft + panelWidth
            && mouseY >= panelTop && mouseY < panelTop + panelHeight;
    }

    void beginEditing() {
        if (field == null) {
            installField();
        }
        state.beginEditing(screen.centerBlockX(), screen.centerBlockZ());
        layout();
        Widgets.setText(field, state.text());
        showField();
        screen.focusCoordinateField(field);
        Widgets.selectAll(field);
    }

    private void showField() {
        field.active = true;
        Widgets.setVisible(field, true);
    }

    /**
     * Confirms the inline edit: a valid target re-centres the camera and closes the editor; an
     * invalid one keeps it open with red border/caption feedback.
     */
    boolean submit() {
        if (!state.isEditing()) {
            return false;
        }
        final CoordinateInput.Target target = state.submit();
        if (target == null) {
            return false;
        }
        hideField();
        screen.jumpToCoordinates(target.blockX(), target.blockZ());
        return true;
    }

    /** Cancels the edit without moving the map. */
    void cancel() {
        if (!state.isEditing()) {
            return;
        }
        state.cancel();
        hideField();
    }

    private void hideField() {
        if (field != null) {
            Widgets.setVisible(field, false);
            field.active = false;
        }
        screen.clearCoordinateFieldFocus();
    }

    private void layout() {
        final int fontHeight = screen.font().fontHeight;
        final int hintWidth = Math.max(
            screen.font().getWidth(Texts.translatable(INPUT_HINT_KEY).getString()),
            screen.font().getWidth(Texts.translatable(INVALID_KEY).getString())
        );
        final int maxPanelWidth = Math.max(0, screen.width - 2 * FullscreenMapScreen.MARGIN);
        final int desiredWidth = Math.max(
            MIN_FIELD_WIDTH + 2 * PANEL_PADDING, hintWidth + 2 * PANEL_PADDING
        );
        panelWidth = Math.min(maxPanelWidth, desiredWidth);
        fieldWidth = Math.max(1, panelWidth - 2 * PANEL_PADDING);
        final int bottomPadding = 3;
        final int bottomMargin = 2;
        panelHeight = PANEL_PADDING + fontHeight + CAPTION_GAP + FIELD_HEIGHT + bottomPadding;
        panelLeft = (screen.width - panelWidth) / 2;
        panelTop = Math.max(0, screen.height - bottomMargin - panelHeight);
        fieldX = panelLeft + PANEL_PADDING;
        fieldY = panelTop + PANEL_PADDING + fontHeight + CAPTION_GAP;
    }

    /**
     * Draws the passive readout, or its hover plate when the pointer is over the hit box. The
     * text stays in its original centred position in both states; only the plate and the existing
     * coordinate-jump icon appear on hover.
     */
    void renderReadout(
        final GuiDraw draw,
        final String text,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame,
        final boolean editable
    ) {
        final int viewportWidth = frame.viewportWidth();
        final int viewportHeight = frame.viewportHeight();
        final int fontHeight = screen.font().fontHeight;
        final int textWidth = screen.font().getWidth(text);
        final int textY = CoordinateReadoutLayout.textY(viewportHeight, FullscreenMapScreen.MARGIN);
        readoutBounds = CoordinateReadoutLayout.readoutBounds(
            viewportWidth, viewportHeight, textWidth, fontHeight, FullscreenMapScreen.MARGIN
        );
        hovered = editable && readoutBounds.contains(mouseX, mouseY);
        final float textX = viewportWidth / 2f - textWidth / 2f;
        if (!hovered) {
            draw.drawTextWithShadow(screen.font(), text, textX, textY, FullscreenMapScreen.TEXT_COLOR);
            return;
        }
        final MatrixStack matrices = draw.matrices();
        final CoordinateReadoutLayout.Bounds bounds = readoutBounds;
        GuiShapes.fillRect(
            matrices, bounds.left(), bounds.top(), bounds.width(), bounds.height(), HOVER_BACKDROP
        );
        GuiShapes.fillRect(matrices, bounds.left(), bounds.top(), bounds.width(), 1, HOVER_BORDER);
        GuiShapes.fillRect(
            matrices, bounds.left(), bounds.bottom() - 1, bounds.width(), 1, HOVER_BORDER
        );
        GuiShapes.fillRect(matrices, bounds.left(), bounds.top(), 1, bounds.height(), HOVER_BORDER);
        GuiShapes.fillRect(
            matrices, bounds.right() - 1, bounds.top(), 1, bounds.height(), HOVER_BORDER
        );
        final float iconX =
            textX - CoordinateReadoutLayout.ICON_GAP - CoordinateReadoutLayout.ICON_SIZE;
        final float iconY = textY + (fontHeight - CoordinateReadoutLayout.ICON_SIZE) / 2f;
        draw.flushGui();
        final UiIcon icon = screen.uiTheme.icon(ICON);
        final UiTextureRegion region = icon.region();
        TextureBinds.bindTexture(screen.client(), region.texture());
        GuiShapes.drawTintedQuad(
            matrices, iconX, iconY,
            CoordinateReadoutLayout.ICON_SIZE, CoordinateReadoutLayout.ICON_SIZE,
            region.u0(), region.v0(), region.u1(), region.v1(), HOVER_BORDER
        );
        draw.drawTextWithShadow(screen.font(), text, textX, textY, FullscreenMapScreen.TEXT_COLOR);
    }

    /**
     * Draws the sharp-bordered panel behind the inline field. Called before the vanilla widget
     * pass so the field renders on top; the invalid red ring sits just outside the field's own
     * border so it stays visible around the widget.
     */
    void drawEditorPanel(final GuiDraw draw, final MapFrameContext frame) {
        if (!state.isEditing()) {
            return;
        }
        final MatrixStack matrices = draw.matrices();
        GuiShapes.fillRect(matrices, panelLeft, panelTop, panelWidth, panelHeight, PANEL_BACKDROP);
        GuiShapes.fillRect(matrices, panelLeft, panelTop, panelWidth, 1, PANEL_BORDER);
        GuiShapes.fillRect(
            matrices, panelLeft, panelTop + panelHeight - 1, panelWidth, 1, PANEL_BORDER
        );
        GuiShapes.fillRect(matrices, panelLeft, panelTop, 1, panelHeight, PANEL_BORDER);
        GuiShapes.fillRect(
            matrices, panelLeft + panelWidth - 1, panelTop, 1, panelHeight, PANEL_BORDER
        );
        final boolean invalid = state.isInvalid();
        final String caption =
            Texts.translatable(invalid ? INVALID_KEY : INPUT_HINT_KEY).getString();
        final int captionWidth = screen.font().getWidth(caption);
        final int captionX = panelLeft + Math.max(0, (panelWidth - captionWidth) / 2);
        final int captionY = panelTop + PANEL_PADDING;
        draw.drawTextWithShadow(
            screen.font(), caption, captionX, captionY,
            invalid ? INVALID_COLOR : HINT_COLOR
        );
        if (invalid) {
            final int ringLeft = fieldX - 1;
            final int ringTop = fieldY - 1;
            final int ringWidth = fieldWidth + 2;
            final int ringHeight = FIELD_HEIGHT + 2;
            GuiShapes.fillRect(matrices, ringLeft, ringTop, ringWidth, 1, INVALID_COLOR);
            GuiShapes.fillRect(
                matrices, ringLeft, ringTop + ringHeight - 1, ringWidth, 1, INVALID_COLOR
            );
            GuiShapes.fillRect(matrices, ringLeft, ringTop, 1, ringHeight, INVALID_COLOR);
            GuiShapes.fillRect(
                matrices, ringLeft + ringWidth - 1, ringTop, 1, ringHeight, INVALID_COLOR
            );
        }
    }

    static String hoverHintKey() {
        return HOVER_HINT_KEY;
    }

    /**
     * Opts out of the screen reveal's widget alpha and visibility gating: that pass would force
     * every text field visible during a transition frame, exposing the hidden inline editor.
     */
    private static final class CoordinateTextField extends TextFieldWidget implements SelfFadingWidget {
        CoordinateTextField(
            final TextRenderer renderer,
            final int x,
            final int y,
            final int width,
            final int height,
            final Text message
        ) {
            super(renderer, x, y, width, height, message);
        }
    }
}
