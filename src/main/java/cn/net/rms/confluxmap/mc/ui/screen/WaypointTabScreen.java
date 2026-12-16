package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.waypoint.WaypointDimensionFilter;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

/** Common tab strip and list styling. Each page owns its filters and selection. */
abstract class WaypointTabScreen extends ConfluxScreen {
    static final int ROW_HEIGHT = 28;
    static final int BOTTOM_MARGIN = 34;
    static final int ROW_PADDING = 6;
    static final int MARKER_SIZE = 14;
    static final int ROW_ACTION_MAX_WIDTH = 48;
    static final int SEARCH_Y = 52;
    static final int DIMENSION_FILTER_Y = 76;
    static final int GAP = 4;

    enum Page {
        LOCAL("confluxmap.screen.waypoints.tab.local"),
        PUBLIC("confluxmap.screen.waypoints.tab.public"),
        TRAVEL("confluxmap.travel.title");

        final String key;

        Page(final String key) {
            this.key = key;
        }
    }

    WaypointTabScreen() {
        super(Texts.translatable("confluxmap.screen.waypoints.title"));
    }

    abstract void selectSource(boolean shared);

    /** Screen to restore when dismissing any tab via ESC or Done. */
    net.minecraft.client.gui.screen.Screen closeTarget() {
        return null;
    }

    final void addWaypointTabs(final Page selected, final SharedWaypointAvailability availability) {
        final int count = availability.visible() ? 3 : 2;
        final var chrome = WaypointListChrome.create(width, height, selected == Page.PUBLIC);
        final int content = chrome.right() - chrome.left();
        final int tabWidth = Math.max(80, Math.min(140, (content - GAP * (count - 1)) / count));
        int x = (width - tabWidth * count - GAP * (count - 1)) / 2;
        for (final Page page : Page.values()) {
            if (page == Page.PUBLIC && !availability.visible()) {
                continue;
            }
            final Text label = Texts.translatable(page.key);
            final ButtonWidget button = addDrawableChild(Widgets.button(x, 28, tabWidth, 20,
                page == selected ? Texts.literal("[" + label.getString() + "]") : label,
                ignored -> {
                    if (page != Page.TRAVEL) {
                        selectSource(page == Page.PUBLIC);
                    } else if (selected != Page.TRAVEL) {
                        MapChildLifecycle.openChild(MinecraftClient.getInstance(), this, new TravelNodeListScreen(this));
                    }
                }));
            if (page == Page.PUBLIC) {
                button.active = availability.enabled();
                if (availability.disabledByServer()) {
                    setDisabledTooltip(button, "confluxmap.shared_waypoints.disabled_by_server");
                }
            }
            x += tabWidth + GAP;
        }
    }

    static String dimensionFilterLabel(
        final WaypointDimensionFilter filter,
        final DimensionId currentDimension
    ) {
        return switch (filter.mode()) {
            case CURRENT -> Texts.translatable(
                "confluxmap.screen.waypoints.dimension_current",
                dimensionLabel(currentDimension)
            ).getString();
            case ALL -> Texts.translatable(
                "confluxmap.screen.waypoints.dimension_all"
            ).getString();
            case ONLY -> dimensionLabel(filter.dimension());
        };
    }

    static String dimensionLabel(final DimensionId dimension) {
        if (dimension.equals(DimensionId.OVERWORLD)) {
            return Texts.translatable("confluxmap.dimension.overworld").getString();
        }
        if (dimension.equals(DimensionId.NETHER)) {
            return Texts.translatable("confluxmap.dimension.the_nether").getString();
        }
        if (dimension.equals(DimensionId.END)) {
            return Texts.translatable("confluxmap.dimension.the_end").getString();
        }
        return dimension.path();
    }

    static void drawRowBackground(final GuiDraw draw, final int left, final int y,
                                  final int width, final boolean hovered) {
        GuiShapes.fillRect(draw.matrices(), left, y + 1, width, ROW_HEIGHT - 2,
            hovered ? 0x55333333 : 0x33202020);
    }
}
