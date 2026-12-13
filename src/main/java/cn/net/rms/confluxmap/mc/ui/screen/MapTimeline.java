package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.widget.ButtonWidget;

/** Fullscreen-only timeline. A null selection is the live node at the right end. */
final class MapTimeline {
    private static final String PREFIX = "confluxmap.map.timeline.";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault());
    private static final int STEP = 20;
    private static final int LEFT = 136;
    private final FullscreenMapScreen screen;
    private final RegionCacheService cache;
    private final WorldIdentity world;
    private final long sessionToken;
    private List<Long> nodes = List.of();
    private CompletableFuture<List<Long>> pending;
    private Long selected;
    private ButtonWidget save;
    private ButtonWidget play;
    private boolean playing;
    private boolean failed;
    private int ticks;
    private int first;
    private int scroll;
    private int scrollTicks;

    MapTimeline(final FullscreenMapScreen screen) {
        this.screen = screen;
        cache = ConfluxMapClient.get().regionCache();
        world = screen.viewSession().world();
        sessionToken = screen.gameBridge.session().token();
        pending = cache.snapshots(world);
    }

    boolean sessionChanged() {
        return sessionToken != screen.gameBridge.session().token();
    }

    Long selected() {
        return selected;
    }

    private int top() {
        return screen.height - 30;
    }

    private int capacity() {
        return Math.max(1, (screen.width - LEFT - 20) / STEP);
    }

    void addControls() {
        save = screen.addWidget(Widgets.button(8, top(), 76, 20, Texts.translatable(PREFIX + "save"),
            ignored -> {
                pending = cache.saveSnapshot(world);
                refresh();
            }));
        play = screen.addWidget(Widgets.button(87, top(), 44, 20, Texts.translatable(PREFIX + "play"),
            ignored -> {
                playing = !playing;
                if (playing && (selected == null || selected.equals(nodes.get(nodes.size() - 1)))) {
                    select(nodes.get(0));
                }
                ticks = 0;
                refresh();
            }));
        refresh();
        reveal();
    }

    private void refresh() {
        save.active = pending == null && selected == null;
        play.active = pending == null && !nodes.isEmpty();
        play.setMessage(Texts.translatable(PREFIX + (playing ? "pause" : "play")));
    }

    void tick() {
        if (pending != null && pending.isDone()) {
            try {
                nodes = pending.join();
                failed = false;
                reveal();
            } catch (final CompletionException error) {
                failed = true;
                ConfluxMapMod.LOGGER.warn("Map snapshot operation failed", error.getCause());
            }
            pending = null;
            refresh();
        }
        if (playing && !screen.mapBrowser.loadingTerrain() && ++ticks >= 20) {
            final int next = selectedIndex(nodes, selected) + 1;
            if (next < nodes.size()) select(nodes.get(next));
            if (next >= nodes.size() - 1) {
                playing = false;
                refresh();
            }
        }
        if (scroll != 0 && ++scrollTicks >= 3) {
            first = clampFirst(first + scroll, nodes.size(), capacity());
            scrollTicks = 0;
        }
    }

    static int selectedIndex(final List<Long> nodes, final Long selected) {
        return selected == null ? nodes.size() : java.util.Collections.binarySearch(nodes, selected);
    }

    private void select(final Long timestamp) {
        ticks = 0;
        selected = timestamp;
        screen.showTimelineNode(timestamp);
        refresh();
        reveal();
    }

    private void reveal() {
        final int index = selectedIndex(nodes, selected);
        first = clampFirst(index - capacity() / 2, nodes.size(), capacity());
    }

    /** The live node takes the last slot even when there are no saved snapshots. */
    static int clampFirst(final int first, final int saved, final int capacity) {
        return Math.max(0, Math.min(first, saved + 1 - capacity));
    }

    private int hit(final double x, final double y) {
        if (y < top() || y >= top() + 20 || x < LEFT || x >= LEFT + capacity() * STEP) return -1;
        final int index = first + (int) (x - LEFT) / STEP;
        return index <= nodes.size() ? index : -1;
    }

    boolean click(final double x, final double y, final int button) {
        if (y < top() - 4) return false;
        final int index = hit(x, y);
        if (index < 0 || pending != null || sessionChanged()) return true;
        playing = false;
        refresh();
        if (button == MouseButtons.LEFT) {
            select(index == nodes.size() ? null : nodes.get(index));
        } else if (button == MouseButtons.RIGHT && index < nodes.size()) {
            final Long node = nodes.get(index);
            final MinecraftClient client = MinecraftClient.getInstance();
            MinecraftAccess.setScreen(client, new ConfirmScreen(confirmed -> {
                if (confirmed && !sessionChanged()) {
                    if (node.equals(selected)) select(null);
                    pending = cache.deleteSnapshot(world, node);
                }
                MinecraftAccess.setScreen(client, screen);
            }, Texts.translatable(PREFIX + "delete"), Texts.literal(label(node))));
        }
        return true;
    }

    private static String label(final Long node) {
        return node == null ? Texts.translatable(PREFIX + "live").getString()
            : DATE.format(Instant.ofEpochMilli(node));
    }

    void draw(final GuiDraw draw, final int mouseX, final int mouseY) {
        final int y = top() + 10;
        final int right = LEFT + capacity() * STEP;
        final int hovered = hit(mouseX, mouseY);
        scroll = 0;
        if (Math.abs(mouseY - y) <= 12 && mouseX >= LEFT - 4 && mouseX < screen.width) {
            if (mouseX < LEFT + 6 && first > 0) scroll = -1;
            if (mouseX >= right - 6 && first + capacity() <= nodes.size()) scroll = 1;
        }
        draw.fill(4, top() - 4, screen.width - 4, top() + 24, 0xD0101010);
        draw.fill(LEFT, y, right, y + 1, 0xFF999999);
        for (int i = first; i <= nodes.size() && i < first + capacity(); i++) {
            final int x = LEFT + (i - first) * STEP + STEP / 2;
            final boolean live = i == nodes.size();
            final boolean active = live ? selected == null : nodes.get(i).equals(selected);
            final int radius = active ? 5 : 3;
            draw.fill(x - radius, y - radius, x + radius, y + radius,
                i == hovered ? 0xFFFFFFFF : active ? 0xFFFFCC55 : live ? 0xFF66EE88 : 0xFFAAAAAA);
        }
        final Long node = hovered < 0 ? selected : hovered == nodes.size() ? null : nodes.get(hovered);
        final String text = pending != null ? "..." : failed ? Texts.translatable(PREFIX + "error").getString()
            : label(node);
        draw.drawTextWithShadow(screen.font(), text, 8, top() - 15, 0xFFFFFFFF);
    }
}
