package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class ConfigSectionsTest {
    @Test
    void everyCategoryDeclaresSectionsInOnScreenOrder() {
        assertEquals(
            List.of(
                ConfigSections.Section.MAP_CONTROLS,
                ConfigSections.Section.FULLSCREEN_ZOOM,
                ConfigSections.Section.LOADED_RANGE,
                ConfigSections.Section.MAP_PHOTOS,
                ConfigSections.Section.LAYERS,
                ConfigSections.Section.MAP_STYLE,
                ConfigSections.Section.MAP_25D
            ),
            ConfigSections.sections(ConfigScreen.Category.MAP)
        );
        assertEquals(
            List.of(ConfigSections.Section.ICON_SIZES, ConfigSections.Section.PORTALS),
            ConfigSections.sections(ConfigScreen.Category.MARKERS)
        );
        assertEquals(
            List.of(
                ConfigSections.Section.WAYPOINT_ENHANCEMENTS,
                ConfigSections.Section.TELEPORT,
                ConfigSections.Section.VISIBILITY,
                ConfigSections.Section.WAYPOINT_LIST,
                ConfigSections.Section.IN_WORLD_RENDERING
            ),
            ConfigSections.sections(ConfigScreen.Category.WAYPOINTS)
        );
        assertEquals(
            List.of(ConfigSections.Section.INTERFACE),
            ConfigSections.sections(ConfigScreen.Category.GENERAL)
        );
        assertTrue(ConfigSections.sections(ConfigScreen.Category.MINIMAP).isEmpty());
        assertTrue(ConfigSections.sections(ConfigScreen.Category.RADAR).isEmpty());
        assertTrue(ConfigSections.sections(ConfigScreen.Category.PREDICTION).isEmpty());
        assertTrue(ConfigSections.sections(ConfigScreen.Category.SERVER).isEmpty());
    }

    @Test
    void mapControlsSectionFollowsTheKeyConfigurationAvailability() {
        final List<ConfigSections.Section> withControls =
            ConfigSections.visibleSections(ConfigScreen.Category.MAP, true);
        assertTrue(withControls.contains(ConfigSections.Section.MAP_CONTROLS));
        assertEquals(ConfigSections.sections(ConfigScreen.Category.MAP), withControls);

        final List<ConfigSections.Section> withoutControls =
            ConfigSections.visibleSections(ConfigScreen.Category.MAP, false);
        assertFalse(withoutControls.contains(ConfigSections.Section.MAP_CONTROLS));
        assertEquals(
            ConfigSections.sections(ConfigScreen.Category.MAP).size() - 1,
            withoutControls.size()
        );
        assertFalse(ConfigSections.Section.MAP_CONTROLS.available(false));
        assertTrue(ConfigSections.Section.MAP_CONTROLS.available(true));
        assertTrue(ConfigSections.Section.LAYERS.available(false));
    }

    @Test
    void everySectionHasAUniqueTranslationKeyInsideItsCategory() {
        final Set<String> keys = new HashSet<>();
        for (final ConfigScreen.Category category : ConfigScreen.Category.values()) {
            final Set<String> categoryKeys = new HashSet<>();
            for (final ConfigSections.Section section : ConfigSections.sections(category)) {
                assertEquals(category, section.category());
                assertFalse(section.labelKey().isBlank());
                assertTrue(categoryKeys.add(section.labelKey()), section.labelKey());
                keys.add(section.labelKey());
            }
        }
        assertEquals(15, keys.size());
    }
}
