package cn.net.rms.confluxmap.relief.mixin;

import cn.net.rms.confluxmap.relief.ReliefSession;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adapted from Diorama's ClientPacketListenerMixin under its MIT license. */
@Mixin(ClientPacketListener.class)
abstract class ReliefLightMixin {
    @Inject(method = "handleChunksBiomes", at = @At("TAIL"))
    private void confluxrelief$biomesChanged(ClientboundChunksBiomesPacket packet, CallbackInfo ci) {
        for (var chunk : packet.chunkBiomeData()) {
            ReliefSession.biomesChanged(chunk.pos().x(), chunk.pos().z());
        }
    }

    @Inject(method = "applyLightData", at = @At("TAIL"))
    private void confluxrelief$lightApplied(int x, int z, ClientboundLightUpdatePacketData data, boolean rebuild, CallbackInfo ci) {
        int highest = Math.max(data.blockYMask().length(), data.emptyBlockYMask().length()) - 1;
        ReliefSession.lightApplied(Minecraft.getInstance().level, x, z, highest);
    }
}
