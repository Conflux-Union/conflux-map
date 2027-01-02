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
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.widget.ButtonWidget;

/** Fullscreen-only timeline. A null selection is the live node at the right end. */
final class MapTimeline {
    private static final String PREFIX = "confluxmap.map.timeline.";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault());
    private static final int STEP = 20;
    private static final int SCROLL_GUTTER = 14;
    private final FullscreenMapScreen screen;
    private final RegionCacheService cache;
    private final WorldIdentity world;
    private final long sessionToken;
    private List<Long> nodes = List.of();
    private CompletableFuture<List<Long>> pending;
    private Long selected;
    private ButtonWidget save;
    private ButtonWidget play;
    private int trackLeft = 176;
    private boolean playing;
    private boolean failed;
    private boolean confirmingDelete;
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

    boolean isConfirmingDelete() {
        return confirmingDelete;
    }

    void finishConfirmDelete() {
        confirmingDelete = false;
    }

    boolean isPointInBar(final double mouseY) {
        return mouseY >= top() - 4;
    }

    boolean scrollBy(final double wheelAmount) {
        if (wheelAmount == 0 || nodes.isEmpty()) {
            return true;
        }
        final int cap = capacity();
        if (cap <= 0) {
            return true;
        }
        final int delta = wheelAmount > 0 ? -1 : 1;
        first = clampFirst(first + delta, nodes.size(), cap);
        return true;
    }

    void onDimensionChanged() {
        playing = false;
        ticks = 0;
        refresh();
    }

    Long selected() {
        return selected;
    }

    int barTop() {
        return top() - 4;
    }

    private int top() {
        return screen.height - 30;
    }

    private int capacity() {
        final int usable = screen.width - trackLeft - SCROLL_GUTTER - 8;
        return Math.max(0, usable / STEP);
    }

    void addControls() {
        final var font = screen.font();
        final var saveLabel = Texts.translatable(PREFIX + "save");
        final var playLabel = Texts.translatable(PREFIX + "play");
        final var pauseLabel = Texts.translatable(PREFIX + "pause");
        final var exitLabel = Texts.translatable("gui.back");
        final int saveW = Math.max(76, font.getWidth(saveLabel) + 12);
        final int playW = Math.max(44, Math.max(font.getWidth(playLabel), font.getWidth(pauseLabel)) + 12);
        final int exitW = Math.max(38, font.getWidth(exitLabel) + 12);
        int x = 8;
        save = screen.addWidget(Widgets.button(x, top(), saveW, 20, saveLabel,
            ignored -> {
                if (sessionChanged() || pending != null || selected != null) return;
                pending = cache.saveSnapshot(world);
                refresh();
            }));
        x += saveW + 4;
        play = screen.addWidget(Widgets.button(x, top(), playW, 20, playLabel,
            ignored -> {
                if (sessionChanged() || pending != null || nodes.size() < 2) return;
                playing = !playing;
                if (playing && (selected == null || selected.equals(nodes.get(nodes.size() - 1)))) {
                    select(nodes.get(0));
                }
                ticks = 0;
                refresh();
            }));
        x += playW + 4;
        screen.addWidget(Widgets.button(x, top(), exitW, 20, exitLabel,
            ignored -> screen.exitTimeline()));
        trackLeft = x + exitW + 4 + SCROLL_GUTTER;
        refresh();
        reveal();
    }

    private void refresh() {
        if (save == null || play == null) return;
        save.active = pending == null && selected == null;
        play.active = pending == null && nodes.size() >= 2;
        play.setMessage(Texts.translatable(PREFIX + (playing ? "pause" : "play")));
    }

    void tick() {
        if (pending != null && pending.isDone()) {
            try {
                nodes = pending.join();
                failed = false;
                if (selected != null && selectedIndex(nodes, selected) < 0) {
                    playing = false;
                    selected = null;
                    screen.showTimelineNode(null);
                }
                reveal();
            } catch (final CompletionException error) {
                failed = true;
                ConfluxMapMod.LOGGER.warn("Map snapshot operation failed", error.getCause());
            }
            pending = null;
            refresh();
        }
        if (playing && !screen.mapBrowser.loadingTerrain() && ++ticks >= 20) {
            final int next = nextPlaybackIndex(nodes, selected);
            if (next >= 0 && next < nodes.size()) {
                select(nodes.get(next));
            }
            if (next < 0 || next >= nodes.size() - 1) {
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

    static int nextPlaybackIndex(final List<Long> nodes, final Long selected) {
        final int current = selectedIndex(nodes, selected);
        if (current < 0 || current + 1 >= nodes.size()) {
            return -1;
        }
        return current + 1;
    }

    private void select(final Long timestamp) {
        if (Objects.equals(selected, timestamp)) {
            return;
        }
        ticks = 0;
        selected = timestamp;
        screen.showTimelineNode(timestamp);
        refresh();
        reveal();
    }

    private void reveal() {
        final int cap = capacity();
        final int index = Math.max(0, selectedIndex(nodes, selected));
        first = clampFirst(index - cap / 2, nodes.size(), cap);
    }

    /** The live node takes the last slot even when there are no saved snapshots. */
    static int clampFirst(final int first, final int saved, final int capacity) {
        if (capacity <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(first, saved + 1 - capacity));
    }

    private int hit(final double x, final double y) {
        final int visible = capacity();
        if (visible <= 0) return -1;
        final int right = Math.min(screen.width - SCROLL_GUTTER - 8, trackLeft + visible * STEP);
        if (y < top() || y >= top() + 20 || x < trackLeft || x >= right) return -1;
        final int index = first + (int) (x - trackLeft) / STEP;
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
            confirmingDelete = true;
            screen.openChildScreen(new TimelineDeleteConfirmScreen(
                screen,
                Texts.translatable(PREFIX + "delete"),
                Texts.literal(label(node)),
                () -> {
                    if (!sessionChanged()) {
                        if (node.equals(selected)) select(null);
                        pending = cache.deleteSnapshot(world, node);
                    }
                }
            ));
        }
        return true;
    }

    private static String label(final Long node) {
        return node == null ? Texts.translatable(PREFIX + "live").getString()
            : DATE.format(Instant.ofEpochMilli(node));
    }

    void draw(final GuiDraw draw, final int mouseX, final int mouseY) {
        final int y = top() + 10;
        final int visible = capacity();
        final int right = visible <= 0 ? trackLeft : Math.min(screen.width - SCROLL_GUTTER - 8, trackLeft + visible * STEP);
        final int hovered = hit(mouseX, mouseY);
        final boolean canScrollLeft = visible > 0 && first > 0;
        final boolean canScrollRight = visible > 0 && first + visible <= nodes.size();
        scroll = 0;
        if (Math.abs(mouseY - y) <= 10) {
            if (canScrollLeft && mouseX >= trackLeft - SCROLL_GUTTER && mouseX < trackLeft) scroll = -1;
            if (canScrollRight && mouseX >= right && mouseX < right + SCROLL_GUTTER) scroll = 1;
        }
        draw.fill(4, top() - 4, screen.width - 4, top() + 24, 0xD0101010);
        if (right > trackLeft) {
            draw.fill(trackLeft, y, right, y + 1, 0xFF999999);
            for (int i = first; i <= nodes.size() && i < first + visible; i++) {
                final int x = trackLeft + (i - first) * STEP + STEP / 2;
                if (x + 5 > right) break;
                final boolean live = i == nodes.size();
                final boolean active = live ? selected == null : nodes.get(i).equals(selected);
                final int radius = active ? 5 : 3;
                draw.fill(x - radius, y - radius, x + radius, y + radius,
                    i == hovered ? 0xFFFFFFFF : active ? 0xFFFFCC55 : live ? 0xFF66EE88 : 0xFFAAAAAA);
            }
        }
        if (canScrollLeft) {
            draw.drawTextWithShadow(screen.font(), "<", trackLeft - SCROLL_GUTTER + 3, top() + 6,
                scroll < 0 ? 0xFFFFFFFF : 0xFFAAAAAA);
        }
        if (canScrollRight) {
            draw.drawTextWithShadow(screen.font(), ">", right + 3, top() + 6,
                scroll > 0 ? 0xFFFFFFFF : 0xFFAAAAAA);
        }
        final Long node = hovered < 0 ? selected : hovered == nodes.size() ? null : nodes.get(hovered);
        final String statusText = pending != null ? "..." : label(node);
        draw.drawTextWithShadow(screen.font(), statusText, 8, top() - 15, 0xFFFFFFFF);
        if (failed && pending == null) {
            final String err = Texts.translatable(PREFIX + "error").getString();
            final int errX = 8 + screen.font().getWidth(statusText) + 12;
            draw.drawTextWithShadow(screen.font(), err, errX, top() - 15, 0xFFFF6666);
        }
    }
}
