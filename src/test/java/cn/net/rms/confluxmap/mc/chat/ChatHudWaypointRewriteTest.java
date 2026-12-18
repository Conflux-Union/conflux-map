package cn.net.rms.confluxmap.mc.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.mixin.ChatHudMixin;
import cn.net.rms.confluxmap.mixin.MixinTargetProbe;
import cn.net.rms.confluxmap.testsupport.BytecodeMethods;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.gui.hud.ChatHud;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Both chat hooks must sit on the queue entry player chat and system messages share, whatever
 * {@code addMessage} signature this version builds. The compiled annotations are checked
 * against the vanilla class, so a selector that drifted on one version fails here rather than
 * when the game loads.
 */
final class ChatHudWaypointRewriteTest {
    //#if MC>=260100
    //$$ private static final String QUEUE_ENTRY =
    //$$     "addMessage(Lnet/minecraft/network/chat/Component;"
    //$$     + "Lnet/minecraft/network/chat/MessageSignature;"
    //$$     + "Lnet/minecraft/client/multiplayer/chat/GuiMessageSource;"
    //$$     + "Lnet/minecraft/client/multiplayer/chat/GuiMessageTag;)V";
    //#elseif MC>=12100
    //$$ private static final String QUEUE_ENTRY =
    //$$     "addMessage(Lnet/minecraft/text/Text;"
    //$$     + "Lnet/minecraft/network/message/MessageSignatureData;"
    //$$     + "Lnet/minecraft/client/gui/hud/MessageIndicator;)V";
    //#else
    private static final String QUEUE_ENTRY = "addMessage(Lnet/minecraft/text/Text;)V";
    //#endif

    @Test
    void chatHudHidesTheVelocityResponseConsumedByWorldDetection() throws IOException {
        final Inject inject = hook("confluxmap$hideVelocityProbeResponse", Inject.class);
        final var body = BytecodeMethods.trace(
            ChatHudMixin.class, "confluxmap$hideVelocityProbeResponse"
        );

        assertEquals(
            QUEUE_ENTRY, inject.method()[0],
            "the world-detection response must be intercepted at the chat queue before display"
        );
        assertTrue(inject.cancellable(), "the interceptor must be able to drop the response from the chat queue");
        assertTrue(body.contains("chatMessage"), "the interceptor must hand the message to ClientWorldIdentityHandler");
        assertTrue(body.contains("cancel"), "a consumed Velocity response must be removed from the chat queue");
    }

    @Test
    void chatHudRewritesModernPlayerAndSystemMessagesAtTheirSharedQueueBoundary() {
        final ModifyVariable modify = hook("confluxmap$rewriteWaypointMessage", ModifyVariable.class);

        assertEquals(
            QUEUE_ENTRY, modify.method()[0],
            "the waypoint rewrite must intercept the shared ChatHud queue entry"
        );
        assertTrue(modify.argsOnly(), "the waypoint rewrite must rewrite the queued message itself");
    }

    @Test
    void queueEntryExistsInTheVanillaChatHud() throws IOException {
        final List<String> offered = MixinTargetProbe.methodDescriptors(ChatHud.class, "addMessage");
        final String descriptor = QUEUE_ENTRY.substring(QUEUE_ENTRY.indexOf('('));

        assertTrue(
            offered.contains(descriptor),
            () -> "vanilla " + ChatHud.class.getSimpleName() + " must declare the ChatHud queue entry both"
                + " chat hooks target; it offers " + offered
        );
    }

    private static <A extends Annotation> A hook(final String handler, final Class<A> annotation) {
        final Method method = Arrays.stream(ChatHudMixin.class.getDeclaredMethods())
            .filter(candidate -> candidate.getName().equals(handler))
            .findFirst()
            .orElseThrow(() -> new AssertionError(handler + " is missing from ChatHudMixin"));
        final A found = method.getAnnotation(annotation);
        assertNotNull(found, handler + " must remain a " + annotation.getSimpleName() + " hook");
        return found;
    }
}
