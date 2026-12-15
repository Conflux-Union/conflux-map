package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointProto;
import cn.net.rms.confluxmap.mc.net.WebMapClient;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.server.web.ServerSetting;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/** Edits a typed value in the game-channel server settings. */
final class ServerSettingScreen extends ConfluxScreen {
    private final ConfigScreen parent;
    private final String key;
    private final ServerSetting setting;
    private final boolean enable;
    private final List<String> choices;
    private TextFieldWidget field;
    private ButtonWidget apply;
    private int min;
    private int max;
    private int top;

    ServerSettingScreen(final ConfigScreen parent, final ServerSetting setting) {
        super(Texts.translatable("confluxmap.webmap." + setting.key()));
        this.parent = parent;
        this.setting = setting;
        this.key = setting.key();
        this.enable = !Boolean.parseBoolean(WebMapClient.setting(key));
        this.choices = setting.choices();
    }

    static Text optionLabel(final String value) {
        return Texts.translatable("confluxmap.webmap.mode." + value);
    }

    @Override
    protected void init() {
        final int w = Math.min(width - 24, 230);
        final int x = (width - w) / 2;
        top = Math.max(8, height / 2 - (choices.isEmpty() ? 46 : 16 + choices.size() * 12));
        if (setting.requiresConfirmation()) {
            final Text action = Texts.translatable(enable ? "confluxmap.webmap.confirm_on" : "confluxmap.webmap.confirm_off");
            apply = addDrawableChild(Widgets.button(x, top + 46, w, 20, action, ignored -> {
                if (WebMapClient.canEditSettings() && WebMapClient.hasSetting(key)) {
                    WebMapClient.confirmServerSetting(key, enable);
                    onClose();
                }
            }));
            addDrawableChild(Widgets.button(x, top + 70, w, 20, Texts.translatable("gui.cancel"), ignored -> onClose()));
        } else if (choices.isEmpty()) {
            min = setting.min();
            if (key.equals("maxSharedWaypointsPerWorld")) {
                min = parseLimit(WebMapClient.setting("maxSharedWaypointsPerPlayer"), min);
            }
            max = maxLimitFor(key, WebMapClient.setting("maxSharedWaypointsPerWorld"));
            final String current = field == null ? WebMapClient.setting(key) : Widgets.text(field);
            field = addDrawableChild(new TextFieldWidget(this.textRenderer, x, top + 34, w, 20, getTitle()));
            field.setMaxLength(setting.kind() == ServerSetting.Kind.TEXT ? max * 2 : 10);
            Widgets.setText(field, current);
            apply = addDrawableChild(Widgets.button(x, top + 58, w, 20,
                Texts.translatable("confluxmap.webmap.server_apply"), ignored -> applyField()));
            Widgets.setChangedListener(field, ignored -> updateApply());
            setEnterAction(() -> apply.active, this::applyField);
            updateApply();
            //#if MC>=11903
            //$$ setInitialFocus(field);
            //#else
            setFocused(field);
            //#endif
        } else {
            int y = top + 20;
            final String current = WebMapClient.setting(key);
            for (final String choice : choices) {
                final ButtonWidget button = addDrawableChild(Widgets.button(x, y, w, 20,
                    optionLabel(choice), ignored -> submit(choice)));
                button.active = WebMapClient.canEditSettings() && !choice.equals(current);
                y += 24;
            }
        }
    }

    private String selectedValue() {
        final String text = Widgets.text(field).strip();
        if (setting.kind() == ServerSetting.Kind.TEXT) return setting.validText(text) ? text : null;
        try {
            final int value = Integer.parseInt(text);
            return value >= min && value <= max ? Integer.toString(value) : null;
        } catch (final NumberFormatException invalid) {
            return null;
        }
    }

    private void updateApply() {
        apply.active = WebMapClient.canEditSettings() && selectedValue() != null;
    }

    private void applyField() {
        final String value = selectedValue();
        if (value != null) submit(value);
    }

    private void submit(final String value) {
        if (WebMapClient.canEditSettings()) {
            WebMapClient.setServerSetting(key, value);
            onClose();
        }
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float delta) {
        drawCentered(draw, getTitle(), top);
        if (setting.requiresConfirmation()) {
            drawCentered(draw, Texts.translatable("confluxmap.webmap." + key + ".tooltip"), top + 21);
        } else if (setting.kind() == ServerSetting.Kind.TEXT) {
            final String hint = key.equals("restrictionMessage") ? "byte_limit"
                : key.equals("title") ? "title_limit" : "char_limit";
            drawCentered(draw, Texts.translatable("confluxmap.webmap." + hint, max), top + 17);
        } else if (choices.isEmpty()) {
            drawCentered(draw, Texts.translatable("confluxmap.webmap.server_number_range", min, max), top + 17);
        }
    }

    private void drawCentered(final GuiDraw draw, final Text text, final int y) {
        final String label = text.getString();
        draw.drawTextWithShadow(this.textRenderer, label, (width - this.textRenderer.getWidth(label)) / 2, y, 0xFFFFFFFF);
    }

    static int maxLimitFor(final String key, final String maxPerWorldSetting) {
        if (key.equals("maxSharedWaypointsPerPlayer")) {
            return parseLimit(maxPerWorldSetting, SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS);
        }
        return ServerSetting.find(key).max();
    }

    private static int parseLimit(final String text, final int fallback) {
        if (text == null || text.isBlank()) return fallback;
        try {
            return Math.max(1, Integer.parseInt(text.strip()));
        } catch (final NumberFormatException invalid) {
            return fallback;
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (!WebMapClient.canEditSettings()) {
            onClose();
            return;
        }
        if (field != null) {
            Widgets.tick(field);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), parent);
    }
}
