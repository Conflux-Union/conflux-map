package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.relief.ReliefSession;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.LoggerFactory;

final class MapCacheExportScreen extends ConfluxScreen {
    private static final String KEY = "confluxmap.cache.";
    private final Screen parent;
    private final MapWorld world;
    private final Path game = FabricLoader.getInstance().getGameDir();
    private final MapCacheBackup backup;
    private final List<String> dimensions;
    private final Set<String> selected = new HashSet<>();
    private final MapExportDesktopActions desktop = MapExportDesktopActions.system();
    private int page, rows, top;
    private boolean flat = true, relief = true, busy;
    private volatile boolean closed;
    private volatile int done, total;
    private Path output;
    private Component status;

    static void open(Screen parent) {
        var world = ConfluxMapClient.get().mapWorlds().current();
        if (world != null) MinecraftAccess.setScreen(Minecraft.getInstance(), new MapCacheExportScreen(parent, world));
    }

    private MapCacheExportScreen(Screen parent, MapWorld world) {
        super(Component.translatable(KEY + "export"));
        this.parent = parent;
        this.world = world;
        var session = world.session();
        backup = new MapCacheBackup(game.resolve("confluxmap/cache")
            .resolve(session.world().serverId()).resolve(session.world().worldId()));
        String current = session.dimension().fileName();
        List<String> names;
        try {
            names = backup.dimensions(current);
        } catch (IOException | UncheckedIOException error) {
            failed(error);
            names = List.of(current);
        }
        dimensions = names;
        selected.addAll(names);
    }

    private Component check(boolean on, Component name) {
        return Component.literal(on ? "[x] " : "[ ] ").append(name);
    }

    private Component dimensionName(String name) {
        return switch (name) {
            case "minecraft_overworld", "minecraft_the_nether", "minecraft_the_end" ->
                Component.translatable("confluxmap.dimension." + name.substring("minecraft_".length()));
            default -> Component.literal(name);
        };
    }

    @Override protected void init() {
        clearWidgets();
        int mid = width / 2;
        rows = Math.min(dimensions.size(), Math.max(1, (height - 145) / 22));
        int pages = Math.ceilDiv(dimensions.size(), rows);
        page = Math.min(page, pages - 1);
        top = Math.max(4, (height - (pages > 1 ? 140 : 118) - rows * 22) / 2);
        int y = top + 20;
        addRenderableWidget(Widgets.button(mid-144, y, 142, 20, check(flat,Component.translatable(KEY+"flat")),
            b -> { flat = !flat; changed(); })).active = !busy;
        addRenderableWidget(Widgets.button(mid+2, y, 142, 20, check(relief,Component.translatable(KEY+"relief")),
            b -> { relief = !relief; changed(); })).active = !busy;
        y += 38;
        for (int i = page * rows; i < Math.min(dimensions.size(), (page+1) * rows); i++, y+=22) {
            String name = dimensions.get(i);
            addRenderableWidget(Widgets.button(mid-144, y, 288, 20, check(selected.contains(name),dimensionName(name)),
                b -> { if (!selected.remove(name)) selected.add(name); changed(); })).active = !busy;
        }
        if (pages > 1) {
            addRenderableWidget(Widgets.button(mid-144, y, 40, 20, Component.literal("<"),
                b -> { page--; init(); })).active = page > 0;
            addRenderableWidget(Widgets.button(mid-100, y, 200, 20, Component.translatable(KEY+"page", page+1, pages),
                b -> {})).active = false;
            addRenderableWidget(Widgets.button(mid+104, y, 40, 20, Component.literal(">"),
                b -> { page++; init(); })).active = page+1 < pages;
        }
        int bottom = bottom();
        addRenderableWidget(Widgets.button(mid-144, bottom, 142, 20, Component.translatable(
            output == null ? KEY+"begin" : "confluxmap.screen.map_export.open_folder"),
            b -> { if (output == null) start(); else desktop.openDirectory(output); }))
            .active = !busy && (flat || relief) && !selected.isEmpty();
        addRenderableWidget(Widgets.button(mid+2, bottom, 142, 20,
            Component.translatable(busy ? "gui.cancel" : "gui.back"), b -> onClose()));
    }

    private int bottom() {
        return top + 78 + rows * 22 + (dimensions.size() > rows ? 22 : 0);
    }

    private void changed() {
        output = null;
        desktop.resetForExport();
        status = null;
        init();
    }

    private void failed(Throwable error) {
        LoggerFactory.getLogger(MapCacheExportScreen.class).error("Map cache export failed", error);
        status = Component.translatable(KEY+"error");
    }

    private void start() {
        var mod = ConfluxMapClient.get();
        if (busy || mod.mapWorlds().current() != world) return;
        busy = true;
        status = null;
        done = total = 0;
        init();
        var cache = mod.regionCache().current();
        var map = ReliefSession.map();
        var names = Set.copyOf(selected);
        boolean here = names.contains(world.session().dimension().fileName());
        var idle = CompletableFuture.<Void>completedFuture(null);
        CompletableFuture.allOf(
            here && flat && cache != null ? cache.checkpoint(world) : idle,
            here && relief && map != null ? map.checkpoint() : idle,
            relief ? ReliefSession.pendingWrites() : idle
        ).thenApplyAsync(ignored -> {
            try {
                return backup.write(game.resolve("confluxmap/exports"), names, flat, relief,
                    () -> closed, (n,count) -> { total = count; done = n; });
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }).whenCompleteAsync((path, error) -> {
            if (closed) return;
            busy = false;
            output = path;
            if (error != null) failed(error);
            else status = path == null ? Component.translatable(KEY+"empty")
                : Component.translatable(KEY+"done", path.getFileName().toString());
            init();
        }, Minecraft.getInstance());
    }

    Path output() { return output; }
    @Override public void tick() {
        super.tick();
        if (ConfluxMapClient.get().mapWorlds().current() != world) requestClose(null);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { closed = true; requestClose(parent); }
    @Override public void removed() { closed = true; super.removed(); }

    @Override protected void renderContents(GuiDraw draw, int mouseX, int mouseY, float delta) {
        centered(draw, getTitle(), top, 0xffffffff);
        centered(draw, Component.translatable(KEY+"dimensions"), top+44, 0xffdddddd);
        Component label = busy ? (total > 0 ? Component.translatable(KEY+"progress",done,total)
            : Component.translatable(KEY+"collect")) : status;
        if (desktop.openState() == MapExportDesktopActions.OpenState.FAILED)
            label = Component.translatable("confluxmap.screen.map_export.open_folder_failed");
        centered(draw, label == null ? Component.translatable(KEY+"note") : label, bottom()-15,
            output == null ? 0xffdddddd : 0xff99ff99);
    }

    private void centered(GuiDraw draw, Component text, int y, int color) {
        String line = font.plainSubstrByWidth(text.getString(), width - 10);
        draw.drawTextWithShadow(font,line,(width-font.width(line))/2,y,color);
    }
}
