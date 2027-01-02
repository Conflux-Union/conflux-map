package cn.net.rms.confluxmap.mc.api;

import cn.net.rms.confluxmap.compat.NativeImages;
import cn.net.rms.confluxmap.core.api.CustomIconService;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.MutableTexture;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.util.math.MatrixStack;

/**
 * Render-thread GPU texture cache for third-party icons registered via {@link CustomIconService}.
 *
 * <p>Textures upload lazily on first draw (and re-upload in place whenever an icon's
 * revision changes) through {@link MutableTexture}, which keeps one shared code path
 * across Minecraft 1.17.1 through 26.4.1.
 */
public final class CustomIconTextureManager {
    private static final int BORDER_COLOR = 0xCC101010;

    private record UploadedIcon(MutableTexture texture, long revision, int width, int height) {
    }

    private final CustomIconService icons;
    private final Map<CustomIconService.IconId, UploadedIcon> uploaded = new HashMap<>();
    private long lastRemovalRevision = -1L;

    public CustomIconTextureManager(final CustomIconService icons) {
        this.icons = Objects.requireNonNull(icons, "icons");
    }

    /**
     * Draws the registered icon for {@code (ownerId, iconKey)} centered at
     * {@code (centerX, centerY)} with side length {@code sizePx}. Returns {@code true}
     * when drawn, or {@code false} when no icon is registered for that key.
     */
    public boolean drawIcon(
        final GuiDraw draw,
        final String ownerId,
        final String iconKey,
        final float centerX,
        final float centerY,
        final float sizePx,
        final float alpha
    ) {
        if (ownerId == null || ownerId.isBlank() || iconKey == null || iconKey.isBlank()) {
            return false;
        }
        pruneRemoved();
        final CustomIconService.IconImage image = icons.find(ownerId, iconKey);
        if (image == null) {
            return false;
        }
        final CustomIconService.IconId id = new CustomIconService.IconId(ownerId, iconKey);
        final UploadedIcon gpu = ensureUploaded(id, image);
        final float half = sizePx * 0.5f;
        final MatrixStack matrices = draw.matrices();

        draw.flushGui();
        GuiShapes.fillRect(
            matrices,
            centerX - half - 1f,
            centerY - half - 1f,
            sizePx + 2f,
            sizePx + 2f,
            Argb.scaleAlpha(BORDER_COLOR, alpha)
        );

        TextureBinds.beginTexturedQuads();
        gpu.texture().bindLinear();
        GuiShapes.drawTintedQuad(
            matrices,
            centerX - half,
            centerY - half,
            sizePx,
            sizePx,
            0f, 0f, 1f, 1f,
            Argb.scaleAlpha(0xFFFFFFFF, alpha)
        );
        return true;
    }

    /**
     * Releases GPU textures for any icons unregistered since the last frame. Cheap single
     * integer comparison when nothing has been removed; safe to call once per frame even
     * when no custom markers or dynamic positions are currently visible.
     */
    public void pruneIfNeeded() {
        pruneRemoved();
    }

    /** Releases every uploaded GPU texture. Render thread only. */
    public void closeAll() {
        for (final UploadedIcon entry : uploaded.values()) {
            entry.texture().close();
        }
        uploaded.clear();
        lastRemovalRevision = -1L;
    }

    private void pruneRemoved() {
        final long currentRemovalRevision = icons.removalRevision();
        if (currentRemovalRevision == lastRemovalRevision) {
            return;
        }
        lastRemovalRevision = currentRemovalRevision;
        if (uploaded.isEmpty()) {
            return;
        }
        final Set<CustomIconService.IconId> active = icons.activeIds();
        final Iterator<Map.Entry<CustomIconService.IconId, UploadedIcon>> it = uploaded.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<CustomIconService.IconId, UploadedIcon> entry = it.next();
            if (!active.contains(entry.getKey())) {
                entry.getValue().texture().close();
                it.remove();
            }
        }
    }

    private UploadedIcon ensureUploaded(
        final CustomIconService.IconId id,
        final CustomIconService.IconImage image
    ) {
        final UploadedIcon existing = uploaded.get(id);
        if (existing != null && existing.revision() == image.revision()) {
            return existing;
        }
        final MutableTexture texture;
        if (existing != null && existing.width() == image.width() && existing.height() == image.height()) {
            texture = existing.texture();
        } else {
            if (existing != null) {
                existing.texture().close();
            }
            texture = new MutableTexture(
                "Conflux Map API icon " + id.ownerId() + ":" + id.iconKey(),
                image.width(),
                image.height()
            );
        }
        final int width = image.width();
        final int height = image.height();
        final int[] argb = image.argb();
        for (int y = 0; y < height; y++) {
            final int row = y * width;
            for (int x = 0; x < width; x++) {
                NativeImages.setArgb(texture.image(), x, y, argb[row + x]);
            }
        }
        texture.upload();
        texture.configureLinearClamp();
        final UploadedIcon next = new UploadedIcon(texture, image.revision(), width, height);
        uploaded.put(id, next);
        return next;
    }
}
