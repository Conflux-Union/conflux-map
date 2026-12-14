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
import java.util.EnumMap;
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
    private final EnumMap<KeybindAction, IKeybind> mapKeys = new EnumMap<>(KeybindAction.class);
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
            orderedHotkeys.add(hotkey);
            if (action.mapOnly()) {
                mapKeys.put(action, hotkey.getKeybind());
                continue;
            }
            hotkey.getKeybind().setCallback((keyAction, keybind) -> {
                if (shouldDeferToVanillaDebugShortcut(keybind)) {
                    return false;
                }
                return actionHandler.trigger(action);
            });
            if (action == KeybindAction.OPEN_MAP) {
                detectedOpenMapKeybind = hotkey.getKeybind();
            }
        }
        openMapKeybind = Objects.requireNonNull(detectedOpenMapKeybind, "open map hotkey");
        hotkeys = Collections.unmodifiableList(orderedHotkeys);
    }

    boolean matchesMapKey(
        final KeybindAction action,
        final int key,
        final boolean controlDown,
        final boolean altDown
    ) {
        final IKeybind keybind = mapKeys.get(action);
        if (keybind == null || shouldDeferToVanillaDebugShortcut(keybind)) {
            return false;
        }
        final List<Integer> keys = keybind.getKeys();
        if (!keys.contains(key) || !keybind.isKeybindHeld()) {
            return false;
        }
        if (controlDown && !containsAny(
            keys,
            cn.net.rms.confluxmap.compat.Keys.LEFT_CONTROL,
            cn.net.rms.confluxmap.compat.Keys.RIGHT_CONTROL,
            cn.net.rms.confluxmap.compat.Keys.LEFT_SUPER,
            cn.net.rms.confluxmap.compat.Keys.RIGHT_SUPER
        )) {
            return false;
        }
        if (altDown && !containsAny(
            keys,
            cn.net.rms.confluxmap.compat.Keys.LEFT_ALT,
            cn.net.rms.confluxmap.compat.Keys.RIGHT_ALT
        )) {
            return false;
        }
        return true;
    }

    private static boolean containsAny(final List<Integer> keys, final int... candidates) {
        for (final int candidate : candidates) {
            if (keys.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    boolean mapChordContains(final KeybindAction action, final int key) {
        final IKeybind keybind = mapKeys.get(action);
        return keybind != null && keybind.getKeys().contains(key);
    }

    boolean mapChordSubsumes(final KeybindAction wider, final KeybindAction narrower) {
        if (wider == narrower) {
            return false;
        }
        final IKeybind widerBind = mapKeys.get(wider);
        final IKeybind narrowerBind = mapKeys.get(narrower);
        if (widerBind == null || narrowerBind == null) {
            return false;
        }
        final List<Integer> widerKeys = widerBind.getKeys();
        final List<Integer> narrowerKeys = narrowerBind.getKeys();
        return !narrowerKeys.isEmpty()
            && widerKeys.size() > narrowerKeys.size()
            && widerKeys.containsAll(narrowerKeys);
    }

    int mapChordSize(final KeybindAction action) {
        final IKeybind keybind = mapKeys.get(action);
        return keybind == null ? 0 : keybind.getKeys().size();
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
            KeybindMulti::getStorageStringForKeyCode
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
