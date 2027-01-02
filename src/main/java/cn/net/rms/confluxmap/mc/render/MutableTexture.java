package cn.net.rms.confluxmap.mc.render;

//#if MC>=260400
//$$ import com.mojang.blaze3d.platform.NativeImage;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import com.mojang.renderpearl.api.GpuFormat;
//$$ import com.mojang.renderpearl.api.device.GpuDevice;
//$$ import com.mojang.renderpearl.api.textures.GpuTexture;
//$$ import com.mojang.renderpearl.api.textures.GpuTextureView;
//#else
//#if MC>=260300
//$$ import com.mojang.renderpearl.api.textures.GpuTextureView;
//#elseif MC>=260200
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#elseif MC<12105
import com.mojang.blaze3d.platform.GlStateManager;
//#endif
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
//#endif

/**
 * Render-thread mutable RGBA8 texture backed by a CPU {@link NativeImage}.
 *
 * <p>Minecraft 26.4 removed {@code DynamicTexture} in favor of direct renderpearl {@code GpuTexture}
 * allocations paired with {@code NativeImage#writeToGpuTexture}. Wrapping that split here keeps
 * {@link TileTextureManager} and photo textures free of per-version texture lifecycle branches.
 */
public final class MutableTexture implements AutoCloseable {
    //#if MC>=260400
    //$$ private final NativeImage image;
    //$$ private final GpuTexture gpuTexture;
    //$$ private final GpuTextureView textureView;
    //$$ private boolean closed;
    //$$
    //$$ public MutableTexture(final String label, final int width, final int height) {
    //$$     final NativeImage allocatedImage = new NativeImage(width, height, false);
    //$$     GpuTexture allocatedTexture = null;
    //$$     try {
    //$$         final GpuDevice device = RenderSystem.getDevice();
    //$$         allocatedTexture = device.createTexture(
    //$$             () -> label,
    //$$             GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
    //$$             GpuFormat.RGBA8_UNORM,
    //$$             width,
    //$$             height,
    //$$             1,
    //$$             1
    //$$         );
    //$$         this.textureView = device.createTextureView(allocatedTexture);
    //$$         this.gpuTexture = allocatedTexture;
    //$$         this.image = allocatedImage;
    //$$     } catch (final Throwable error) {
    //$$         if (allocatedTexture != null) {
    //$$             allocatedTexture.close();
    //$$         }
    //$$         allocatedImage.close();
    //$$         throw error;
    //$$     }
    //$$ }
    //$$
    //$$ public NativeImage image() {
    //$$     return closed ? null : image;
    //$$ }
    //$$
    //$$ public GpuTextureView gpuTextureView() {
    //$$     return closed ? null : textureView;
    //$$ }
    //$$
    //$$ public void upload() {
    //$$     if (closed) {
    //$$         return;
    //$$     }
    //$$     image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), gpuTexture);
    //$$ }
    //$$
    //$$ public void writeArgbPixelsAndUpload(final int[] argb, final int width, final int height) {
    //$$     if (closed || argb == null) {
    //$$         return;
    //$$     }
    //$$     for (int y = 0; y < height; y++) {
    //$$         final int row = y * width;
    //$$         for (int x = 0; x < width; x++) {
    //$$             cn.net.rms.confluxmap.compat.NativeImages.setArgb(image, x, y, argb[row + x]);
    //$$         }
    //$$     }
    //$$     upload();
    //$$ }
    //$$
    //$$ public void configureNearestClamp() {
    //$$     // Sampling is selected explicitly when the render pass binds the texture.
    //$$ }
    //$$
    //$$ public void configureLinearClamp() {
    //$$     // Sampling is selected explicitly when the render pass binds the texture.
    //$$ }
    //$$
    //$$ public void bind() {
    //$$     if (!closed) {
    //$$         TextureBinds.bindTexture(textureView);
    //$$     }
    //$$ }
    //$$
    //$$ public void bindLinear() {
    //$$     if (!closed) {
    //$$         TextureBinds.bindTextureLinear(textureView);
    //$$     }
    //$$ }
    //$$
    //$$ @Override
    //$$ public void close() {
    //$$     if (closed) {
    //$$         return;
    //$$     }
    //$$     closed = true;
    //$$     try (image; gpuTexture; textureView) {
    //$$         // Closed in reverse declaration order: textureView, gpuTexture, image.
    //$$     }
    //$$ }
    //#else
    private final NativeImageBackedTexture backing;
    private boolean filterConfigured;
    private boolean filterLinear;

    public MutableTexture(final String label, final int width, final int height) {
        //#if MC>=12105
        //$$ this.backing = new NativeImageBackedTexture(label, width, height, false);
        //#else
        this.backing = new NativeImageBackedTexture(width, height, false);
        //#endif
    }

    public NativeImage image() {
        return backing.getImage();
    }

    //#if MC>=260200
    //$$ public GpuTextureView gpuTextureView() {
    //$$     return backing.getTextureView();
    //$$ }
    //#endif

    public void upload() {
        backing.upload();
        filterConfigured = false;
    }

    public void writeArgbPixelsAndUpload(final int[] argb, final int width, final int height) {
        final NativeImage img = image();
        if (img == null || argb == null) {
            return;
        }
        for (int y = 0; y < height; y++) {
            final int row = y * width;
            for (int x = 0; x < width; x++) {
                cn.net.rms.confluxmap.compat.NativeImages.setArgb(img, x, y, argb[row + x]);
            }
        }
        upload();
    }

    /** Keep tile edges independent: repeat/linear state can leak from another texture or shader. */
    public void configureNearestClamp() {
        //#if MC>=12111
        //$$ // Sampling is selected explicitly when the render pass binds the texture.
        //#else
        backing.setFilter(false, false);
        //#if MC>=12105
        //$$ backing.setClamp(true);
        //#else
        GlStateManager._bindTexture(backing.getGlId());
        GlStateManager._texParameter(3553, 10242, 33071);
        GlStateManager._texParameter(3553, 10243, 33071);
        //#endif
        //#endif
        filterConfigured = true;
        filterLinear = false;
    }

    /** Linear + CLAMP_TO_EDGE filter for 2.5D shadow overlays and minified base tiles. */
    public void configureLinearClamp() {
        //#if MC>=12111
        //$$ // Sampling is selected explicitly when the render pass binds the texture.
        //#else
        backing.setFilter(true, false);
        //#if MC>=12105
        //$$ backing.setClamp(true);
        //#else
        GlStateManager._bindTexture(backing.getGlId());
        GlStateManager._texParameter(3553, 10242, 33071);
        GlStateManager._texParameter(3553, 10243, 33071);
        //#endif
        //#endif
        filterConfigured = true;
        filterLinear = true;
    }

    public void bind() {
        //#if MC>=12111
        //$$ TextureBinds.bindTexture(backing.getGlTextureView());
        //#else
        if (!filterConfigured || filterLinear) {
            configureNearestClamp();
        }
        //#if MC>=12108
        //$$ TextureBinds.bindTexture(backing.getGlTextureView());
        //#elseif MC>=12105
        //$$ TextureBinds.bindTexture(backing.getGlTexture());
        //#else
        TextureBinds.bindTexture(backing.getGlId());
        //#endif
        //#endif
    }

    public void bindLinear() {
        //#if MC>=12111
        //$$ TextureBinds.bindTextureLinear(backing.getGlTextureView());
        //#else
        if (!filterConfigured || !filterLinear) {
            configureLinearClamp();
        }
        //#if MC>=12108
        //$$ TextureBinds.bindTexture(backing.getGlTextureView());
        //#elseif MC>=12105
        //$$ TextureBinds.bindTexture(backing.getGlTexture());
        //#else
        TextureBinds.bindTexture(backing.getGlId());
        //#endif
        //#endif
    }

    @Override
    public void close() {
        backing.close();
    }
    //#endif
}
