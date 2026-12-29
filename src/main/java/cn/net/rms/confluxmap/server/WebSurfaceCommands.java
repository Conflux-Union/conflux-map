package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.compat.ServerAccess;
import cn.net.rms.confluxmap.compat.Texts;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;

//#if MC>=260100
//$$ import static net.minecraft.commands.arguments.DimensionArgument.dimension;
//#else
import static net.minecraft.command.argument.DimensionArgumentType.dimension;
//#endif
//#if MC>=260400
//$$ import static net.minecraft.commands.arguments.IntegerArgument.getInteger;
//$$ import static net.minecraft.commands.arguments.IntegerArgument.integer;
//#else
import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
//#endif

/** Operator-only, also available from the dedicated server console. */
final class WebSurfaceCommands {
    private static final int LIMIT = 30_000_000;
    private final ConfluxMapCompanion companion;

    private WebSurfaceCommands(ConfluxMapCompanion companion) { this.companion = companion; }

    private static LiteralArgumentBuilder<ServerCommandSource> literal(String name) {
        return LiteralArgumentBuilder.literal(name);
    }

    private static <T> com.mojang.brigadier.builder.RequiredArgumentBuilder<ServerCommandSource,T> argument(
            String name, com.mojang.brigadier.arguments.ArgumentType<T> type) {
        return com.mojang.brigadier.builder.RequiredArgumentBuilder.argument(name,type);
    }

    static LiteralArgumentBuilder<ServerCommandSource> node(ConfluxMapCompanion companion) {
        return node(companion, dimension(), ConfluxMapCommands.requireOperator());
    }

    static LiteralArgumentBuilder<ServerCommandSource> nodeWithRequirement(ConfluxMapCompanion companion,
            Predicate<ServerCommandSource> operatorRequirement) {
        return node(companion, dimension(), operatorRequirement);
    }

    static LiteralArgumentBuilder<ServerCommandSource> node(ConfluxMapCompanion companion,
            com.mojang.brigadier.arguments.ArgumentType<?> dimensionId) {
        return node(companion, dimensionId, ConfluxMapCommands.requireOperator());
    }

    static LiteralArgumentBuilder<ServerCommandSource> node(ConfluxMapCompanion companion,
            com.mojang.brigadier.arguments.ArgumentType<?> dimensionId,
            Predicate<ServerCommandSource> operatorRequirement) {
        var admin = new WebSurfaceCommands(companion);
        var root = literal("surface").requires(operatorRequirement);
        for (boolean export : new boolean[]{false, true}) {
            var action = literal(export ? "export" : "generate");
            for (boolean all : new boolean[]{false, true}) {
                ArgumentBuilder<ServerCommandSource, ?> dim = all ? literal("all") : argument("dimension", dimensionId);
                if (export) dim.executes(c -> admin.start(c, all, null));
                else {
                    dim.then(literal("full").executes(c -> admin.start(c, all, WebSurfaceCache.Area.ALL)));
                    dim.then(literal("radius").then(argument("x", integer(-LIMIT, LIMIT))
                        .then(argument("z", integer(-LIMIT, LIMIT)).then(argument("radius", integer(0, LIMIT*2))
                            .executes(c -> admin.start(c, all, WebSurfaceCache.Area.circle(
                                getInteger(c,"x"), getInteger(c,"z"), getInteger(c,"radius"))))))));
                    dim.then(literal("rect").then(argument("x1", integer(-LIMIT, LIMIT))
                        .then(argument("z1", integer(-LIMIT, LIMIT)).then(argument("x2", integer(-LIMIT, LIMIT))
                            .then(argument("z2", integer(-LIMIT, LIMIT)).executes(c -> admin.start(c, all,
                                WebSurfaceCache.Area.rectangle(getInteger(c,"x1"), getInteger(c,"z1"),
                                    getInteger(c,"x2"), getInteger(c,"z2")))))))));
                }
                action.then(dim);
            }
            root.then(action);
        }
        return root.then(literal("status").executes(c -> admin.status(c.getSource(), false)))
            .then(literal("cancel").executes(c -> admin.status(c.getSource(), true)));
    }

    private int status(ServerCommandSource source, boolean cancel) {
        var service = companion.summaries();
        if (service == null) return error(source, "Server companion inactive");
        if (cancel && !service.surfaceJobs.cancel()) return error(source, "No active task");
        String status = service.surfaceJobs.status();
        ServerAccess.sendFeedback(source, Texts.literal(status), false);
        return 1;
    }

    private int start(CommandContext<ServerCommandSource> context, boolean all, WebSurfaceCache.Area area)
            throws CommandSyntaxException {
        ServerCommandSource source = context.getSource();
        MinecraftServer server = source.getServer();
        var service = companion.summaries();
        if (!companion.isEnabled() || service == null) return error(source, "Server companion inactive");
        var dimensions = new ArrayList<String>();
        if (all) {
            for (var level : server.getWorlds()) dimensions.add(Dimensions.of(level).toString());
        } else {
            //#if MC>=260100
            //$$ var level = net.minecraft.commands.arguments.DimensionArgument.getDimension(context, "dimension");
            //#else
            var level = net.minecraft.command.argument.DimensionArgumentType.getDimensionArgument(context, "dimension");
            //#endif
            dimensions.add(Dimensions.of(level).toString());
        }
        if (!service.surfaceJobs.submit(service.surfaceCache(server), List.copyOf(dimensions), area,
                () -> companion.config().maxChunkSummariesPerSecond,
                message -> server.execute(() -> ServerAccess.sendFeedback(source, Texts.literal(message), false)))) {
            return error(source, "Task already active. Use /confluxmap surface status");
        }
        ServerAccess.sendFeedback(source, Texts.literal("Web surface task started · /confluxmap surface status"), false);
        return 1;
    }

    private static int error(ServerCommandSource source, String message) {
        source.sendError(Texts.literal(message));
        return 0;
    }
}
