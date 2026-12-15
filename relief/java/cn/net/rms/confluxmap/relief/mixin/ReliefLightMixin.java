package cn.net.rms.confluxmap.relief.mixin;

import cn.net.rms.confluxmap.relief.ReliefSession;
//#if MC>=260102
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.MinecraftClient;
//$$ import net.minecraft.client.network.ClientPlayNetworkHandler;
//#endif
//#if MC>=11802 && MC<=12111
//$$ import net.minecraft.network.packet.s2c.play.LightData;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.network.packet.s2c.play.ChunkBiomeDataS2CPacket;
//#endif
//#if MC==11701
//$$ import net.minecraft.network.packet.s2c.play.LightUpdateS2CPacket;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adapted from Diorama's ClientPacketListenerMixin under its MIT license. */
//#if MC>=260102
@Mixin(ClientPacketListener.class)
//#endif
//#if MC<=12111
//$$ @Mixin(ClientPlayNetworkHandler.class)
//#endif
abstract class ReliefLightMixin {
    //#if MC>=260102
    @Inject(method = "handleChunksBiomes", at = @At("TAIL"))
    private void confluxrelief$biomesChanged(ClientboundChunksBiomesPacket packet, CallbackInfo ci) {
    //#endif
    //#if MC>=12001 && MC<=12111
    //$$ @Inject(method = "onChunkBiomeData", at = @At("TAIL"))
    //$$ private void confluxrelief$biomesChanged(ChunkBiomeDataS2CPacket packet, CallbackInfo ci) {
    //#endif
        //#if MC>=12001
        for (var chunk : packet.chunkBiomeData()) {
        //#endif
            //#if MC>=260102
            ReliefSession.biomesChanged(chunk.pos().x(), chunk.pos().z());
            //#endif
            //#if MC>=12001 && MC<=12111
            //$$ ReliefSession.biomesChanged(chunk.pos().x, chunk.pos().z);
            //#endif
    //#if MC>=12001
        }
    }
    //#endif

    //#if MC>=260102
    @Inject(method = "applyLightData", at = @At("TAIL"))
    private void confluxrelief$lightApplied(int x, int z, ClientboundLightUpdatePacketData data, boolean rebuild, CallbackInfo ci) {
    //#endif
        //#if MC>=260300
        int highest = Math.max(data.blockYMask().length(), data.emptyBlockYMask().length()) - 1;
        //#endif
        //#if MC>=260102 && MC<=260200
        //$$ int highest = Math.max(data.getBlockYMask().length(), data.getEmptyBlockYMask().length()) - 1;
        //#endif
        //#if MC>=260102
        ReliefSession.lightApplied(Minecraft.getInstance().level, x, z, highest);
        //#endif
    //#if MC>=11802 && MC<=12111
    //$$ @Inject(method = "readLightData", at = @At("TAIL"))
    //#endif
    //#if MC>=12103 && MC<=12111
    //$$ private void confluxrelief$lightApplied(int x, int z, LightData data, boolean rebuild, CallbackInfo ci) {
    //#endif
    //#if MC>=11802 && MC<=12101
    //$$ private void confluxrelief$lightApplied(int x, int z, LightData data, CallbackInfo ci) {
    //#endif
        //#if MC>=11802 && MC<=12111
        //$$ int highest = Math.max(data.getInitedBlock().length(), data.getUninitedBlock().length()) - 1;
        //$$ ReliefSession.lightApplied(MinecraftClient.getInstance().world, x, z, highest);
        //#endif
    //#if MC==11701
    //$$ @Inject(method = "onLightUpdate", at = @At("TAIL"))
    //$$ private void confluxrelief$lightApplied(LightUpdateS2CPacket data, CallbackInfo ci) {
        //$$ int highest = Math.max(data.getBlockLightMask().length(), data.getFilledBlockLightMask().length()) - 1;
        //$$ ReliefSession.lightApplied(MinecraftClient.getInstance().world, data.getChunkX(), data.getChunkZ(), highest);
    //#endif
    }
}
