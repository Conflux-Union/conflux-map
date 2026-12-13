package cn.net.rms.confluxmap.mc.input;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.Texts;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import fi.dy.masa.malilib.config.ConfigManager;
import fi.dy.masa.malilib.config.ConfigUtils;
import fi.dy.masa.malilib.config.IConfigHandler;
import fi.dy.masa.malilib.config.options.ConfigHotkey;
import fi.dy.masa.malilib.event.InputEventHandler;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.hotkeys.IKeybind;
import fi.dy.masa.malilib.hotkeys.IKeybindManager;
import fi.dy.masa.malilib.hotkeys.IKeybindProvider;
import fi.dy.masa.malilib.hotkeys.KeybindMulti;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;

/** Loaded only after Fabric Loader confirms that MaliLib is present. */
final class MaliLibKeybindBackend implements IKeybindProvider, IConfigHandler {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String HOTKEYS_KEY = "hotkeys";

    private final Path configFile;
    private final IKeybind configScreenKeybind;
    private final IKeybind openMapKeybind;
    private final List<ConfigHotkey> hotkeys;
    private boolean configScreenRegistered;
    private String configScreenStorageKey = "";

    static MaliLibKeybindBackend register(final KeybindActionHandler actionHandler) {
        final MaliLibKeybindBackend backend = new MaliLibKeybindBackend(actionHandler);
        ConfigManager.getInstance().registerConfigHandler(ConfluxMapMod.ID, backend);
        backend.load();
        InputEventHandler.getKeybindManager().registerKeybindProvider(backend);
        backend.configScreenRegistered = MaliLibConfigScreenRegistrar.register(backend::createHotkeyScreen);
        return backend;
    }

    private MaliLibKeybindBackend(final KeybindActionHandler actionHandler) {
        configFile = FabricLoader.getInstance().getConfigDir()
            .resolve(ConfluxMapMod.ID)
            .resolve("malilib-hotkeys.json");
        configScreenKeybind = KeybindMulti.fromStorageString(
            "", MaliLibHotkeyFactory.configScreenSettings()
        );
        configScreenKeybind.setCallback((keyAction, keybind) -> {
            openHotkeyScreen();
            return true;
        });
        final ArrayList<ConfigHotkey> orderedHotkeys = new ArrayList<>();
        IKeybind detectedOpenMapKeybind = null;
        for (final KeybindAction action : KeybindAction.values()) {
            final ConfigHotkey hotkey = MaliLibHotkeyFactory.create(action);
            hotkey.getKeybind().setCallback((keyAction, keybind) -> {
                //#if MC>=260300
                //$$ // Map screens dispatch their bindings after text fields and modal controls.
                //$$ if (action.mapOnly() || Minecraft.getInstance().gui.screen() instanceof
                //$$         cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen) return false;
                //#endif
                if (shouldDeferToVanillaDebugShortcut(keybind)) {
                    return false;
                }
                return actionHandler.trigger(action);
            });
            orderedHotkeys.add(hotkey);
            if (action == KeybindAction.OPEN_MAP) {
                detectedOpenMapKeybind = hotkey.getKeybind();
            }
        }
        openMapKeybind = Objects.requireNonNull(detectedOpenMapKeybind, "open map hotkey");
        hotkeys = Collections.unmodifiableList(orderedHotkeys);
    }

    private static boolean shouldDeferToVanillaDebugShortcut(final IKeybind keybind) {
        final MinecraftClient client = MinecraftClient.getInstance();
        final int debugModifierKey = debugModifierKey(client);
        return shouldDeferToVanillaDebugShortcut(
            KeybindMulti.isKeyDown(debugModifierKey),
            keybind.getKeys().contains(debugModifierKey)
        );
    }

    static boolean shouldDeferToVanillaDebugShortcut(
        final boolean debugModifierHeld,
        final boolean keybindOwnsDebugModifier
    ) {
        return debugModifierHeld && !keybindOwnsDebugModifier;
    }

    private static int debugModifierKey(final MinecraftClient client) {
        //#if MC>=12111
        //$$ return KeybindMulti.getKeyCode(client.options.debugModifierKey);
        //#else
        return cn.net.rms.confluxmap.compat.Keys.F3;
        //#endif
    }

    //#if MC>=260300
    //$$ IKeybind binding(KeybindAction action) {
    //$$     return hotkeys.get(action.ordinal()).getKeybind();
    //$$ }
    //$$
    //$$ void rebind(KeybindAction action, String value) {
    //$$     binding(action).setValueFromString(value);
    //$$     InputEventHandler.getKeybindManager().updateUsedKeys();
    //$$     save();
    //$$ }
    //#endif

    //#if MC>=260300
    //$$ String storage(List<Integer> codes) {
    //$$     // 26.3 supplies SDL scan codes. Pair with the ScanCodes parser in setValueFromString.
    //$$     return codes.stream().map(KeybindMulti::getStorageStringForScanCode)
    //$$         .collect(java.util.stream.Collectors.joining(","));
    //$$ }
    //$$
    //$$ // Use the live MaliLib keys even when their normal context is INGAME. A longer chord wins.
    //$$ KeybindAction mapMatch(int code, java.util.Set<Integer> held) {
    //$$     KeybindAction best = null;
    //$$     int length = 0;
    //$$     for (var action : KeybindAction.values()) {
    //$$         var bind = binding(action);
    //$$         var keys = bind.getKeys();
    //$$         if (keys.size() <= length || !keys.contains(code) || shouldDeferToVanillaDebugShortcut(bind)) continue;
    //$$         if (bind.getSettings().isOrderSensitive() && keys.getLast() != code) continue;
    //$$         if (!bind.getSettings().getAllowExtraKeys() && !keys.containsAll(held)) continue;
    //$$         // SDL polling also covers keys held before the map opened.
    //$$         if (keys.stream().allMatch(k -> k == code || held.contains(k) || KeybindMulti.isKeyDown(k))) {
    //$$             best = action;
    //$$             length = keys.size();
    //$$         }
    //$$     }
    //$$     return best;
    //$$ }
    //#endif

    void openHotkeyScreen() {
        GuiBase.openGui(createHotkeyScreen());
    }

    private MaliLibHotkeyScreen createHotkeyScreen() {
        return new MaliLibHotkeyScreen(hotkeys);
    }

    boolean requiresVanillaConfigShortcut() {
        return !configScreenRegistered;
    }

    String openMapKeyDisplayName() {
        return openMapKeybind.getKeysDisplayString();
    }

    void syncConfigScreenKey(final KeyBinding vanillaHint) {
        if (!requiresVanillaConfigShortcut()) {
            return;
        }
        final String storageKey = MaliLibShortcutKey.storageKey(
            KeybindMulti.getKeyCode(vanillaHint),
            //#if MC>=260300
            //$$ KeybindMulti::getStorageStringForScanCode
            //#else
            KeybindMulti::getStorageStringForKeyCode
            //#endif
        );
        if (storageKey.equals(configScreenStorageKey)) {
            return;
        }
        configScreenStorageKey = storageKey;
        configScreenKeybind.setValueFromString(storageKey);
        InputEventHandler.getKeybindManager().updateUsedKeys();
    }

    @Override
    public void addKeysToMap(final IKeybindManager manager) {
        if (requiresVanillaConfigShortcut()) {
            // Old MaliLib versions have no config-screen registry, so this compatibility key
            // must precede gameplay hotkeys when both use the same input.
            manager.addKeybindToMap(configScreenKeybind);
        }
        for (final ConfigHotkey hotkey : hotkeys) {
            manager.addKeybindToMap(hotkey.getKeybind());
        }
    }

    @Override
    public void addHotkeys(final IKeybindManager manager) {
        manager.addHotkeysForCategory(
            "Conflux Map",
            Texts.translatable("key.confluxmap.malilib.category").getString(),
            hotkeys
        );
    }

    @Override
    public void onConfigsChanged() {
        save();
    }

    @Override
    public void load() {
        final boolean existed = Files.exists(configFile);
        try {
            final JsonObject root = !existed ? new JsonObject() : GSON.fromJson(
                Files.readString(configFile, StandardCharsets.UTF_8),
                JsonObject.class
            );
            if (root == null) {
                throw new IOException("empty config");
            }
            final var app = cn.net.rms.confluxmap.ConfluxMapClient.get();
            final boolean migrated = app != null && app.waypointListMemory() != null
                && cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.importTemporaryHotkey(
                    root, app.waypointListMemory().options().temporaryKeys);
            ConfigUtils.readHotkeys(root, HOTKEYS_KEY, hotkeys);
            if (!existed || migrated) save();
        } catch (final IOException | RuntimeException e) {
            ConfluxMapMod.LOGGER.warn(
                "MaliLib hotkey config {} is unreadable ({}); keeping defaults",
                configFile,
                e.toString()
            );
        }
    }

    @Override
    public void save() {
        final JsonObject root = new JsonObject();
        ConfigUtils.writeHotkeys(root, HOTKEYS_KEY, hotkeys);
        try {
            Files.createDirectories(configFile.getParent());
            final Path tmp = configFile.resolveSibling(configFile.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(root), StandardCharsets.UTF_8);
            move(tmp, configFile);
        } catch (final IOException e) {
            ConfluxMapMod.LOGGER.error("Failed to save MaliLib hotkeys to {}", configFile, e);
        }
    }

    private static void move(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
