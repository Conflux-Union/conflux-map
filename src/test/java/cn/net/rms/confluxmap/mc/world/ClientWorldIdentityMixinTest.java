package cn.net.rms.confluxmap.mc.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import cn.net.rms.confluxmap.mixin.ClientPlayNetworkHandlerMixin;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;

/**
 * The join and respawn identity hooks must run at the tail of their packet handlers, where
 * the client-thread handoff has completed. The anchor is read from each version's compiled
 * {@code @Inject} annotation.
 */
final class ClientWorldIdentityMixinTest {
    @Test
    void identityHooksRunAfterPacketHandlingMovesToTheClientThread() {
        assertTailInjection("confluxmap$onGameJoin");
        assertTailInjection("confluxmap$onPlayerRespawn");
    }

    private static void assertTailInjection(final String callback) {
        final Method handler = Arrays.stream(ClientPlayNetworkHandlerMixin.class.getDeclaredMethods())
            .filter(method -> method.getName().equals(callback))
            .findFirst()
            .orElseThrow(() -> new AssertionError(callback + " is missing from ClientPlayNetworkHandlerMixin"));
        final Inject inject = handler.getAnnotation(Inject.class);
        assertNotNull(inject, callback + " must remain an @Inject hook");
        assertEquals(1, inject.at().length, callback + " must anchor at exactly one point");
        assertEquals(
            "TAIL",
            inject.at()[0].value(),
            callback + " must observe identity only after the packet handler's client-thread handoff"
        );
    }
}
