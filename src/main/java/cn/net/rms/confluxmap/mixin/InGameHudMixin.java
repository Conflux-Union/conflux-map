package cn.net.rms.confluxmap.mixin;

//#if MC<11900
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.DrawableHelper;
//#endif
import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.GuiTransforms;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.config.HudAmbient;
import cn.net.rms.confluxmap.core.config.HudAvoidanceLayout;
import cn.net.rms.confluxmap.core.config.HudTransform;
import cn.net.rms.confluxmap.core.config.MinimapHudVisibility;
import cn.net.rms.confluxmap.core.config.MinimapInformationLayout;
import cn.net.rms.confluxmap.core.config.MinimapPlacement;
import cn.net.rms.confluxmap.mc.ui.hud.ScoreboardHudBounds;
import cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen;
//#if MC>=260100
//$$ import net.minecraft.client.Minecraft;
//#else
import net.minecraft.client.MinecraftClient;
//#endif
//#if MC>=260100
//$$ import net.minecraft.client.gui.GuiGraphicsExtractor;
//#if MC>=260200
//$$ import net.minecraft.client.gui.Hud;
//#else
//$$ import net.minecraft.client.gui.Gui;
//#endif
//#else
import net.minecraft.client.gui.hud.InGameHud;
//#if MC>=12000
//$$ import net.minecraft.client.gui.DrawContext;
//#else
import net.minecraft.client.gui.DrawableHelper;
import net.minecraft.client.util.math.MatrixStack;
//#endif
//#endif
//#if MC>=260100
//$$ import net.minecraft.world.scores.Objective;
//#else
import net.minecraft.scoreboard.ScoreboardObjective;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Measures vanilla's scoreboard without duplicating its layout rules, then moves the complete
 * sidebar away from the configured minimap on the following HUD frame.
 *
 * <p>The measurement goes through the GUI matrix rather than reading the painted coordinates
 * directly, so a mod that rescales the sidebar (TweakerMore's scoreboard scale, for example) is
 * measured at its rendered size instead of vanilla's.
 */
//#if MC>=260200
//$$ @Mixin(Hud.class)
//#elseif MC>=260100
//$$ @Mixin(Gui.class)
//#else
@Mixin(InGameHud.class)
//#endif
public abstract class InGameHudMixin {
    @Unique
    private boolean confluxmap$scoreboardTransformed;

    /**
     * These callbacks run every HUD frame, so each guarded feature latches on its first fault:
     * the fault is logged once and the feature degrades to vanilla behavior instead of throwing
     * into the vanilla render path (or storming the log) on every following frame.
     */
    @Unique
    private static boolean confluxmap$waypointItemsFaulted;

    @Unique
    private static boolean confluxmap$hudFrameFaulted;

    @Unique
    private static boolean confluxmap$scoreboardShiftFaulted;

    @Unique
    private static boolean confluxmap$scoreboardCaptureFaulted;

    //#if MC<12104
    @Inject(method = "renderCrosshair", at = @At("HEAD"))
    //#if MC>=12100
    //$$ private void confluxmap$renderWaypointItemsBeforeCrosshair(
    //$$     final DrawContext context,
    //$$     final net.minecraft.client.render.RenderTickCounter tickCounter,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#elseif MC>=12005
    //$$ private void confluxmap$renderWaypointItemsBeforeCrosshair(
    //$$     final DrawContext context,
    //$$     final float tickDelta,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#elseif MC>=12000
    //$$ private void confluxmap$renderWaypointItemsBeforeCrosshair(
    //$$     final DrawContext context,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#else
    private void confluxmap$renderWaypointItemsBeforeCrosshair(
        final MatrixStack matrices,
        final CallbackInfo ci
    ) {
    //#endif
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (app == null || confluxmap$waypointItemsFaulted) {
            return;
        }
        try {
            //#if MC>=12100
            //$$ app.waypointItemHudRenderer().renderBeforeCrosshair(context, tickCounter);
            //#elseif MC>=12000
            //$$ app.waypointItemHudRenderer().renderBeforeCrosshair(context);
            //#else
            app.waypointItemHudRenderer().renderBeforeCrosshair(matrices);
            //#endif
        } catch (final Throwable fault) {
            confluxmap$waypointItemsFaulted = true;
            ConfluxMapMod.LOGGER.error(
                "waypoint item HUD rendering disabled after a fault", fault
            );
        } finally {
            //#if MC<11900
            // 1.17-1.18 bind the GUI icons before entering renderCrosshair. Rendering an item
            // here replaces that binding with the item atlas, so restore the texture vanilla
            // expects - on the fault path too, where the binding may already be replaced.
            RenderSystem.setShaderTexture(0, DrawableHelper.GUI_ICONS_TEXTURE);
            //#endif
        }
    }
    //#endif

    //#if MC>=260100
    //$$ @Inject(method = "extractRenderState", at = @At("HEAD"))
    //$$ private void confluxmap$beginHudFrame(final CallbackInfo ci) {
    //$$     if (confluxmap$hudFrameFaulted) {
    //$$         return;
    //$$     }
    //$$     try {
    //$$         final Minecraft client = Minecraft.getInstance();
    //$$         ScoreboardHudBounds.beginFrame(
    //$$             client.getWindow().getGuiScaledWidth(), client.getWindow().getGuiScaledHeight()
    //$$         );
    //$$     } catch (final Throwable fault) {
    //$$         confluxmap$hudFrameFaulted = true;
    //$$         ConfluxMapMod.LOGGER.error(
    //$$             "scoreboard bounds tracking disabled after a fault", fault
    //$$         );
    //$$     }
    //$$ }
    //#elseif MC<260100
    @Inject(method = "render", at = @At("HEAD"))
    private void confluxmap$beginHudFrame(final CallbackInfo ci) {
        if (confluxmap$hudFrameFaulted) {
            return;
        }
        try {
            final MinecraftClient client = MinecraftClient.getInstance();
            ScoreboardHudBounds.beginFrame(
                client.getWindow().getScaledWidth(), client.getWindow().getScaledHeight()
            );
        } catch (final Throwable fault) {
            confluxmap$hudFrameFaulted = true;
            ConfluxMapMod.LOGGER.error(
                "scoreboard bounds tracking disabled after a fault", fault
            );
        }
    }
    //#endif

    @Inject(
        //#if MC>=260100
        //$$ method = "displayScoreboardSidebar(Lnet/minecraft/client/gui/GuiGraphicsExtractor;"
        //$$     + "Lnet/minecraft/world/scores/Objective;)V",
        //#elseif MC>=12000
        //$$ method = "renderScoreboardSidebar(Lnet/minecraft/client/gui/DrawContext;"
        //$$     + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        //#else
        method = "renderScoreboardSidebar(Lnet/minecraft/client/util/math/MatrixStack;"
            + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        //#endif
        at = @At("HEAD")
    )
    //#if MC>=260100
    //$$ private void confluxmap$beforeScoreboard(
    //$$     final GuiGraphicsExtractor context,
    //$$     final Objective objective,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#elseif MC>=12000
    //$$ private void confluxmap$beforeScoreboard(
    //$$     final DrawContext context,
    //$$     final ScoreboardObjective objective,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#else
    private void confluxmap$beforeScoreboard(
        final MatrixStack matrices,
        final ScoreboardObjective objective,
        final CallbackInfo ci
    ) {
    //#endif
        confluxmap$scoreboardTransformed = false;
        if (confluxmap$scoreboardShiftFaulted) {
            return;
        }
        try {
            //#if MC>=260100
            //$$ final HudTransform transform =
            //$$     confluxmap$scoreboardTransform(context.guiWidth(), context.guiHeight());
            //#elseif MC>=12000
            //$$ final HudTransform transform = confluxmap$scoreboardTransform(
            //$$     context.getScaledWindowWidth(), context.getScaledWindowHeight()
            //$$ );
            //#else
            final MinecraftClient client = MinecraftClient.getInstance();
            final HudTransform transform = confluxmap$scoreboardTransform(
                client.getWindow().getScaledWidth(), client.getWindow().getScaledHeight()
            );
            //#endif
            ScoreboardHudBounds.recordAppliedTransform(transform);
            if (transform.isIdentity()) {
                return;
            }
            // Another mod may already have scaled the sidebar around this injection, which would
            // scale this transform's translation with it; rebasing cancels that out.
            //#if MC>=260100
            //$$ final HudTransform pushed =
            //$$     transform.rebased(GuiTransforms.ambient(context));
            //$$ context.pose().pushMatrix();
            //$$ context.pose().translate(pushed.translateX(), pushed.translateY());
            //$$ context.pose().scale(pushed.scale(), pushed.scale());
            //#elseif MC>=12108
            //$$ final HudTransform pushed =
            //$$     transform.rebased(GuiTransforms.ambient(context));
            //$$ context.getMatrices().pushMatrix();
            //$$ context.getMatrices().translate(pushed.translateX(), pushed.translateY());
            //$$ context.getMatrices().scale(pushed.scale(), pushed.scale());
            //#elseif MC>=12000
            //$$ final HudTransform pushed =
            //$$     transform.rebased(GuiTransforms.ambient(context));
            //$$ context.getMatrices().push();
            //$$ context.getMatrices().translate(pushed.translateX(), pushed.translateY(), 0);
            //$$ context.getMatrices().scale(pushed.scale(), pushed.scale(), 1f);
            //#else
            final HudTransform pushed =
                transform.rebased(GuiTransforms.ambient(matrices));
            matrices.push();
            matrices.translate(pushed.translateX(), pushed.translateY(), 0);
            matrices.scale(pushed.scale(), pushed.scale(), 1f);
            //#endif
            confluxmap$scoreboardTransformed = true;
        } catch (final Throwable fault) {
            confluxmap$scoreboardShiftFaulted = true;
            ConfluxMapMod.LOGGER.error(
                "scoreboard HUD shift disabled after a fault", fault
            );
        }
    }

    @Inject(
        //#if MC>=260100
        //$$ method = "displayScoreboardSidebar(Lnet/minecraft/client/gui/GuiGraphicsExtractor;"
        //$$     + "Lnet/minecraft/world/scores/Objective;)V",
        //#elseif MC>=12000
        //$$ method = "renderScoreboardSidebar(Lnet/minecraft/client/gui/DrawContext;"
        //$$     + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        //#else
        method = "renderScoreboardSidebar(Lnet/minecraft/client/util/math/MatrixStack;"
            + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        //#endif
        at = @At("RETURN")
    )
    //#if MC>=260100
    //$$ private void confluxmap$afterScoreboard(
    //$$     final GuiGraphicsExtractor context,
    //$$     final Objective objective,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#elseif MC>=12000
    //$$ private void confluxmap$afterScoreboard(
    //$$     final DrawContext context,
    //$$     final ScoreboardObjective objective,
    //$$     final CallbackInfo ci
    //$$ ) {
    //#else
    private void confluxmap$afterScoreboard(
        final MatrixStack matrices,
        final ScoreboardObjective objective,
        final CallbackInfo ci
    ) {
    //#endif
        if (!confluxmap$scoreboardTransformed) {
            return;
        }
        try {
            //#if MC>=260100
            //$$ context.pose().popMatrix();
            //#elseif MC>=12108
            //$$ context.getMatrices().popMatrix();
            //#elseif MC>=12000
            //$$ context.getMatrices().pop();
            //#else
            matrices.pop();
            //#endif
        } catch (final Throwable fault) {
            if (!confluxmap$scoreboardShiftFaulted) {
                confluxmap$scoreboardShiftFaulted = true;
                ConfluxMapMod.LOGGER.error(
                    "scoreboard HUD shift disabled after a fault", fault
                );
            }
        } finally {
            confluxmap$scoreboardTransformed = false;
        }
    }

    @Unique
    private static HudTransform confluxmap$scoreboardTransform(
        final int screenWidth,
        final int screenHeight
    ) {
        final ConfluxMapClient app = ConfluxMapClient.get();
        final MinecraftClient client = MinecraftClient.getInstance();
        if (app == null || client.player == null) {
            return HudTransform.IDENTITY;
        }
        final ConfluxConfig config = app.config();
        final var screen = MinecraftAccess.screen(client);
        if (!MinimapHudVisibility.shouldRender(
            config.minimapEnabled && app.companionSession().minimapAllowed(),
            app.gameBridge().session().active(),
            FullscreenMapScreen.isMapScreen(screen),
            MinecraftAccess.isContainerScreen(screen),
            MinecraftAccess.isFullDebugOverlayVisible(client),
            MinecraftAccess.isHudHidden(client)
        )) {
            return HudTransform.IDENTITY;
        }

        final MinimapPlacement.Layout minimap = MinimapPlacement.resolve(
            screenWidth,
            screenHeight,
            config.minimapSize,
            config.minimapPositionX,
            config.minimapPositionY
        );
        return HudAvoidanceLayout.scoreboardTransform(
            config.minimapHudAvoidance,
            screenHeight,
            minimap,
            MinimapInformationLayout.height(
                config.showCoordinates,
                config.showBiome,
                config.showLayerIndicator
            ),
            ScoreboardHudBounds.previousFrame(screenWidth, screenHeight)
        );
    }

    //#if MC>=260100
    //$$ @Redirect(
    //$$     method = "displayScoreboardSidebar(Lnet/minecraft/client/gui/GuiGraphicsExtractor;"
    //$$         + "Lnet/minecraft/world/scores/Objective;)V",
    //$$     at = @At(
    //$$         value = "INVOKE",
    //$$         target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;fill(IIIII)V"
    //$$     )
    //$$ )
    //$$ private void confluxmap$captureScoreboardFill(
    //$$     final GuiGraphicsExtractor context,
    //$$     final int x1,
    //$$     final int y1,
    //$$     final int x2,
    //$$     final int y2,
    //$$     final int color
    //$$ ) {
    //$$     if (!confluxmap$scoreboardCaptureFaulted) {
    //$$         try {
    //$$             final HudAmbient pose = GuiTransforms.ambient(context);
    //$$             ScoreboardHudBounds.include(
    //$$                 pose.applyX(x1), pose.applyY(y1), pose.applyX(x2), pose.applyY(y2)
    //$$             );
    //$$         } catch (final Throwable fault) {
    //$$             confluxmap$scoreboardCaptureFaulted = true;
    //$$             ConfluxMapMod.LOGGER.error(
    //$$                 "scoreboard bounds capture disabled after a fault at {},{}-{},{}",
    //$$                 x1, y1, x2, y2, fault
    //$$             );
    //$$         }
    //$$     }
    //$$     context.fill(x1, y1, x2, y2, color);
    //$$ }
    //#elseif MC>=12000
    //$$ @Redirect(
        //#if MC>=12003 && MC<12103
        //$$ method = "method_55440([Lnet/minecraft/client/gui/hud/InGameHud$SidebarEntry;"
        //$$     + "Lnet/minecraft/client/gui/DrawContext;ILnet/minecraft/text/Text;I)V",
        //#else
        //$$ method = "renderScoreboardSidebar(Lnet/minecraft/client/gui/DrawContext;"
        //$$     + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        //#endif
    //$$     at = @At(
    //$$         value = "INVOKE",
    //$$         target = "Lnet/minecraft/client/gui/DrawContext;fill(IIIII)V"
    //$$     )
    //$$ )
    //$$ private void confluxmap$captureScoreboardFill(
    //$$     final DrawContext context,
    //$$     final int x1,
    //$$     final int y1,
    //$$     final int x2,
    //$$     final int y2,
    //$$     final int color
    //$$ ) {
    //$$     if (!confluxmap$scoreboardCaptureFaulted) {
    //$$         try {
    //$$             final HudAmbient pose = GuiTransforms.ambient(context);
    //$$             ScoreboardHudBounds.include(
    //$$                 pose.applyX(x1), pose.applyY(y1), pose.applyX(x2), pose.applyY(y2)
    //$$             );
    //$$         } catch (final Throwable fault) {
    //$$             confluxmap$scoreboardCaptureFaulted = true;
    //$$             ConfluxMapMod.LOGGER.error(
    //$$                 "scoreboard bounds capture disabled after a fault at {},{}-{},{}",
    //$$                 x1, y1, x2, y2, fault
    //$$             );
    //$$         }
    //$$     }
    //$$     context.fill(x1, y1, x2, y2, color);
    //$$ }
    //#else
    @Redirect(
        method = "renderScoreboardSidebar(Lnet/minecraft/client/util/math/MatrixStack;"
            + "Lnet/minecraft/scoreboard/ScoreboardObjective;)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/hud/InGameHud;"
                + "fill(Lnet/minecraft/client/util/math/MatrixStack;IIIII)V"
        )
    )
    private void confluxmap$captureScoreboardFill(
        final MatrixStack matrices,
        final int x1,
        final int y1,
        final int x2,
        final int y2,
        final int color
    ) {
        if (!confluxmap$scoreboardCaptureFaulted) {
            try {
                final HudAmbient pose = GuiTransforms.ambient(matrices);
                ScoreboardHudBounds.include(
                    pose.applyX(x1), pose.applyY(y1), pose.applyX(x2), pose.applyY(y2)
                );
            } catch (final Throwable fault) {
                confluxmap$scoreboardCaptureFaulted = true;
                ConfluxMapMod.LOGGER.error(
                    "scoreboard bounds capture disabled after a fault at {},{}-{},{}",
                    x1, y1, x2, y2, fault
                );
            }
        }
        DrawableHelper.fill(matrices, x1, y1, x2, y2, color);
    }
    //#endif
}
