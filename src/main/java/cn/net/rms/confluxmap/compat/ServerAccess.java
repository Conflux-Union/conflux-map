package cn.net.rms.confluxmap.compat;

//#if MC>=12111
//$$ import net.minecraft.command.permission.Permission;
//$$ import net.minecraft.command.permission.PermissionLevel;
//#endif
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

/** Server-safe access seams for player/command methods whose signatures changed after 1.17.1. */
public final class ServerAccess {
    private ServerAccess() {
    }

    public static String playerName(final ServerPlayerEntity player) {
        //#if MC>=12003
        //$$ return player.getName().getString();
        //#else
        return player.getEntityName();
        //#endif
    }

    public static void sendSystemMessage(final ServerPlayerEntity player, final Text message) {
        //#if MC>=260100
        //$$ player.sendSystemMessage(message);
        //#else
        player.sendMessage(message, false);
        //#endif
    }

    public static void sendFeedback(
        final ServerCommandSource source,
        final Text message,
        final boolean broadcastToOps
    ) {
        //#if MC>=12000
        //$$ source.sendFeedback(() -> message, broadcastToOps);
        //#else
        source.sendFeedback(message, broadcastToOps);
        //#endif
    }

    public static boolean hasPermission(final ServerCommandSource source, final int level) {
        //#if MC>=12111
        //$$ return source.getPermissions().hasPermission(
        //$$     new Permission.Level(PermissionLevel.fromLevel(level))
        //$$ );
        //#else
        return source.hasPermissionLevel(level);
        //#endif
    }

    public static boolean hasPermission(final ServerPlayerEntity player, final int level) {
        //#if MC>=12111
        //$$ return player.getPermissions().hasPermission(
        //$$     new Permission.Level(PermissionLevel.fromLevel(level))
        //$$ );
        //#else
        return player.hasPermissionLevel(level);
        //#endif
    }
}
