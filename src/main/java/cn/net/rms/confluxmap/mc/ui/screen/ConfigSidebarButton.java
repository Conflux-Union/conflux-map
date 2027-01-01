package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.widget.ConfluxTextButton;
import net.minecraft.client.font.TextRenderer;

/**
 * Left-sidebar row in the shared Conflux button palette: sharp rectangular body, 1px
 * hairline border, dark semi-transparent fill, and a crisp 2px left accent bar on the
 * selected row instead of the old top-tab label brackets. Second-level section rows use
 * the same paint at a slightly more compact height, muted text, and a subtle 1px vertical
 * guide line in the indent gutter so their hierarchy under the parent category reads
 * without any rounded corners. Under the vanilla button theme the base class draws the
 * bracketed widget message, so the selected row stays legible there too.
 */
final class ConfigSidebarButton extends ConfluxTextButton {
    private static final int ACCENT_WIDTH = 2;
    private static final int BADGE_RIGHT = 6;
    private static final int BADGE_GAP = 4;
    private static final int GUIDE_OFFSET = 6;
    private static final int BACKGROUND = 0xE0181818;
    private static final int HOVER_BACKGROUND = 0xF02A2A2A;
    private static final int BORDER = 0xFF8A8A8A;
    private static final int SUB_BORDER = 0xFF5A5A5A;
    private static final int HOVER_BORDER = 0xFFFFFFFF;
    private static final int GUIDE_COLOR = 0xFF4A4A4A;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int SUB_TEXT = 0xFFC0C0C0;
    private static final int DIM_TEXT = 0xFF777777;
    private static final int BADGE_TEXT = 0xFFA0A0A0;
    private static final int ACCENT = 0xFFFFFFFF;

    private final TextRenderer textRenderer;
    /**
     * Plain label text: a button subclass cannot name the text type directly on 26.1+,
     * where {@code ButtonWidget} inherits a nested {@code Text} member that shadows it.
     */
    private final String label;
    private final boolean section;
    private boolean selected;
    private boolean dimmed;
    private String badge = "";

    ConfigSidebarButton(
        final TextRenderer textRenderer,
        final int x,
        final int y,
        final int width,
        final int height,
        final String label,
        final PressAction onPress
    ) {
        this(textRenderer, x, y, width, height, label, false, onPress);
    }

    ConfigSidebarButton(
        final TextRenderer textRenderer,
        final int x,
        final int y,
        final int width,
        final int height,
        final String label,
        final boolean section,
        final PressAction onPress
    ) {
        super(x, y, width, height, Texts.literal(label), onPress);
        this.textRenderer = textRenderer;
        this.label = label;
        this.section = section;
    }

    void setSelected(final boolean selected) {
        if (this.selected == selected) {
            return;
        }
        this.selected = selected;
        setMessage(Texts.literal(selected ? "[" + label + "]" : label));
    }

    void setBadge(final String badge) {
        this.badge = badge == null ? "" : badge;
    }

    void setDimmed(final boolean dimmed) {
        this.dimmed = dimmed;
    }

    @Override
    protected void drawContents(final GuiDraw draw) {
        final int x = Widgets.x(this);
        final int y = Widgets.y(this);
        final int right = x + getWidth();
        final int bottom = y + getHeight();
        final boolean highlighted = active && Widgets.isHoveredOrFocused(this);
        final int background = selected || highlighted ? HOVER_BACKGROUND : BACKGROUND;
        final int border = highlighted ? HOVER_BORDER : section ? SUB_BORDER : BORDER;
        if (section) {
            // 1px vertical guide in the indent gutter, linking the child to its parent.
            final int guideX = x - GUIDE_OFFSET;
            draw.fill(guideX, y, guideX + 1, bottom, GUIDE_COLOR);
        }
        draw.fill(x, y, right, bottom, background);
        draw.fill(x, y, right, y + 1, border);
        draw.fill(x, bottom - 1, right, bottom, border);
        draw.fill(x, y, x + 1, bottom, border);
        draw.fill(right - 1, y, right, bottom, border);
        if (selected) {
            draw.fill(x, y, x + ACCENT_WIDTH, bottom, ACCENT);
        }

        final int textColor = dimmed ? DIM_TEXT
            : selected || highlighted || !section ? TEXT : SUB_TEXT;
        final int textY = y + (getHeight() - textRenderer.fontHeight) / 2;
        int textRight = right - BADGE_RIGHT;
        if (!badge.isEmpty()) {
            final int badgeWidth = textRenderer.getWidth(badge);
            final int badgeX = right - BADGE_RIGHT - badgeWidth;
            draw.drawTextWithShadow(
                textRenderer, badge, badgeX, textY, dimmed ? DIM_TEXT : BADGE_TEXT
            );
            textRight = badgeX - BADGE_GAP;
        }
        final int labelWidth = Math.max(0, textRight - (x + ConfigSidebarLayout.SIDEBAR_LABEL_INSET));
        final String fitted = fitLabel(label, labelWidth);
        draw.drawTextWithShadow(
            textRenderer, fitted, x + ConfigSidebarLayout.SIDEBAR_LABEL_INSET, textY, textColor
        );
    }

    private String fitLabel(final String text, final int maxWidth) {
        if (maxWidth <= 0) {
            return "";
        }
        if (textRenderer.getWidth(text) <= maxWidth) {
            return text;
        }
        final String ellipsis = "...";
        final int budget = maxWidth - textRenderer.getWidth(ellipsis);
        if (budget <= 0) {
            return textRenderer.trimToWidth(text, maxWidth);
        }
        return textRenderer.trimToWidth(text, budget) + ellipsis;
    }
}
