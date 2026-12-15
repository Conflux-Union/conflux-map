package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.slf4j.LoggerFactory;

import static cn.net.rms.confluxmap.core.export.MapExportSizeEstimate.formatBytes;
import static cn.net.rms.confluxmap.mc.ui.screen.MapCacheBackup.Kind.*;

final class MapCacheExportScreen extends ConfluxScreen {
    private static final String KEY = "confluxmap.cache.";
    private final Screen parent;
    private final MapWorld world;
    private final String current;
    private final Path game = FabricLoader.getInstance().getGameDir();
    private final MapCacheBackup backup;
    private final Set<String> selected = new HashSet<>();
    private final MapExportDesktopActions desktop = MapExportDesktopActions.system();
    private int page, rows, top, bottom, left, span;
    private boolean flat = true, relief = true, render = true, exploration = true;
    private boolean surface = true, caves = false;
    private boolean showRelief;
    private int hintY;
    private CaveSource pendingCaves;
    private boolean pendingFlatCaves;

    @FunctionalInterface
    interface CaveSource {
        Map<String, byte[]> collect(BooleanSupplier cancelled, BiConsumer<Integer, Integer> progress) throws IOException;
    }

    private boolean waypoints, settings, busy;
    private volatile boolean closed;
    private volatile int done, total;
    private MapCacheBackup.Catalog catalog;
    private Path output;
    private Text status, summary, hint;

    static void open(final Screen parent) {
        final var world = ConfluxMapClient.get().mapWorlds().current();
        if (world == null) {
            return;
        }
        final MapCacheExportScreen screen = new MapCacheExportScreen(parent, world);
        if (parent instanceof FullscreenMapScreen map) {
            map.openChildScreen(screen);
        } else {
            MinecraftAccess.setScreen(MinecraftClient.getInstance(), screen);
        }
    }

    private MapCacheExportScreen(Screen parent, MapWorld world) {
        super(Texts.translatable(KEY + "export"));
        this.parent = parent;
        this.world = world;
        var session = world.session();
        current = session.dimension().fileName();
        backup = new MapCacheBackup(game.resolve("confluxmap/cache")
            .resolve(session.world().serverId()).resolve(session.world().worldId()));
    }

    private MapCacheBackup.Selection choice() {
        boolean images = showRelief && relief && render;
        return new MapCacheBackup.Selection(selected, flat, images, showRelief && relief && exploration,
            surface, (flat || images) && caves, waypoints, settings);
    }

    private Text dimensionName(String name) {
        return switch (name) {
            case "minecraft_overworld", "minecraft_the_nether", "minecraft_the_end" ->
                Texts.translatable("confluxmap.dimension." + name.substring("minecraft_".length()));
            default -> Texts.literal(name);
        };
    }

    private void toggle(int x, int y, int width, boolean checked, Text label, long size,
                        boolean enabled, String tip, Runnable action) {
        String prefix = checked ? "[✓] " : "[ ] ";
        String suffix = "  " + formatBytes(size);
        String title = label.getString();
        int space = Math.max(0, width - 10 - this.textRenderer.getWidth(prefix + suffix));
        boolean clipped = this.textRenderer.getWidth(title) > space;
        if (clipped) title = this.textRenderer.trimToWidth(title, Math.max(0, space - this.textRenderer.getWidth("…"))) + "…";
        var button = addDrawableChild(Widgets.button(x, y, width, 20,
            Texts.literal(prefix + title + suffix), b -> { action.run(); changed(); }));
        button.active = !busy && enabled;
        if (tip != null || clipped) setDynamicHoverTooltip(button, () -> tip == null ? label :
            Texts.literal(label.getString() + "\n").append(Texts.translatable(KEY + tip)));
    }

    @Override protected void init() {
        clearChildren();
        span = Math.min(364, width - 12);
        left = (width - span) / 2;
        int half = (span - 4) / 2, right = left + half + 4;
        if (catalog == null) {
            top = Math.max(4, height / 2 - 34);
            bottom = top + 44;
            if (!busy && status == null) scan();
        } else {
            var dimensions = catalog.dimensions;
            int optionsHeight = (showRelief ? 4 : 2) * 22;
            int maxRows = Math.max(1, (height - 106 - optionsHeight) / 22);
            rows = dimensions.size() <= maxRows ? dimensions.size() : Math.max(1, maxRows - 1);
            int pages = 1 + (dimensions.size() - 1) / rows;
            page = Math.min(page, pages - 1);
            top = Math.max(3, (height - 100 - optionsHeight - (rows + (pages > 1 ? 1 : 0)) * 22) / 2);
            var c = choice();
            summary = Texts.translatable(KEY + "summary", formatBytes(catalog.total()), formatBytes(catalog.selected(c)));
            String note = !showRelief ? "flat_note" : !FullscreenMapScreen.supportsRelief() ? "archive_note"
                : c.exploration() && !c.render() ? "redraw" : "note";
            hint = Texts.translatable(KEY + note);
            long sky = catalog.available(c, RENDER);
            long underground = catalog.available(c, CAVE);
            long images = (surface ? sky : 0) + (caves ? underground : 0);
            long progress = render ? catalog.available(c, PROGRESS) : 0;
            long cache = (surface || c.caves() ? catalog.available(c, EXPLORATION) : 0) + (surface ? progress : 0);
            long normal = catalog.available(c, FLAT);
            long normalCaves = catalog.available(c, FLAT_CAVE);
            int y = top + 30;
            if (showRelief) {
                toggle(left, y, half, flat, Texts.translatable(KEY+"flat"),
                    (surface ? normal : 0) + (caves ? normalCaves : 0),
                    true, null, () -> flat = !flat);
                toggle(right, y, half, relief, Texts.translatable(KEY+"relief"), (render ? images : 0) + (exploration ? cache : 0),
                    true, "relief_tip", () -> relief = !relief);
                y += 22;
                toggle(left, y, half, relief && render, Texts.translatable(KEY+"render"), images,
                    relief, FullscreenMapScreen.supportsRelief() ? "render_tip" : "archive_render_tip", () -> { render = !render; if (!render && !exploration) { relief = false; render = exploration = true; } });
                toggle(right, y, half, relief && exploration, Texts.translatable(KEY+"exploration"), cache,
                    relief, "exploration_tip", () -> { exploration = !exploration; if (!render && !exploration) { relief = false; render = exploration = true; } });
                y += 22;
            }
            toggle(left, y, half, surface, Texts.translatable(KEY+"surface"),
                (flat ? normal : 0) + (c.render() ? sky : 0) + (c.exploration() ? progress : 0),
                true, showRelief ? "surface_tip" : "flat_note", () -> surface = !surface);
            boolean pending = selected.contains(current)
                && (pendingFlatCaves && flat || pendingCaves != null && c.render());
            var caveLabel = Texts.translatable(KEY+"caves");
            if (pending) caveLabel.append(" +…");
            toggle(right, y, half, c.caves(), caveLabel, (flat ? normalCaves : 0) + (c.render() ? underground : 0),
                flat || c.render(), FullscreenMapScreen.supportsRelief() ? "caves_tip" : "archive_caves_tip", () -> caves = !caves);
            y += 22;
            toggle(left, y, half, waypoints, Texts.translatable(KEY+"waypoints"), catalog.available(c, WAYPOINTS),
                true, "waypoints_tip", () -> waypoints = !waypoints);
            toggle(right, y, half, settings, Texts.translatable(KEY+"settings"), catalog.available(c, SETTINGS),
                true, "settings_tip", () -> settings = !settings);
            hintY = y + 24;
            y = hintY + 28;
            for (int i = page * rows; i < Math.min(dimensions.size(), (page+1) * rows); i++, y+=22) {
                String name = dimensions.get(i);
                toggle(left, y, span, selected.contains(name), dimensionName(name), catalog.dimensionSize(c, name),
                    true, null, () -> { if (!selected.remove(name)) selected.add(name); });
            }
            if (pages > 1) {
                addDrawableChild(Widgets.button(left, y, 40, 20, Texts.literal("<"),
                    b -> { page--; init(); })).active = page > 0;
                addDrawableChild(Widgets.button(left+44, y, span-88, 20, Texts.translatable(KEY+"page", page+1, pages),
                    b -> {})).active = false;
                addDrawableChild(Widgets.button(left+span-40, y, 40, 20, Texts.literal(">"),
                    b -> { page++; init(); })).active = page+1 < pages;
                y += 22;
            }
            bottom = y + 16;
        }
        addDrawableChild(Widgets.button(left, bottom, half, 20, Texts.translatable(output != null ?
            "confluxmap.screen.map_export.open_folder" : catalog == null && !busy ? KEY+"retry" : KEY+"begin"),
            b -> { if (output != null) desktop.openDirectory(output); else if (catalog == null) { status = null; init(); } else start(); }))
            .active = !busy && (catalog == null || catalog.selected(choice()) > 0);
        addDrawableChild(Widgets.button(right, bottom, half, 20,
            Texts.translatable(busy ? "gui.cancel" : "gui.back"), b -> onClose()));
    }

    private void changed() {
        output = null;
        desktop.resetForExport();
        status = null;
        var selection = choice();
        if (needsSnapshots(selection)) collectCaves(selection);
        init();
    }

    private void failed(Throwable error) {
        LoggerFactory.getLogger(MapCacheExportScreen.class).error("Map cache export failed", error);
        status = Texts.translatable(KEY+"error");
    }

    private void scan() {
        busy = true;
        var mod = ConfluxMapClient.get();
        var cache = mod.regionCache().current();
        var store = mod.waypointService().current();
        var points = store != null && store.world().equals(world.session().world()) ? store.state() : null;
        var config = mod.config().copy();
        pendingFlatCaves = !world.loadedCaveLayers().isEmpty();
        var idle = CompletableFuture.<Void>completedFuture(null);
        var terrain = idle;
        var map = cn.net.rms.confluxmap.relief.ReliefSession.map();
        pendingCaves = ReliefCacheSnapshot.loaded(map);
        terrain = CompletableFuture.allOf(map == null ? idle : map.checkpoint(),
            cn.net.rms.confluxmap.relief.ReliefSession.pendingWrites());
        CompletableFuture.allOf(cache != null ? cache.checkpoint(world) : idle, terrain).thenApplyAsync(ignored -> {
            try {
                return backup.scan(current, points, config, () -> closed);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }).whenCompleteAsync((snapshot, error) -> {
            if (closed) return;
            busy = false;
            if (error != null) failed(error);
            else {
                catalog = snapshot;
                showRelief = FullscreenMapScreen.supportsRelief() || catalog.hasRelief();
                selected.addAll(catalog.dimensions);
            }
            init();
        }, MinecraftClient.getInstance());
    }

    private boolean needsSnapshots(MapCacheBackup.Selection selection) {
        return pendingFlatCaves && selection.needsFlatCaveSnapshot(current)
            || pendingCaves != null && selection.needsCaveSnapshot(current);
    }

    /** Capture each kind once, only when its view, dimension and cave layer are selected. */
    private void collectCaves(MapCacheBackup.Selection selection) {
        if (ConfluxMapClient.get().mapWorlds().current() != world) return;
        var source = selection.needsCaveSnapshot(current) ? pendingCaves : null;
        boolean captureFlat = pendingFlatCaves && selection.needsFlatCaveSnapshot(current);
        BiConsumer<Integer, Integer> progress = (n, count) -> { total = count; done = n; };
        busy = true;
        done = total = 0;
        CompletableFuture.supplyAsync(() -> {
            try {
                var snapshot = captureFlat ? catalog.withFlatCaves(world, selection, () -> closed, progress) : catalog;
                return source == null ? snapshot : snapshot.withCaves(current, source.collect(() -> closed, progress));
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }).whenCompleteAsync((snapshot, error) -> {
            if (closed) return;
            busy = false;
            if (error != null) {
                caves = false;
                failed(error);
                status = Texts.translatable(KEY+"cave_error");
            } else {
                if (captureFlat) pendingFlatCaves = false;
                if (source != null) pendingCaves = null;
                catalog = snapshot;
            }
            init();
        }, MinecraftClient.getInstance());
    }

    private void start() {
        if (busy || ConfluxMapClient.get().mapWorlds().current() != world) return;
        busy = true;
        status = null;
        done = total = 0;
        var selection = choice();
        init();
        CompletableFuture.supplyAsync(() -> {
            try {
                return backup.write(game.resolve("confluxmap/exports"), catalog, selection,
                    () -> closed, (n,count) -> { total = count; done = n; });
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }).whenCompleteAsync((result, error) -> {
            if (closed) return;
            busy = false;
            if (error != null) failed(error);
            else if (result == null) status = Texts.translatable(KEY+"empty");
            else {
                output = result.path();
                status = Texts.translatable(KEY+"done", formatBytes(result.bytes()));
            }
            init();
        }, MinecraftClient.getInstance());
    }

    Path output() { return output; }
    @Override public void tick() {
        super.tick();
        if (ConfluxMapClient.get().mapWorlds().current() != world) { closed = true; requestClose(null); }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { closed = true; requestClose(parent); }
    @Override public void removed() { closed = true; super.removed(); }

    @Override protected void renderContents(GuiDraw draw, int mouseX, int mouseY, float delta) {
        centered(draw, getTitle(), top, 0xffffffff);
        if (catalog != null) {
            centered(draw, summary, top+14, 0xff98e5ff);
            centered(draw, hint, hintY, 0xffdddddd);
            centered(draw, Texts.translatable(KEY+"dimensions"), hintY+14, 0xffffffff);
        }
        Text label = busy ? (total > 0 ? Texts.translatable(KEY +
            (needsSnapshots(choice()) ? "cave_progress" : "progress"), done, total)
            : Texts.translatable(KEY+"collect")) : status;
        if (desktop.openState() == MapExportDesktopActions.OpenState.FAILED)
            label = Texts.translatable("confluxmap.screen.map_export.open_folder_failed");
        if (label == null && catalog != null) label = Texts.translatable(KEY +
            (catalog.selected(choice()) == 0 ? "empty" : "size_note"));
        if (label != null) centered(draw, label, bottom-13, output == null ? 0xffdddddd : 0xff99ff99);
    }

    private void centered(GuiDraw draw, Text text, int y, int color) {
        String line = this.textRenderer.trimToWidth(text.getString(), width - 10);
        draw.drawTextWithShadow(this.textRenderer,line,(width-this.textRenderer.getWidth(line))/2,y,color);
    }
}
