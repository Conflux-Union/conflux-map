package cn.net.rms.confluxmap.mc.input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.compat.Keys;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import fi.dy.masa.malilib.hotkeys.KeyAction;
import fi.dy.masa.malilib.hotkeys.KeybindSettings;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

final class KeybindActionTest {
    @Test
    void sharedRegistryContainsEveryExistingActionWithUniqueBackendKeys() {
        assertEquals(20, KeybindAction.values().length);
        assertEquals(
            Set.of(
                "toggle_minimap",
                "zoom_in",
                "open_map",
                "cycle_layer",
                "waypoints",
                "new_waypoint",
                "temporary_waypoint",
                "toggle_local_waypoints",
                "open_config",
                "cycle_prediction",
                "turn_left",
                "turn_right",
                "map_up",
                "map_down",
                "map_left",
                "map_right",
                "map_zoom_out",
                "map_zoom_in",
                "map_dimension",
                "reload_prediction"
            ),
            Arrays.stream(KeybindAction.values())
                .map(action -> action.translationKey().substring("key.confluxmap.".length()))
                .collect(Collectors.toSet())
        );
        assertEquals(
            KeybindAction.values().length,
            Arrays.stream(KeybindAction.values()).map(KeybindAction::configName).collect(Collectors.toSet()).size()
        );
    }

    @Test
    void maliLibDefaultsPreserveVanillaDefaults() {
        assertEquals(Keys.Q, KeybindAction.TURN_LEFT.vanillaDefaultKey());
        assertEquals(Keys.E, KeybindAction.TURN_RIGHT.vanillaDefaultKey());
        assertEquals(Keys.R, KeybindAction.MAP_DIMENSION.vanillaDefaultKey());
        assertEquals("Q", KeybindAction.TURN_LEFT.maliLibDefaultKeys());
        assertEquals("E", KeybindAction.TURN_RIGHT.maliLibDefaultKeys());
        assertEquals("R", KeybindAction.MAP_DIMENSION.maliLibDefaultKeys());
        assertEquals("H", KeybindAction.TOGGLE_MINIMAP.maliLibDefaultKeys());
        assertEquals("RIGHT_BRACKET", KeybindAction.CYCLE_ZOOM.maliLibDefaultKeys());
        assertEquals("M", KeybindAction.OPEN_MAP.maliLibDefaultKeys());
        assertEquals("COMMA", KeybindAction.OPEN_CONFIG.maliLibDefaultKeys());
        assertEquals("F9", KeybindAction.RELOAD_PREDICTION.maliLibDefaultKeys());
    }

    @Test
    void unboundVanillaDefaultUsesKeysUnknownAndDetectsPollutedNegativeBindings() {
        assertEquals(Keys.UNKNOWN, KeybindAction.TEMPORARY_WAYPOINT.vanillaDefaultKey());
        assertTrue(Keybinds.hasNegativeKeyboardBinding("key.keyboard.-1"));
        assertTrue(Keybinds.hasNegativeKeyboardBinding("key.keyboard.-100"));
        assertFalse(Keybinds.hasNegativeKeyboardBinding("key.keyboard.unknown"));
        assertFalse(Keybinds.hasNegativeKeyboardBinding("key.keyboard.m"));
        assertFalse(Keybinds.hasNegativeKeyboardBinding(""));
        assertFalse(Keybinds.hasNegativeKeyboardBinding(null));
    }

    //#if MC>=260300
    //$$ @Test
    //$$ void repairNegativeKeyMappingResetsPollutedBindingToUnknown() {
    //$$     final net.minecraft.client.KeyMapping polluted = new net.minecraft.client.KeyMapping(
    //$$         "key.confluxmap.test_polluted",
    //$$         com.mojang.blaze3d.platform.InputConstants.Type.KEYBOARD,
    //$$         Keys.UNKNOWN,
    //$$         Keybinds.CATEGORY
    //$$     );
    //$$     polluted.setKey(com.mojang.blaze3d.platform.InputConstants.getKey("key.keyboard.-1"));
    //$$     assertEquals("key.keyboard.-1", polluted.saveString());
    //$$     assertTrue(Keybinds.repairNegativeKeyMapping(polluted));
    //$$     assertEquals(com.mojang.blaze3d.platform.InputConstants.UNKNOWN.getName(), polluted.saveString());
    //$$     assertFalse(Keybinds.repairNegativeKeyMapping(polluted));
    //$$
    //$$     final net.minecraft.client.KeyMapping valid = new net.minecraft.client.KeyMapping(
    //$$         "key.confluxmap.test_valid",
    //$$         com.mojang.blaze3d.platform.InputConstants.Type.KEYBOARD,
    //$$         Keys.M,
    //$$         Keybinds.CATEGORY
    //$$     );
    //$$     final String before = valid.saveString();
    //$$     assertFalse(Keybinds.repairNegativeKeyMapping(valid));
    //$$     assertEquals(before, valid.saveString());
    //$$ }
    //#endif

    @Test
    void maliLibHotkeysAllowNativeGameKeysToRemainHeld() {
        for (final KeybindAction action : KeybindAction.values()) {
            final KeybindSettings settings = MaliLibHotkeyFactory.settingsFor(action);

            assertTrue(settings.getAllowExtraKeys(), action.configName());
            assertSame(KeyAction.PRESS, settings.getActivateOn(), action.configName());
            assertSame(action.mapOnly() ? KeybindSettings.Context.GUI : KeybindSettings.Context.ANY,
                settings.getContext(), action.configName());
            assertTrue(settings.isOrderSensitive(), action.configName());
            assertFalse(settings.isExclusive(), action.configName());
            assertFalse(settings.shouldCancel(), action.configName());
        }
    }

    @Test
    void theSameBindingsAreRestrictedToTheGameAndTheActiveMap() {
        for (KeybindAction action : KeybindAction.values()) {
            boolean onlyMap = switch (action) {
                case TURN_LEFT, TURN_RIGHT, MAP_DIMENSION, MAP_UP, MAP_DOWN, MAP_LEFT, MAP_RIGHT,
                    MAP_ZOOM_OUT, MAP_ZOOM_IN -> true;
                default -> false;
            };
            assertEquals(!onlyMap, action.acceptsShortcut(true, false), action.name());
            assertTrue(action.acceptsShortcut(false, true), action.name());
            assertFalse(action.acceptsShortcut(false, false), action.name());
        }
    }

    @Test
    void maliLibConfigShortcutAllowsNativeGameKeysToRemainHeld() {
        final KeybindSettings settings = MaliLibHotkeyFactory.configScreenSettings();

        assertTrue(settings.getAllowExtraKeys());
        assertSame(KeyAction.PRESS, settings.getActivateOn());
        assertSame(KeybindSettings.Context.INGAME, settings.getContext());
        assertTrue(settings.isOrderSensitive());
        assertFalse(settings.isExclusive());
        assertFalse(settings.shouldCancel());
    }

    @Test
    void maliLibHotkeysAlwaysYieldToHeldDebugModifierUnlessTheyOwnIt() {
        assertTrue(MaliLibKeybindBackend.shouldDeferToVanillaDebugShortcut(true, false));
        assertFalse(MaliLibKeybindBackend.shouldDeferToVanillaDebugShortcut(true, true));
        assertFalse(MaliLibKeybindBackend.shouldDeferToVanillaDebugShortcut(false, false));
    }

    @Test
    void vanillaMapActionsRespectRemappedModifiersAndDebugKey() {
        // Default bindings: Ctrl+W / Alt+W / F3+W yield to modifier shortcuts.
        assertFalse(Keybinds.allowVanillaMapAction(Keys.W, true, false, false, Keys.F3, false, false));
        assertFalse(Keybinds.allowVanillaMapAction(Keys.W, false, true, false, Keys.F3, false, false));
        assertFalse(Keybinds.allowVanillaMapAction(Keys.W, false, false, true, Keys.F3, false, false));

        // Sneak rebound to Left Control: pressing Left Control or panning while holding Left Control works.
        assertTrue(Keybinds.allowVanillaMapAction(Keys.LEFT_CONTROL, true, false, false, Keys.F3, true, false));
        assertTrue(Keybinds.allowVanillaMapAction(Keys.W, true, false, false, Keys.F3, true, false));

        // Action bound directly to Alt or the debug modifier key still fires when pressed itself.
        assertTrue(Keybinds.allowVanillaMapAction(Keys.LEFT_ALT, false, true, false, Keys.F3, false, true));
        assertTrue(Keybinds.allowVanillaMapAction(Keys.F3, false, false, true, Keys.F3, false, false));
        // Custom debug modifier key (1.21.11+) blocks non-matching keys while held.
        assertFalse(Keybinds.allowVanillaMapAction(Keys.W, false, false, true, Keys.F8, false, false));
        assertTrue(Keybinds.allowVanillaMapAction(Keys.F8, false, false, true, Keys.F8, false, false));
    }

    @Test
    void everyMaliLibHotkeyHasLocalizedDisplayTextAndTooltip() {
        final Map<String, String> english = translations("en_us");
        final Map<String, String> chinese = translations("zh_cn");

        assertTrue(english.containsKey("gui.confluxmap.malilib_hotkeys"));
        assertTrue(chinese.containsKey("gui.confluxmap.malilib_hotkeys"));

        for (final KeybindAction action : KeybindAction.values()) {
            for (final String key : new String[] {action.translationKey(), action.translationKey() + ".comment"}) {
                assertTrue(english.containsKey(key), "missing English translation for " + key);
                assertTrue(chinese.containsKey(key), "missing Chinese translation for " + key);
                assertTrue(!english.get(key).isBlank(), "blank English translation for " + key);
                assertTrue(!chinese.get(key).isBlank(), "blank Chinese translation for " + key);
            }
        }
    }

    @Test
    void vanillaCategoryHasLocalizedDisplayTextForBothCategoryApis() {
        final Map<String, String> english = translations("en_us");
        final Map<String, String> chinese = translations("zh_cn");

        for (final String key : List.of("key.categories.confluxmap", Keybinds.CATEGORY_TRANSLATION_KEY)) {
            assertTrue(english.containsKey(key), "missing English translation for " + key);
            assertTrue(chinese.containsKey(key), "missing Chinese translation for " + key);
            assertTrue(!english.get(key).isBlank(), "blank English translation for " + key);
            assertTrue(!chinese.get(key).isBlank(), "blank Chinese translation for " + key);
        }
    }

    private static Map<String, String> translations(final String locale) {
        final String resource = "/assets/confluxmap/lang/" + locale + ".json";
        final InputStream stream = KeybindActionTest.class.getResourceAsStream(resource);
        assertNotNull(stream, "missing language resource " + resource);
        return new Gson().fromJson(
            new InputStreamReader(stream, StandardCharsets.UTF_8),
            new TypeToken<Map<String, String>>() { }.getType()
        );
    }

    @Test
    void mapDimensionKeyMatchesFullKeyNamesAndSupportsRebindUnbindReset() {
        final String defaultKey = ConfluxConfig.DEFAULT_MAP_DIMENSION_KEY;
        assertTrue(Keybinds.mapDimensionMatches(defaultKey, "key.keyboard.r", false, false));
        assertFalse(Keybinds.mapDimensionMatches(defaultKey, "key.keyboard.b", false, false));
        assertFalse(Keybinds.mapDimensionMatches(defaultKey, "key.keyboard.r", true, false));
        assertFalse(Keybinds.mapDimensionMatches(defaultKey, "key.keyboard.r", false, true));

        final String rebound = "key.keyboard.b";
        assertTrue(Keybinds.mapDimensionMatches(rebound, rebound, false, false));
        assertFalse(Keybinds.mapDimensionMatches(rebound, "key.keyboard.r", false, false));
        assertTrue(Keybinds.mapDimensionMatches("scancode.66", "scancode.66", false, false));
        assertFalse(Keybinds.mapDimensionMatches("scancode.66", "key.keyboard.b", false, false),
            "a scancode binding must not match the ordinary B key");

        assertFalse(Keybinds.mapDimensionMatches("", "key.keyboard.r", false, false));
        assertEquals("", Keybinds.mapDimensionKeyAfterCapture(Keys.ESCAPE, "key.keyboard.r"));
        assertEquals(rebound, Keybinds.mapDimensionKeyAfterCapture(Keys.B, rebound));
        assertEquals(defaultKey, ConfluxConfig.DEFAULT_MAP_DIMENSION_KEY);
        assertTrue(Keybinds.mapDimensionMatches(defaultKey, "key.keyboard.r", false, false));
    }
}
