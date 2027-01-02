package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.annotation.Annotation;
import cn.net.rms.confluxmap.core.annotation.AnnotationDraft;
import cn.net.rms.confluxmap.core.annotation.AnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.AnnotationPersistence;
import cn.net.rms.confluxmap.core.annotation.AnnotationPoint;
import cn.net.rms.confluxmap.core.annotation.AnnotationProjection;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.annotation.AnnotationStyle;
import cn.net.rms.confluxmap.core.annotation.AnnotationTool;
import cn.net.rms.confluxmap.core.annotation.CircleAnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.FreehandAnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.LineAnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.RectangleAnnotationGeometry;
import cn.net.rms.confluxmap.core.annotation.RectangleSizeUnit;
import cn.net.rms.confluxmap.core.measure.MeasureFormat;
import cn.net.rms.confluxmap.core.measure.MeasurePath;
import cn.net.rms.confluxmap.core.measure.MeasureState;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.AnnotationRenderer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.*;

/**
 * The drawing-tool slice of the fullscreen map: annotation tools, the measure tool,
 * their toolbar and color menu, pointer gestures, and overlay drawing.
 */
final class MapAnnotationController {
    private static final int ANNOTATION_CONTROL_SIZE = 20;
    private static final int ANNOTATION_CONTROL_GAP = 3;
    private static final int ANNOTATION_MAX_ROWS = 4;
    private static final int ANNOTATION_COLOR_MENU_COLUMNS = 4;
    private static final long DOUBLE_CLICK_INTERVAL_MS = 350L;
    private static final UUID ANNOTATION_DRAFT_ID = new UUID(0L, 0L);
    private static final int[] ANNOTATION_COLORS = {
        0xFFE74C3C, 0xFFE67E22, 0xFFF1C40F, 0xFF2ECC71,
        0xFF1ABC9C, 0xFF3498DB, 0xFF9B59B6, 0xFFECF0F1
    };
    private static final double ANNOTATION_HIT_TOLERANCE_PX = 5.0;
    private static final Identifier ANNOTATION_SELECT_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_select.png"
    );
    private static final Identifier ANNOTATION_LINE_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_line.png"
    );
    private static final Identifier ANNOTATION_CIRCLE_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_circle.png"
    );
    private static final Identifier ANNOTATION_RECTANGLE_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_rectangle.png"
    );
    private static final Identifier ANNOTATION_FREEHAND_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_freehand.png"
    );
    private static final Identifier ANNOTATION_ERASER_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_eraser.png"
    );
    private static final Identifier ANNOTATION_PERSISTENCE_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_persistence.png"
    );
    private static final Identifier ANNOTATION_PERSISTENCE_TRANSIENT_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_persistence_transient.png"
    );
    private static final Identifier ANNOTATION_LABEL_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_label.png"
    );
    private static final Identifier ANNOTATION_UNDO_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_undo.png"
    );
    private static final Identifier ANNOTATION_REDO_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_redo.png"
    );
    private static final Identifier ANNOTATION_CLEAR_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_clear.png"
    );
    private static final Identifier MEASURE_ICON = Ids.of(
        "confluxmap", "textures/gui/measure.png"
    );
    /** Measure overlay: teal line reads over green/brown terrain without clashing with the amber annotation palette. */
    private static final int MEASURE_LINE_COLOR = 0xFF3FD1C7;
    private static final int MEASURE_PREVIEW_COLOR = 0x993FD1C7;
    private static final int MEASURE_VERTEX_COLOR = 0xFFFFFFFF;
    private static final int MEASURE_TOTAL_COLOR = 0xFFFFE066;
    private static final float MEASURE_STROKE_WIDTH = 2.0f;
    private static final float MEASURE_PREVIEW_STROKE_WIDTH = 1.5f;
    private static final float MEASURE_VERTEX_RADIUS = 3.0f;
    private static final double MEASURE_LABEL_OFFSET_PX = 9.0;

    private final FullscreenMapScreen screen;
    private final MeasureState measureState;

    MapAnnotationController(final FullscreenMapScreen screen, final MeasureState measureState) {
        this.screen = screen;
        this.measureState = measureState;
    }

    private final Map<AnnotationTool, ButtonWidget> annotationToolButtons = new EnumMap<>(AnnotationTool.class);
    private final Set<ButtonWidget> annotationColorMenuButtons = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<>()
    );
    private FullscreenMapScreen.MapIconButton annotationPersistenceButton;
    private FullscreenMapScreen.MapIconButton annotationEraserButton;
    private ButtonWidget annotationLabelButton;
    private ButtonWidget annotationUndoButton;
    private ButtonWidget annotationRedoButton;
    private ButtonWidget annotationClearButton;
    private ButtonWidget measureButton;
    private boolean annotationColorMenuOpen;
    private AnnotationTool annotationTool = AnnotationTool.SELECT;
    /** Exclusive with every {@link AnnotationTool}: while on, left-click places measure points instead of drawing. */
    private boolean measureMode;
    private AnnotationPersistence newAnnotationPersistence = AnnotationPersistence.PERSISTENT;
    private int newAnnotationColor = ANNOTATION_COLORS[5];
    private UUID selectedAnnotationId;
    private AnnotationDraft annotationDraft;
    private Annotation movingAnnotation;
    /** Rectangle being typed in the size form; null while that form is closed or its input invalid. */
    private RectangleAnnotationGeometry sizedRectanglePreview;
    /** The size the next size form opens with; one chunk until a typed rectangle is drawn. */
    private int lastRectangleWidth = 1;
    private int lastRectangleHeight = 1;
    private RectangleSizeUnit lastRectangleUnit = RectangleSizeUnit.CHUNKS;
    private boolean annotationPointerPress;
    private double annotationMoveDx;
    private double annotationMoveDz;
    private final Set<UUID> erasingAnnotationIds = new LinkedHashSet<>();
    private long lastEraserButtonClickMs = Long.MIN_VALUE;

    boolean isMeasureMode() {
        return measureMode;
    }

    /** True while a non-select drawing tool or the measure tool is active. */
    boolean isDrawingToolActive() {
        return measureMode || annotationTool != AnnotationTool.SELECT;
    }

    boolean isPointerDown() {
        return annotationPointerPress;
    }

    boolean isColorMenuOpen() {
        return annotationColorMenuOpen;
    }

    boolean ownsColorMenuWidget(final net.minecraft.client.gui.widget.ClickableWidget widget) {
        return annotationColorMenuButtons.contains(widget);
    }

    void closeColorMenu() {
        annotationColorMenuOpen = false;
    }

    void cancelPointer() {
        annotationPointerPress = false;
    }

    void clearControls() {
        screen.annotationTooltips.clear();
        annotationToolButtons.clear();
        annotationColorMenuButtons.clear();
        annotationPersistenceButton = null;
        annotationEraserButton = null;
        annotationLabelButton = null;
        annotationUndoButton = null;
        annotationRedoButton = null;
        annotationClearButton = null;
        measureButton = null;
        screen.annotationToolbarBounds = null;
        screen.annotationColorMenuBounds = null;
    }

    void resetForTargetChange() {
        annotationTool = AnnotationTool.SELECT;
        annotationDraft = null;
        movingAnnotation = null;
        selectedAnnotationId = null;
        annotationPointerPress = false;
        erasingAnnotationIds.clear();
    }

    boolean dragPointer(
        final double mouseX,
        final double mouseY,
        final double deltaX,
        final double deltaY
    ) {
        if (annotationTool == AnnotationTool.ERASER) {
            final AnnotationStore store = screen.viewAnnotationStore();
            if (store != null) {
                collectEraserStroke(store, mouseX, mouseY, deltaX, deltaY);
            }
        } else if (movingAnnotation != null) {
            final MapProjection.WorldPoint d = screen.currentFrameContext().projection()
                .screenPanToWorldDelta(mouseX - screen.leftPressX, mouseY - screen.leftPressY);
            annotationMoveDx = d.x();
            annotationMoveDz = d.z();
        } else if (annotationDraft != null) {
            annotationDraft.dragTo(annotationWorldPoint(mouseX, mouseY), screen.scale());
        }
        return true;
    }

    boolean placeMeasurePoint(final double mouseX, final double mouseY) {
        if (measureMode
            && !screen.isOverMapControls(mouseX, mouseY)
            && Math.hypot(mouseX - screen.leftPressX, mouseY - screen.leftPressY) < CLICK_DRAG_TOLERANCE_PX) {
            final AnnotationPoint raw = annotationWorldPoint(mouseX, mouseY);
            measurePath().add(new AnnotationPoint(
                Math.floor(raw.x()) + 0.5, Math.floor(raw.z()) + 0.5
            ));
            return true;
        }
        return false;
    }

        void rebuildAnnotationControls(final int desiredTop) {

        final int controlCount = AnnotationTool.values().length + 7;
        final int stride = ANNOTATION_CONTROL_SIZE + ANNOTATION_CONTROL_GAP;
        final int availableToolbarWidth = screen.width - MARGIN * 2 - CONTROL_GAP - CONTROL_SIZE;
        final int maxToolColumns = Math.max(
            1, (availableToolbarWidth + ANNOTATION_CONTROL_GAP) / stride
        );
        final int minimumRows = (controlCount + maxToolColumns - 1) / maxToolColumns;
        final int availableRows = Math.max(
            1, (screen.height - MARGIN - desiredTop + ANNOTATION_CONTROL_GAP) / stride
        );
        final int rows = Math.min(
            ANNOTATION_MAX_ROWS, Math.max(minimumRows, Math.min(ANNOTATION_MAX_ROWS, availableRows))
        );
        final int columns = (controlCount + rows - 1) / rows;
        final int toolGridWidth = columns * stride - ANNOTATION_CONTROL_GAP;
        final int toolGridHeight = Math.min(rows, controlCount) * stride - ANNOTATION_CONTROL_GAP;
        final int toolbarWidth = toolGridWidth;
        final int toolbarHeight = toolGridHeight;
        final boolean fitsBelowWaypoints = desiredTop + toolbarHeight <= screen.height - MARGIN;
        final int top = fitsBelowWaypoints
            ? desiredTop
            : Math.max(MARGIN, screen.height - MARGIN - toolbarHeight);
        // Anchored to the tool-group column, not to secondaryControlsX(): the drawing group is the
        // one group that puts nothing in that secondary column, so reserving it leaves a visibly
        // empty button-wide gap between the tool grid and the group buttons.
        final int left = fitsBelowWaypoints
            ? Math.max(MARGIN, screen.width - MARGIN - CONTROL_SIZE - CONTROL_GAP - toolbarWidth)
            : MARGIN;
        screen.annotationToolbarBounds = new AnnotationToolbarBounds(left, top, toolbarWidth, toolbarHeight);

        int index = 0;
        for (final AnnotationTool tool : AnnotationTool.values()) {
            final int buttonX = controlX(left, stride, rows, index);
            final int buttonY = controlY(top, stride, rows, index);
            final ButtonWidget button;
            if (tool == AnnotationTool.ERASER) {
                annotationEraserButton = screen.addWidget(screen.iconButton(
                    buttonX,
                    buttonY,
                    ANNOTATION_CONTROL_SIZE,
                    ANNOTATION_ERASER_ICON,
                    Texts.literal(""),
                    ignored -> selectAnnotationTool(tool)
                ));
                screen.annotationTooltips.put(annotationEraserButton, toolTooltip(tool));
                button = annotationEraserButton;
            } else {
                button = addAnnotationIconButton(
                    buttonX,
                    buttonY,
                    annotationToolIcon(tool),
                    toolTooltip(tool),
                    ignored -> selectAnnotationTool(tool)
                );
            }
            annotationToolButtons.put(tool, button);
            screen.trackExpansionButton(button);
            index++;
        }
        measureButton = addAnnotationIconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            MEASURE_ICON,
            "confluxmap.map.measure.tooltip",
            ignored -> selectMeasureTool()
        );
        screen.trackExpansionButton(measureButton);
        index++;
        screen.trackExpansionButton(addColorButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            selectedAnnotationColor(),
            true
        ));
        index++;
        annotationPersistenceButton = screen.addWidget(screen.iconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            ANNOTATION_CONTROL_SIZE,
            ANNOTATION_PERSISTENCE_ICON,
            Texts.literal(""),
            ignored -> toggleAnnotationPersistence()
        ));
        screen.annotationTooltips.put(
            annotationPersistenceButton, "confluxmap.map.annotation.persistence.tooltip"
        );
        screen.trackExpansionButton(annotationPersistenceButton);
        index++;
        annotationLabelButton = addAnnotationIconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            ANNOTATION_LABEL_ICON,
            "confluxmap.map.annotation.label.tooltip",
            ignored -> editSelectedAnnotationLabel()
        );
        screen.trackExpansionButton(annotationLabelButton);
        index++;
        annotationUndoButton = addAnnotationIconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            ANNOTATION_UNDO_ICON,
            "confluxmap.map.annotation.undo.tooltip",
            ignored -> undoAnnotationChange()
        );
        screen.trackExpansionButton(annotationUndoButton);
        index++;
        annotationRedoButton = addAnnotationIconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            ANNOTATION_REDO_ICON,
            "confluxmap.map.annotation.redo.tooltip",
            ignored -> redoAnnotationChange()
        );
        screen.trackExpansionButton(annotationRedoButton);
        index++;
        annotationClearButton = addAnnotationIconButton(
            controlX(left, stride, rows, index),
            controlY(top, stride, rows, index),
            ANNOTATION_CLEAR_ICON,
            "confluxmap.map.annotation.clear.tooltip",
            ignored -> clearCurrentDimensionAnnotations()
        );
        screen.trackExpansionButton(annotationClearButton);
        if (annotationColorMenuOpen) {
            rebuildAnnotationColorMenu();
        }
        refreshAnnotationControls();
    }

    private void rebuildAnnotationColorMenu() {
        final int stride = ANNOTATION_CONTROL_SIZE + ANNOTATION_CONTROL_GAP;
        final int rows = (ANNOTATION_COLORS.length + ANNOTATION_COLOR_MENU_COLUMNS - 1)
            / ANNOTATION_COLOR_MENU_COLUMNS;
        final int menuWidth = ANNOTATION_COLOR_MENU_COLUMNS * stride - ANNOTATION_CONTROL_GAP;
        final int menuHeight = rows * stride - ANNOTATION_CONTROL_GAP;
        final int leftCandidate = screen.annotationToolbarBounds.x() - ANNOTATION_CONTROL_GAP - menuWidth;
        final int rightCandidate = screen.annotationToolbarBounds.x()
            + screen.annotationToolbarBounds.width() + ANNOTATION_CONTROL_GAP;
        final int left = leftCandidate >= MARGIN
            ? leftCandidate
            : rightCandidate + menuWidth <= screen.width - MARGIN ? rightCandidate : MARGIN;
        final int top = Math.max(
            MARGIN, Math.min(screen.annotationToolbarBounds.y(), screen.height - MARGIN - menuHeight)
        );
        screen.annotationColorMenuBounds = new AnnotationToolbarBounds(left, top, menuWidth, menuHeight);
        for (int index = 0; index < ANNOTATION_COLORS.length; index++) {
            annotationColorMenuButtons.add(addColorButton(
                left + index % ANNOTATION_COLOR_MENU_COLUMNS * stride,
                top + index / ANNOTATION_COLOR_MENU_COLUMNS * stride,
                ANNOTATION_COLORS[index],
                false
            ));
        }
    }

    private static int controlX(final int left, final int stride, final int rows, final int index) {
        return left + index / rows * stride;
    }

    private static int controlY(final int top, final int stride, final int rows, final int index) {
        return top + index % rows * stride;
    }

    private ButtonWidget addAnnotationIconButton(
        final int x,
        final int y,
        final Identifier icon,
        final String tooltipKey,
        final ButtonWidget.PressAction action
    ) {
        final ButtonWidget button = screen.addWidget(screen.iconButton(
            x, y, ANNOTATION_CONTROL_SIZE, icon, Texts.translatable(tooltipKey), action
        ));
        screen.annotationTooltips.put(button, tooltipKey);
        return button;
    }

    /** Creates one color-swatch button; the toolbar tracks it, the color menu does not. */
    private ButtonWidget addColorButton(
        final int x,
        final int y,
        final int color,
        final boolean opensMenu
    ) {
        //#if MC>=260400
        //$$ final var button = screen.addWidget(new Button(
        //$$     x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
        //$$     ignored -> activateAnnotationColorButton(color, opensMenu), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void extractContents(final GuiGraphicsExtractor context) {
        //$$         if (screen.uiTheme.useVanillaButtonStyle()) {
        //$$             extractDefaultSprite(context);
        //$$         }
        //$$         renderAnnotationColorButton(GuiDraw.of(context), this, color, opensMenu, alpha);
        //$$     }
        //$$ });
        //#elseif MC>=260100
        //$$ final var button = screen.addWidget(new Button(
        //$$     x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
        //$$     ignored -> activateAnnotationColorButton(color, opensMenu), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void extractContents(
        //$$         final GuiGraphicsExtractor context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (screen.uiTheme.useVanillaButtonStyle()) {
        //$$             extractDefaultSprite(context);
        //$$         }
        //$$         renderAnnotationColorButton(GuiDraw.of(context), this, color, opensMenu, alpha);
        //$$     }
        //$$ });
        //#elseif MC>=12111
        //$$ final ButtonWidget button = screen.addWidget(new ButtonWidget(
        //$$     x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
        //$$     ignored -> activateAnnotationColorButton(color, opensMenu), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void drawIcon(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (screen.uiTheme.useVanillaButtonStyle()) {
        //$$             drawButton(context);
        //$$         }
        //$$         renderAnnotationColorButton(GuiDraw.of(context), this, color, opensMenu, alpha);
        //$$     }
        //$$ });
        //#elseif MC>=12002
        //$$ final ButtonWidget button = screen.addWidget(new ButtonWidget(
        //$$     x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
        //$$     ignored -> activateAnnotationColorButton(color, opensMenu), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void renderWidget(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (screen.uiTheme.useVanillaButtonStyle()) {
        //$$             super.renderWidget(context, mouseX, mouseY, delta);
        //$$         }
        //$$         renderAnnotationColorButton(GuiDraw.of(context), this, color, opensMenu, alpha);
        //$$     }
        //$$ });
        //#elseif MC>=12000
        //$$ final ButtonWidget button = screen.addWidget(new ButtonWidget(
        //$$     x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
        //$$     ignored -> activateAnnotationColorButton(color, opensMenu), narration -> narration.get()
        //$$ ) {
        //$$     @Override
        //$$     protected void renderButton(
        //$$         final DrawContext context,
        //$$         final int mouseX,
        //$$         final int mouseY,
        //$$         final float delta
        //$$     ) {
        //$$         if (screen.uiTheme.useVanillaButtonStyle()) {
        //$$             super.renderButton(context, mouseX, mouseY, delta);
        //$$         }
        //$$         renderAnnotationColorButton(GuiDraw.of(context), this, color, opensMenu, alpha);
        //$$     }
        //$$ });
        //#else
        final ButtonWidget button = screen.addWidget(new ButtonWidget(
            x, y, ANNOTATION_CONTROL_SIZE, ANNOTATION_CONTROL_SIZE, Texts.literal(""),
            ignored -> activateAnnotationColorButton(color, opensMenu)
        ) {
            @Override
            public void renderButton(
                final MatrixStack matrices,
                final int mouseX,
                final int mouseY,
                final float delta
            ) {
                if (screen.uiTheme.useVanillaButtonStyle()) {
                    super.renderButton(matrices, mouseX, mouseY, delta);
                }
                renderAnnotationColorButton(GuiDraw.of(matrices), this, color, opensMenu, alpha);
            }
        });
        //#endif
        screen.annotationTooltips.put(button, "confluxmap.map.annotation.color.tooltip");
        return button;
    }

    /**
     * Draws one color swatch. The custom fills scale by the widget alpha so the flight
     * fades the swatch like its vanilla-styled base; the shape layer folds a screen-level
     * reveal on top, and alpha is 1 outside reveals so colors stay exact.
     */
    private void renderAnnotationColorButton(
        final GuiDraw draw,
        final ButtonWidget button,
        final int color,
        final boolean opensMenu,
        final float alpha
    ) {
        final int x = Widgets.x(button);
        final int y = Widgets.y(button);
        final int displayedColor = opensMenu ? selectedAnnotationColor() : color;
        final int inset = screen.uiTheme.useVanillaButtonStyle() ? 3 : 0;
        final int swatchSize = button.getWidth() - inset * 2;
        GuiShapes.fillRect(
            draw.matrices(), x + inset, y + inset, swatchSize, swatchSize,
            Argb.scaleAlpha(displayedColor | 0xFF000000, alpha)
        );
        final boolean selected = opensMenu ? annotationColorMenuOpen : color == selectedAnnotationColor();
        final boolean focusedOrHovered = !screen.uiTheme.useVanillaButtonStyle()
            && Widgets.isHoveredOrFocused(button);
        if (selected || focusedOrHovered) {
            final int border = Argb.scaleAlpha(selected ? 0xFFFFFFFF : 0xCCFFFFFF, alpha);
            final int borderWidth = screen.uiTheme.useVanillaButtonStyle() ? 1 : (selected ? 2 : 1);
            GuiShapes.fillRect(
                draw.matrices(), x + inset, y + inset, swatchSize, borderWidth, border
            );
            GuiShapes.fillRect(
                draw.matrices(), x + inset, y + inset + swatchSize - borderWidth,
                swatchSize, borderWidth, border
            );
            GuiShapes.fillRect(
                draw.matrices(), x + inset, y + inset, borderWidth, swatchSize, border
            );
            GuiShapes.fillRect(
                draw.matrices(), x + inset + swatchSize - borderWidth, y + inset,
                borderWidth, swatchSize, border
            );
        }
    }

    private void refreshAnnotationControls() {
        for (final Map.Entry<AnnotationTool, ButtonWidget> entry : annotationToolButtons.entrySet()) {
            entry.getValue().active = true;
            if (entry.getValue() instanceof FullscreenMapScreen.MapIconButton iconButton) {
                iconButton.setSelected(entry.getKey() == annotationTool && !measureMode);
            }
        }
        if (measureButton instanceof FullscreenMapScreen.MapIconButton iconButton) {
            iconButton.setSelected(measureMode);
        }
        final boolean selected = selectedAnnotation().isPresent();
        if (annotationLabelButton != null) {
            annotationLabelButton.active = selected;
        }
        if (annotationPersistenceButton != null) {
            final boolean persistent =
                selectedAnnotationPersistence() == AnnotationPersistence.PERSISTENT;
            annotationPersistenceButton.setSelected(persistent);
            annotationPersistenceButton.setIcon(
                persistent ? ANNOTATION_PERSISTENCE_ICON : ANNOTATION_PERSISTENCE_TRANSIENT_ICON
            );
        }
        final AnnotationStore store = screen.viewAnnotationStore();
        if (annotationUndoButton != null) {
            annotationUndoButton.active = store != null && store.canUndo();
        }
        if (annotationRedoButton != null) {
            annotationRedoButton.active = store != null && store.canRedo();
        }
        if (annotationClearButton != null) {
            annotationClearButton.active = store != null
                && !store.list(screen.viewSession().dimension()).isEmpty();
        }
    }

    private static Identifier annotationToolIcon(final AnnotationTool tool) {
        return switch (tool) {
            case SELECT -> ANNOTATION_SELECT_ICON;
            case LINE -> ANNOTATION_LINE_ICON;
            case CIRCLE -> ANNOTATION_CIRCLE_ICON;
            case RECTANGLE -> ANNOTATION_RECTANGLE_ICON;
            case FREEHAND -> ANNOTATION_FREEHAND_ICON;
            case ERASER -> ANNOTATION_ERASER_ICON;
        };
    }

    private static String toolTooltip(final AnnotationTool tool) {
        return switch (tool) {
            case SELECT -> "confluxmap.map.annotation.select.tooltip";
            case LINE -> "confluxmap.map.annotation.line.tooltip";
            case CIRCLE -> "confluxmap.map.annotation.circle.tooltip";
            case RECTANGLE -> "confluxmap.map.annotation.rectangle.tooltip";
            case FREEHAND -> "confluxmap.map.annotation.freehand.tooltip";
            case ERASER -> "confluxmap.map.annotation.eraser.tooltip";
        };
    }

    private Optional<Annotation> selectedAnnotation() {
        final AnnotationStore store = screen.viewAnnotationStore();
        return store == null || selectedAnnotationId == null
            ? Optional.empty()
            : store.get(selectedAnnotationId);
    }

    private AnnotationPersistence selectedAnnotationPersistence() {
        return selectedAnnotation().map(Annotation::persistence).orElse(newAnnotationPersistence);
    }

    private int selectedAnnotationColor() {
        return selectedAnnotation().map(annotation -> annotation.style().colorArgb()).orElse(newAnnotationColor);
    }

    void selectAnnotationTool(final AnnotationTool tool) {
        final long now = Util.getMeasuringTimeMs();
        final boolean openEraserSettings = tool == AnnotationTool.ERASER
            && lastEraserButtonClickMs != Long.MIN_VALUE
            && now - lastEraserButtonClickMs <= DOUBLE_CLICK_INTERVAL_MS;
        lastEraserButtonClickMs = tool == AnnotationTool.ERASER ? now : Long.MIN_VALUE;
        measureMode = false;
        annotationTool = tool;
        annotationDraft = null;
        movingAnnotation = null;
        cancelPointer();
        erasingAnnotationIds.clear();
        annotationColorMenuOpen = false;
        screen.rebuildWaypointControls();
        if (openEraserSettings) {
            lastEraserButtonClickMs = Long.MIN_VALUE;
            screen.openChildScreen(new AnnotationEraserSettingsScreen(screen, screen.config));
        }
    }

    void selectMeasureTool() {
        measureMode = true;
        annotationTool = AnnotationTool.SELECT;
        annotationDraft = null;
        movingAnnotation = null;
        cancelPointer();
        erasingAnnotationIds.clear();
        annotationColorMenuOpen = false;
        screen.rebuildWaypointControls();
    }

    private void activateAnnotationColorButton(final int color, final boolean opensMenu) {
        if (opensMenu) {
            annotationColorMenuOpen = !annotationColorMenuOpen;
        } else {
            selectAnnotationColor(color);
            annotationColorMenuOpen = false;
        }
        screen.rebuildWaypointControls();
    }

    private void selectAnnotationColor(final int color) {
        newAnnotationColor = color;
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store != null) {
            selectedAnnotation().ifPresent(annotation -> store.update(
                annotation.withStyle(new AnnotationStyle(color))
            ));
        }
    }

    void undoAnnotationChange() {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store != null && store.undo()) {
            clearMissingSelection(store);
            refreshAnnotationControls();
        }
    }

    void redoAnnotationChange() {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store != null && store.redo()) {
            clearMissingSelection(store);
            refreshAnnotationControls();
        }
    }

    private void clearCurrentDimensionAnnotations() {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            return;
        }
        final List<UUID> ids = new ArrayList<>();
        for (final Annotation annotation : store.list(screen.viewSession().dimension())) {
            ids.add(annotation.id());
        }
        if (store.removeAll(ids) > 0) {
            clearMissingSelection(store);
            refreshAnnotationControls();
        }
    }

    private void clearMissingSelection(final AnnotationStore store) {
        if (selectedAnnotationId != null && store.get(selectedAnnotationId).isEmpty()) {
            selectedAnnotationId = null;
        }
    }

    private void toggleAnnotationPersistence() {
        final AnnotationPersistence next = selectedAnnotationPersistence() == AnnotationPersistence.PERSISTENT
            ? AnnotationPersistence.TRANSIENT
            : AnnotationPersistence.PERSISTENT;
        final AnnotationStore store = screen.viewAnnotationStore();
        final Optional<Annotation> selected = selectedAnnotation();
        if (store != null && selected.isPresent()) {
            store.update(selected.get().withPersistence(next));
        } else {
            newAnnotationPersistence = next;
        }
        refreshAnnotationControls();
    }

    private void editSelectedAnnotationLabel() {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            return;
        }
        selectedAnnotation().ifPresent(annotation -> screen.openChildScreen(
            new AnnotationLabelScreen(screen, store, annotation)
        ));
    }
    boolean beginAnnotationPointer(final double mouseX, final double mouseY) {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            return false;
        }
        final AnnotationPoint worldPoint = annotationWorldPoint(mouseX, mouseY);
        if (annotationTool == AnnotationTool.SELECT) {
            final Optional<Annotation> hit = store.hit(
                screen.viewSession().dimension(), worldPoint, ANNOTATION_HIT_TOLERANCE_PX * screen.scale()
            );
            if (hit.isEmpty()) {
                selectedAnnotationId = null;
                refreshAnnotationControls();
                return false;
            }
            selectedAnnotationId = hit.get().id();
            movingAnnotation = hit.get();
            annotationMoveDx = 0.0;
            annotationMoveDz = 0.0;
            annotationPointerPress = true;
            screen.leftPressX = mouseX;
            screen.leftPressY = mouseY;
            screen.mapPointerPress = false;
            refreshAnnotationControls();
            return true;
        }
        if (annotationTool == AnnotationTool.ERASER) {
            annotationPointerPress = true;
            annotationDraft = null;
            movingAnnotation = null;
            erasingAnnotationIds.clear();
            collectEraserHits(store, worldPoint);
            screen.mapPointerPress = false;
            return true;
        }
        annotationDraft = new AnnotationDraft(annotationTool, worldPoint);
        annotationPointerPress = true;
        movingAnnotation = null;
        screen.leftPressX = mouseX;
        screen.leftPressY = mouseY;
        screen.mapPointerPress = false;
        return true;
    }

    private void collectEraserHits(
        final AnnotationStore store,
        final AnnotationPoint worldPoint
    ) {
        final double radius = screen.config.annotationEraserSize / 2.0 * screen.scale();
        for (final Annotation annotation : store.hits(
            screen.viewSession().dimension(), worldPoint, radius
        )) {
            erasingAnnotationIds.add(annotation.id());
        }
    }

    private void collectEraserStroke(
        final AnnotationStore store,
        final double mouseX,
        final double mouseY,
        final double deltaX,
        final double deltaY
    ) {
        final double distance = Math.hypot(deltaX, deltaY);
        final double sampleSpacing = Math.max(1.0, screen.config.annotationEraserSize / 4.0);
        final int samples = Math.max(1, (int) Math.ceil(distance / sampleSpacing));
        for (int index = 0; index <= samples; index++) {
            final double progress = index / (double) samples;
            collectEraserHits(store, annotationWorldPoint(
                mouseX - deltaX + deltaX * progress,
                mouseY - deltaY + deltaY * progress
            ));
        }
    }

    private AnnotationPoint annotationWorldPoint(final double mouseX, final double mouseY) {
        final MapProjection.WorldPoint wp = screen.screenToWorld(mouseX, mouseY);
        return new AnnotationPoint(wp.x(), wp.z());
    }

    private static AnnotationPoint annotationWorldPoint(
        final double mouseX,
        final double mouseY,
        final MapFrameContext frame
    ) {
        final var cursor = frame.cursorWorld(mouseX, mouseY);
        return new AnnotationPoint(cursor.x(), cursor.z());
    }

    private MeasurePath measurePath() {
        final SessionGuard.Session session = screen.viewSession();
        return measureState.path(session.world(), session.dimension());
    }

    /** Right-click contract of the measure tool: undo the newest point, exit once the path is empty. */
    void undoMeasurePoint() {
        if (!measurePath().undo()) {
            selectAnnotationTool(AnnotationTool.SELECT);
        }
    }
    void commitAnnotationPointer(final double mouseX, final double mouseY) {
        cancelPointer();
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            movingAnnotation = null;
            annotationDraft = null;
            erasingAnnotationIds.clear();
            return;
        }
        if (annotationTool == AnnotationTool.ERASER) {
            collectEraserHits(store, annotationWorldPoint(mouseX, mouseY));
            if (store.removeAll(erasingAnnotationIds) > 0) {
                if (selectedAnnotationId != null && erasingAnnotationIds.contains(selectedAnnotationId)) {
                    selectedAnnotationId = null;
                }
                refreshAnnotationControls();
            }
            erasingAnnotationIds.clear();
            return;
        }
        if (movingAnnotation != null) {
            if (annotationMoveDx != 0.0 || annotationMoveDz != 0.0) {
                store.update(movingAnnotation.withGeometry(
                    movingAnnotation.geometry().translate(annotationMoveDx, annotationMoveDz)
                ));
            }
            movingAnnotation = null;
            annotationMoveDx = 0.0;
            annotationMoveDz = 0.0;
            return;
        }
        if (annotationDraft != null) {
            annotationDraft.dragTo(annotationWorldPoint(mouseX, mouseY), screen.scale());
            final Optional<AnnotationGeometry> geometry = annotationDraft.geometry(screen.scale(), true);
            annotationDraft = null;
            if (geometry.isPresent()) {
                createAnnotation(geometry.get());
            } else if (annotationTool == AnnotationTool.RECTANGLE
                && Math.hypot(mouseX - screen.leftPressX, mouseY - screen.leftPressY) < CLICK_DRAG_TOLERANCE_PX) {
                // Too small to draw and never dragged: a click, which asks for a size instead.
                openRectangleSizeDialog(annotationWorldPoint(screen.leftPressX, screen.leftPressY));
            }
        }
    }

    private void createAnnotation(final AnnotationGeometry geometry) {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            return;
        }
        final Annotation created = new Annotation(
            UUID.randomUUID(),
            screen.viewSession().dimension(),
            geometry,
            new AnnotationStyle(newAnnotationColor),
            "",
            newAnnotationPersistence,
            System.currentTimeMillis()
        );
        if (store.add(created)) {
            selectedAnnotationId = created.id();
            refreshAnnotationControls();
        }
    }

    /**
     * The click that opened the size form anchors its rectangle; the form drives the result
     * through the two methods below.
     */
    private void openRectangleSizeDialog(final AnnotationPoint anchor) {
        screen.openChildScreen(new AnnotationRectangleSizeScreen(
            screen, anchor, screen.leftPressY, lastRectangleWidth, lastRectangleHeight, lastRectangleUnit
        ));
    }

    /** Live outline from the size form: null once the form closes or its input turns invalid. */
    void previewSizedRectangle(final RectangleAnnotationGeometry geometry) {
        sizedRectanglePreview = geometry;
    }

    /** Draws the form's rectangle and keeps its size, so the next form opens with the same numbers. */
    void commitSizedRectangle(
        final RectangleAnnotationGeometry geometry,
        final int widthCells,
        final int heightCells,
        final RectangleSizeUnit unit
    ) {
        sizedRectanglePreview = null;
        lastRectangleWidth = widthCells;
        lastRectangleHeight = heightCells;
        lastRectangleUnit = unit;
        createAnnotation(geometry);
    }

    void drawAnnotations(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        final AnnotationStore store = screen.viewAnnotationStore();
        if (store == null) {
            return;
        }
        final List<Annotation> visible = new ArrayList<>(store.list(screen.viewSession().dimension()));
        visible.removeIf(annotation -> erasingAnnotationIds.contains(annotation.id()));
        if (movingAnnotation != null) {
            for (int index = 0; index < visible.size(); index++) {
                if (visible.get(index).id().equals(movingAnnotation.id())) {
                    visible.set(index, movingAnnotation.withGeometry(
                        movingAnnotation.geometry().translate(annotationMoveDx, annotationMoveDz)
                    ));
                    break;
                }
            }
        }
        if (annotationDraft != null) {
            annotationDraft.geometry(frame.scale(), false)
                .ifPresent(geometry -> visible.add(draftAnnotation(geometry)));
        }
        if (sizedRectanglePreview != null) {
            visible.add(draftAnnotation(sizedRectanglePreview));
        }
        // A shape still being drawn or typed takes the highlight from the selection.
        final UUID highlighted = annotationDraft == null && sizedRectanglePreview == null
            ? selectedAnnotationId : ANNOTATION_DRAFT_ID;
        if (frame.projection().isOblique()) {
            drawObliqueAnnotations(draw, visible, highlighted, frame);
        } else {
            final AnnotationProjection projection = new AnnotationProjection(
                frame.centerX(),
                frame.centerZ(),
                frame.viewportWidth() / 2.0,
                frame.viewportHeight() / 2.0,
                frame.scale(),
                0.0,
                frame.viewportWidth(),
                frame.viewportHeight()
            );
            AnnotationRenderer.drawGeometry(draw.matrices(), visible, projection, highlighted);
            AnnotationRenderer.drawLabels(
                draw,
                screen.font(),
                visible,
                projection,
                0,
                0,
                frame.viewportWidth(),
                frame.viewportHeight(),
                AnnotationRenderer.ClipShape.RECTANGLE
            );
        }
        if (annotationTool == AnnotationTool.ERASER
            && !screen.locationMenu.isOpen()
            && !screen.isOverMapControls(mouseX, mouseY)) {
            GuiShapes.drawRing(
                draw.matrices(),
                mouseX,
                mouseY,
                screen.config.annotationEraserSize / 2.0f,
                1.5f,
                0xE6FFFFFF
            );
        }
    }

    /** An unstored shape: the draft id is what the callers highlight. */
    private Annotation draftAnnotation(final AnnotationGeometry geometry) {
        return new Annotation(
            ANNOTATION_DRAFT_ID,
            screen.viewSession().dimension(),
            geometry,
            new AnnotationStyle(newAnnotationColor),
            "",
            newAnnotationPersistence,
            System.currentTimeMillis()
        );
    }

    /**
     * Measure overlay: committed points and segments stay visible for the viewed dimension even
     * after the tool is deselected, so a finished measurement keeps reading until cleared.
     */
    void drawMeasureOverlay(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        final MeasurePath path = measurePath();
        if (!measureMode && path.isEmpty()) {
            return;
        }
        final MatrixStack matrices = draw.matrices();
        final MapProjection mapProj = frame.projection();
        final List<AnnotationPoint> points = path.points();
        final AnnotationProjection.ScreenPoint[] projectedPoints =
            new AnnotationProjection.ScreenPoint[points.size()];
        for (int i = 0; i < points.size(); i++) {
            projectedPoints[i] = projectObliqueAnnotationPoint(mapProj, frame, points.get(i));
        }
        for (int index = 1; index < points.size(); index++) {
            final AnnotationPoint a = points.get(index - 1);
            final AnnotationPoint b = points.get(index);
            final AnnotationProjection.ScreenPoint start = projectedPoints[index - 1];
            final AnnotationProjection.ScreenPoint end = projectedPoints[index];
            if (mapProj.isOblique()) {
                strokeDrapedSegment(
                    matrices, frame, a.x(), a.z(), b.x(), b.z(),
                    MEASURE_STROKE_WIDTH, MEASURE_LINE_COLOR
                );
            } else {
                AnnotationRenderer.stroke(
                    matrices, start, end, MEASURE_STROKE_WIDTH, MEASURE_LINE_COLOR
                );
            }
            drawMeasureSegmentLabel(
                draw, start, end, measureDistanceText(path.segmentLength(index - 1)), frame
            );
        }
        for (int i = 0; i < projectedPoints.length; i++) {
            final AnnotationProjection.ScreenPoint at = projectedPoints[i];
            GuiShapes.fillBeveledDiamond(
                matrices, (float) at.x(), (float) at.y(), MEASURE_VERTEX_RADIUS, MEASURE_VERTEX_COLOR
            );
        }
        if (points.size() >= 2) {
            final AnnotationProjection.ScreenPoint last = projectedPoints[projectedPoints.length - 1];
            drawMeasureLabel(
                draw,
                last.x(),
                last.y() - MEASURE_VERTEX_RADIUS - 2.0,
                Texts.translatable(
                    "confluxmap.map.measure.total", measureDistanceText(path.totalLength())
                ).getString(),
                MEASURE_TOTAL_COLOR,
                frame
            );
        }
        final boolean cursorOnMap = !screen.locationMenu.isOpen() && !screen.isOverMapControls(mouseX, mouseY);
        if (measureMode && !path.isEmpty() && cursorOnMap && !screen.exportControls.selecting()) {
            final AnnotationPoint raw = annotationWorldPoint(mouseX, mouseY, frame);
            final AnnotationPoint snapped = new AnnotationPoint(
                Math.floor(raw.x()) + 0.5, Math.floor(raw.z()) + 0.5
            );
            final AnnotationPoint prev = points.get(points.size() - 1);
            final AnnotationProjection.ScreenPoint from =
                projectObliqueAnnotationPoint(mapProj, frame, prev);
            final AnnotationProjection.ScreenPoint to =
                projectObliqueAnnotationPoint(mapProj, frame, snapped);
            if (mapProj.isOblique()) {
                strokeDrapedSegment(
                    matrices, frame, prev.x(), prev.z(), snapped.x(), snapped.z(),
                    MEASURE_PREVIEW_STROKE_WIDTH, MEASURE_PREVIEW_COLOR
                );
            } else {
                AnnotationRenderer.stroke(
                    matrices, from, to, MEASURE_PREVIEW_STROKE_WIDTH, MEASURE_PREVIEW_COLOR
                );
            }
            drawMeasureSegmentLabel(
                draw, from, to,
                measureDistanceText(MeasurePath.distance(prev, snapped)),
                frame
            );
        }
        if (measureMode && !screen.exportControls.selecting()) {
            final String hint = Texts.translatable("confluxmap.map.measure.hint").getString();
            final int hintWidth = screen.font().getWidth(hint);
            draw.drawTextWithShadow(
                screen.font(),
                hint,
                frame.viewportWidth() / 2f - hintWidth / 2f,
                frame.viewportHeight() - MARGIN - 12 - screen.font().fontHeight,
                TEXT_COLOR
            );
        }
    }

    private static AnnotationProjection.ScreenPoint projectObliqueAnnotationPoint(
        final MapProjection mapProj,
        final MapFrameContext frame,
        final AnnotationPoint pt
    ) {
        final double y = mapProj.isOblique()
            ? frame.groundYOrRef(pt.x(), pt.z())
            : mapProj.centerY();
        final MapProjection.ScreenPoint sp = mapProj.project(pt.x(), y, pt.z());
        return new AnnotationProjection.ScreenPoint(sp.x(), sp.y());
    }

    private void drawObliqueAnnotations(
        final GuiDraw draw,
        final List<Annotation> annotations,
        final UUID selectedId,
        final MapFrameContext frame
    ) {
        final MapProjection mapProj = frame.projection();
        final MapProjection.WorldBlockBounds wb = mapProj.visibleWorldBlockBounds(-64, 384);
        final double cullMargin = Math.max(16.0, frame.scale() * 24.0);
        final MatrixStack matrices = draw.matrices();
        final float baseWidth = (float) AnnotationStyle.STROKE_WIDTH_PX;
        for (final Annotation annotation : annotations) {
            if (!annotation.geometry().bounds().intersects(
                wb.minX(), wb.minZ(), wb.maxX(), wb.maxZ(), cullMargin
            )) {
                continue;
            }
            if (annotation.id().equals(selectedId)) {
                drawObliqueGeometry(
                    matrices, frame, annotation.geometry(), 4.0f, 0xE6FFFFFF
                );
            }
            drawObliqueGeometry(
                matrices, frame, annotation.geometry(), baseWidth,
                annotation.style().colorArgb()
            );
        }
        for (final Annotation annotation : annotations) {
            if (annotation.label().isEmpty()
                || !annotation.geometry().bounds().intersects(
                    wb.minX(), wb.minZ(), wb.maxX(), wb.maxZ(), cullMargin
                )) {
                continue;
            }
            final AnnotationPoint center = annotation.geometry().bounds().center();
            final AnnotationProjection.ScreenPoint anchor =
                projectObliqueAnnotationPoint(mapProj, frame, center);
            final int textWidth = screen.font().getWidth(annotation.label());
            final double left = anchor.x() - textWidth / 2.0;
            final double top = anchor.y() - screen.font().fontHeight / 2.0;
            if (left < 0 || top < 0
                || left + textWidth > frame.viewportWidth()
                || top + screen.font().fontHeight > frame.viewportHeight()) {
                continue;
            }
            draw.drawTextWithShadow(
                screen.font(),
                annotation.label(),
                (float) left,
                (float) top,
                annotation.style().colorArgb() | 0xFF000000
            );
        }
    }

    private void drawObliqueGeometry(
        final MatrixStack matrices,
        final MapFrameContext frame,
        final AnnotationGeometry geometry,
        final float strokeWidth,
        final int color
    ) {
        final MapProjection mapProj = frame.projection();
        if (geometry instanceof final LineAnnotationGeometry line) {
            strokeDrapedSegment(
                matrices, frame,
                line.start().x(), line.start().z(), line.end().x(), line.end().z(),
                strokeWidth, color
            );
        } else if (geometry instanceof final RectangleAnnotationGeometry rect) {
            final AnnotationPoint min = rect.min();
            final AnnotationPoint max = rect.max();
            strokeDrapedSegment(
                matrices, frame, min.x(), min.z(), max.x(), min.z(), strokeWidth, color
            );
            strokeDrapedSegment(
                matrices, frame, max.x(), min.z(), max.x(), max.z(), strokeWidth, color
            );
            strokeDrapedSegment(
                matrices, frame, max.x(), max.z(), min.x(), max.z(), strokeWidth, color
            );
            strokeDrapedSegment(
                matrices, frame, min.x(), max.z(), min.x(), min.z(), strokeWidth, color
            );
        } else if (geometry instanceof final CircleAnnotationGeometry circle) {
            final double r = circle.radius();
            if (r <= 0.0) {
                return;
            }
            final int segs = Math.max(24, Math.min(72, (int) Math.ceil(2.0 * Math.PI * r / 8.0)));
            AnnotationProjection.ScreenPoint prev = null;
            for (int i = 0; i <= segs; i++) {
                final double ang = (Math.PI * 2.0 * i) / segs;
                final double wx = circle.center().x() + Math.cos(ang) * r;
                final double wz = circle.center().z() + Math.sin(ang) * r;
                final MapProjection.ScreenPoint sp = mapProj.project(
                    wx, frame.groundYOrRef(wx, wz), wz
                );
                final AnnotationProjection.ScreenPoint cur =
                    new AnnotationProjection.ScreenPoint(sp.x(), sp.y());
                if (prev != null) {
                    AnnotationRenderer.stroke(matrices, prev, cur, strokeWidth, color);
                }
                prev = cur;
            }
        } else if (geometry instanceof final FreehandAnnotationGeometry freehand) {
            final List<AnnotationPoint> pts = freehand.points();
            for (int i = 1; i < pts.size(); i++) {
                strokeDrapedSegment(
                    matrices, frame,
                    pts.get(i - 1).x(), pts.get(i - 1).z(),
                    pts.get(i).x(), pts.get(i).z(),
                    strokeWidth, color
                );
            }
        }
    }

    private void strokeDrapedSegment(
        final MatrixStack matrices,
        final MapFrameContext frame,
        final double x0,
        final double z0,
        final double x1,
        final double z1,
        final float strokeWidth,
        final int color
    ) {
        final List<MapProjection.ScreenPoint> pts = frame.projection().projectGroundSegment(
            x0, z0, x1, z1, 8.0, frame::groundYOrRef
        );
        for (int i = 1; i < pts.size(); i++) {
            final MapProjection.ScreenPoint a = pts.get(i - 1);
            final MapProjection.ScreenPoint b = pts.get(i);
            AnnotationRenderer.stroke(
                matrices,
                new AnnotationProjection.ScreenPoint(a.x(), a.y()),
                new AnnotationProjection.ScreenPoint(b.x(), b.y()),
                strokeWidth,
                color
            );
        }
    }

    private static String measureDistanceText(final double blocks) {
        return Texts.translatable("confluxmap.map.measure.segment", MeasureFormat.blocks(blocks)).getString();
    }

    private void drawMeasureSegmentLabel(
        final GuiDraw draw,
        final AnnotationProjection.ScreenPoint start,
        final AnnotationProjection.ScreenPoint end,
        final String text,
        final MapFrameContext frame
    ) {
        final double dx = end.x() - start.x();
        final double dy = end.y() - start.y();
        final double length = Math.hypot(dx, dy);
        if (length == 0.0) {
            return;
        }
        final double perpendicularX = -dy / length;
        final double perpendicularY = dx / length;
        // Always lift the label to the segment's upper side so it stays over the map.
        final double side = perpendicularY > 0.0 ? -1.0 : 1.0;
        drawMeasureLabel(
            draw,
            (start.x() + end.x()) / 2.0 + perpendicularX * side * MEASURE_LABEL_OFFSET_PX,
            (start.y() + end.y()) / 2.0 + perpendicularY * side * MEASURE_LABEL_OFFSET_PX,
            text,
            0xFFFFFFFF,
            frame
        );
    }

    private void drawMeasureLabel(
        final GuiDraw draw,
        final double x,
        final double y,
        final String text,
        final int color,
        final MapFrameContext frame
    ) {
        final int textWidth = screen.font().getWidth(text);
        final float left = (float) (x - textWidth / 2.0);
        final float top = (float) (y - screen.font().fontHeight / 2.0);
        if (left < 0.0f || top < 0.0f
            || left + textWidth > frame.viewportWidth()
            || top + screen.font().fontHeight > frame.viewportHeight()) {
            return;
        }
        if (screen.mapOverlayIntersectsUi(
            left - 1.0f, top - 1.0f,
            left + textWidth + 1.0f, top + screen.font().fontHeight + 1.0f
        )) {
            return;
        }
        draw.drawTextWithShadow(screen.font(), text, left, top, color);
    }
    Text hoveredAnnotationTooltip() {
        for (final Map.Entry<ButtonWidget, String> entry : screen.annotationTooltips.entrySet()) {
            if (!Widgets.isHoveredOrFocused(entry.getKey())) {
                continue;
            }
            if (entry.getKey() == annotationPersistenceButton) {
                return Texts.translatable(
                    entry.getValue(),
                    Texts.translatable(
                        selectedAnnotationPersistence() == AnnotationPersistence.PERSISTENT
                            ? "confluxmap.map.annotation.persistent"
                            : "confluxmap.map.annotation.transient"
                    ).getString()
                );
            }
            if (entry.getKey() == annotationEraserButton) {
                return Texts.translatable(entry.getValue(), screen.config.annotationEraserSize);
            }
            if (entry.getKey() == screen.clientWorldButton) {
                return Texts.translatable(
                    entry.getValue(),
                    screen.clientMultiworld.currentProfile()
                        .map(ClientWorldProfile::displayName)
                        .orElse("?")
                );
            }
            return Texts.translatable(entry.getValue());
        }
        return null;
    }
}
