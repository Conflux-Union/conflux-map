package cn.net.rms.confluxmap.mc.ui.screen;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Single source of truth for the settings screen's second-level section headers. Each
 * top-level {@link ConfigScreen.Category} owns an ordered list of sections; {@link ConfigRows}
 * draws the section header rows from these keys and the left sidebar renders the same
 * sections as indented child items, so the two views never carry separate label lists.
 */
final class ConfigSections {
    /** One second-level section inside a top-level category, identified by its label key. */
    enum Section {
        MAP_CONTROLS(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.map_controls", true),
        FULLSCREEN_ZOOM(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.fullscreen_zoom", false),
        LOADED_RANGE(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.loaded_range", false),
        MAP_PHOTOS(ConfigScreen.Category.MAP, "confluxmap.config.map.photos", false),
        LAYERS(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.layers", false),
        MAP_STYLE(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.map_style", false),
        MAP_25D(ConfigScreen.Category.MAP, "confluxmap.screen.config.section.map_25d", false),

        ICON_SIZES(ConfigScreen.Category.MARKERS, "confluxmap.screen.config.section.icon_sizes", false),
        PORTALS(ConfigScreen.Category.MARKERS, "confluxmap.screen.config.section.portals", false),

        WAYPOINT_ENHANCEMENTS(
            ConfigScreen.Category.WAYPOINTS,
            "confluxmap.screen.config.section.waypoint_enhancements",
            false
        ),
        TELEPORT(ConfigScreen.Category.WAYPOINTS, "confluxmap.screen.config.section.teleport", false),
        VISIBILITY(ConfigScreen.Category.WAYPOINTS, "confluxmap.screen.config.section.visibility", false),
        WAYPOINT_LIST(ConfigScreen.Category.WAYPOINTS, "confluxmap.screen.config.section.waypoint_list", false),
        IN_WORLD_RENDERING(
            ConfigScreen.Category.WAYPOINTS,
            "confluxmap.screen.config.section.in_world_rendering",
            false
        ),

        INTERFACE(ConfigScreen.Category.GENERAL, "confluxmap.screen.config.section.interface", false);

        private final ConfigScreen.Category category;
        private final String labelKey;
        private final boolean requiresConfigurableMapKey;

        Section(
            final ConfigScreen.Category category,
            final String labelKey,
            final boolean requiresConfigurableMapKey
        ) {
            this.category = category;
            this.labelKey = labelKey;
            this.requiresConfigurableMapKey = requiresConfigurableMapKey;
        }

        ConfigScreen.Category category() {
            return category;
        }

        String labelKey() {
            return labelKey;
        }

        /** Whether this section is present in the current screen state. */
        boolean available(final boolean mapDimensionKeyConfigurable) {
            return !requiresConfigurableMapKey || mapDimensionKeyConfigurable;
        }
    }

    private static final Map<ConfigScreen.Category, List<Section>> BY_CATEGORY = new EnumMap<>(ConfigScreen.Category.class);

    static {
        for (final ConfigScreen.Category category : ConfigScreen.Category.values()) {
            final List<Section> sections = new ArrayList<>();
            for (final Section section : Section.values()) {
                if (section.category == category) {
                    sections.add(section);
                }
            }
            BY_CATEGORY.put(category, List.copyOf(sections));
        }
    }

    private ConfigSections() {
    }

    /** Every section declared for {@code category}, in on-screen row order. */
    static List<Section> sections(final ConfigScreen.Category category) {
        return BY_CATEGORY.getOrDefault(category, List.of());
    }

    /** The sections of {@code category} that the current screen state actually shows. */
    static List<Section> visibleSections(
        final ConfigScreen.Category category,
        final boolean mapDimensionKeyConfigurable
    ) {
        final List<Section> declared = sections(category);
        if (declared.isEmpty()) {
            return declared;
        }
        final List<Section> visible = new ArrayList<>(declared.size());
        for (final Section section : declared) {
            if (section.available(mapDimensionKeyConfigurable)) {
                visible.add(section);
            }
        }
        return visible;
    }
}
