package cn.net.rms.confluxmap.compat;

import cn.net.rms.confluxmap.mc.ui.widget.ConfluxTextButton;
import java.util.function.Consumer;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/** Small construction and layout seam for widget API changes across Minecraft versions. */
public final class Widgets {
    private Widgets() {
    }

    public static ButtonWidget button(
        final int x,
        final int y,
        final int width,
        final int height,
        final Text message,
        final ButtonWidget.PressAction onPress
    ) {
        return new ConfluxTextButton(x, y, width, height, message, onPress);
    }

    public static int x(final ClickableWidget widget) {
        //#if MC>=11904
        //$$ return widget.getX();
        //#else
        return widget.x;
        //#endif
    }

    public static int y(final ClickableWidget widget) {
        //#if MC>=11904
        //$$ return widget.getY();
        //#else
        return widget.y;
        //#endif
    }

    public static void setX(final ClickableWidget widget, final int x) {
        //#if MC>=11904
        //$$ widget.setX(x);
        //#else
        widget.x = x;
        //#endif
    }

    public static void setY(final ClickableWidget widget, final int y) {
        //#if MC>=11904
        //$$ widget.setY(y);
        //#else
        widget.y = y;
        //#endif
    }

    public static boolean isVisible(final ClickableWidget widget) {
        //#if MC>=260400
        //$$ return widget.isVisible();
        //#else
        return widget.visible;
        //#endif
    }

    public static void setVisible(final ClickableWidget widget, final boolean visible) {
        //#if MC>=260400
        //$$ widget.setVisible(visible);
        //#else
        widget.visible = visible;
        //#endif
    }

    /**
     * Whether the widget is hovered or keyboard-focused.
     *
     * <p>In 1.17.1 Yarn {@code ClickableWidget#isHovered()} ({@code method_25367}) already returns
     * {@code hovered || focused} and remaps to Mojang's {@code isHoveredOrFocused()} through 26.3;
     * 26.4 removed that composite method, so this seam composes {@code isHovered() || isFocused()}
     * directly on 26.4+.
     */
    public static boolean isHoveredOrFocused(final ClickableWidget widget) {
        //#if MC>=260400
        //$$ return widget.isHovered() || widget.isFocused();
        //#else
        return widget.isHovered();
        //#endif
    }

    public static void tick(final TextFieldWidget field) {
        //#if MC<11904
        field.tick();
        //#endif
    }

    public static void setText(final TextFieldWidget field, final String text) {
        //#if MC>=260100
        //$$ field.setValue(text);
        //#else
        field.setText(text);
        //#endif
    }

    public static String text(final TextFieldWidget field) {
        //#if MC>=260100
        //$$ return field.getValue();
        //#else
        return field.getText();
        //#endif
    }

    public static void setChangedListener(
        final TextFieldWidget field,
        final Consumer<String> listener
    ) {
        //#if MC>=260100
        //$$ field.setResponder(listener);
        //#else
        field.setChangedListener(listener);
        //#endif
    }

    /** Selects the whole text: gaining focus alone selects nothing, so typing would append instead. */
    public static void selectAll(final TextFieldWidget field) {
        final int end = text(field).length();
        //#if MC>=260100
        //$$ field.setCursorPosition(end);
        //$$ field.setHighlightPos(0);
        //#else
        field.setSelectionStart(end);
        field.setSelectionEnd(0);
        //#endif
    }

    public static void unfocus(final TextFieldWidget field) {
        //#if MC<11904
        field.setTextFieldFocused(false);
        //#endif
    }

    public static void unfocus(final ClickableWidget widget) {
        //#if MC<11904
        if (widget instanceof TextFieldWidget field) {
            field.setTextFieldFocused(false);
        } else if (widget instanceof ConfluxTextButton button) {
            button.clearFocusCompat();
        } else if (widget.isFocused() && widget.active && isVisible(widget)) {
            widget.changeFocus(false);
        }
        //#endif
    }
}
