package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.Objects;
import net.minecraft.text.Text;

/**
 * Non-pausing confirmation dialog for permanently deleting one timeline snapshot.
 * If dismissed externally (death, disconnect, server screen), notifies the parent map
 * so archived browse textures and lifecycle hooks still release cleanly.
 */
final class TimelineDeleteConfirmScreen extends ConfluxScreen {
    private final FullscreenMapScreen parent;
    private final Text detail;
    private final Runnable onConfirm;
    private boolean returningToParent;

    TimelineDeleteConfirmScreen(
        final FullscreenMapScreen parent,
        final Text title,
        final Text detail,
        final Runnable onConfirm
    ) {
        super(title);
        this.parent = Objects.requireNonNull(parent, "parent");
        this.detail = Objects.requireNonNull(detail, "detail");
        this.onConfirm = Objects.requireNonNull(onConfirm, "onConfirm");
    }

    @Override
    protected void init() {
        final int centerX = width / 2;
        final int footerY = height / 2 + 24;
        addDrawableChild(Widgets.button(
            centerX - 104,
            footerY,
            100,
            20,
            Texts.translatable("confluxmap.screen.waypoints.confirm"),
            ignored -> {
                onConfirm.run();
                returnToParent();
            }
        ));
        addDrawableChild(Widgets.button(
            centerX + 4,
            footerY,
            100,
            20,
            Texts.translatable("confluxmap.screen.waypoint.cancel"),
            ignored -> returnToParent()
        ));
    }

    private void returnToParent() {
        if (returningToParent) {
            return;
        }
        returningToParent = true;
        parent.onTimelineDeleteConfirmClosed();
        requestClose(parent);
    }

    @Override
    public void onClose() {
        returnToParent();
    }

    @Override
    public void removed() {
        if (!returningToParent) {
            parent.releaseFromExternalClose();
        }
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        draw.renderBackground(this, mouseX, mouseY, delta);
        final String heading = getTitle().getString();
        final String body = detail.getString();
        final int centerY = height / 2 - 16;
        draw.drawTextWithShadow(
            this.textRenderer, heading, (width - this.textRenderer.getWidth(heading)) / 2, centerY, 0xFFFFFFFF
        );
        draw.drawTextWithShadow(
            this.textRenderer, body, (width - this.textRenderer.getWidth(body)) / 2, centerY + 18, 0xFFFFCC66
        );
    }
}
