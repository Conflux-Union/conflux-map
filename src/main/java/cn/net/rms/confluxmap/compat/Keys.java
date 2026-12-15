package cn.net.rms.confluxmap.compat;

//#if MC>=260100
//$$ import com.mojang.blaze3d.platform.InputConstants;
//#else
import net.minecraft.client.util.InputUtil;
//#endif
//#if MC>=12109
//$$ import net.minecraft.client.input.KeyInput;
//#endif

/**
 * Keyboard key and modifier codes compared against raw screen key events.
 *
 * <p>Through 26.2 these are GLFW key symbols. 26.3 replaced GLFW with SDL and moved the codes
 * onto {@code InputConstants} with SDL values and a few renamed spellings (ENTER becomes
 * RETURN, KP_ENTER becomes NUMPADENTER, RIGHT_BRACKET becomes RBRACKET); "unknown" delegates to
 * {@code InputConstants.UNKNOWN.getValue()} (0 on 26.3 SDL, -1 on GLFW).
 * The SDL codes are not compile-time constants, so switch-case labels over these values are
 * not allowed - use {@code ==} comparisons instead.
 */
public final class Keys {
    //#if MC>=260300
    //$$ public static final int R = InputConstants.KEY_R;
    //$$ public static final int TAB = InputConstants.KEY_TAB;
    //$$ public static final int SPACE = InputConstants.KEY_SPACE;
    //$$ public static final int A = InputConstants.KEY_A;
    //$$ public static final int W = InputConstants.KEY_W;
    //$$ public static final int S = InputConstants.KEY_S;
    //$$ public static final int D = InputConstants.KEY_D;
    //$$ public static final int LEFT_SHIFT = InputConstants.KEY_LSHIFT;
    //$$ public static final int RIGHT_SHIFT = InputConstants.KEY_RSHIFT;
    //$$ public static final int LEFT_CONTROL = InputConstants.KEY_LCONTROL;
    //$$ public static final int RIGHT_CONTROL = InputConstants.KEY_RCONTROL;
    //$$ public static final int LEFT_ALT = InputConstants.KEY_LALT;
    //$$ public static final int RIGHT_ALT = InputConstants.KEY_RALT;
    //$$ public static final int LEFT_SUPER = InputConstants.KEY_LGUI;
    //$$ public static final int RIGHT_SUPER = InputConstants.KEY_RGUI;
    //$$ public static final int B = InputConstants.KEY_B;
    //$$ public static final int COMMA = InputConstants.KEY_COMMA;
    //$$ public static final int DIGIT_1 = InputConstants.KEY_1;
    //$$ public static final int DIGIT_2 = InputConstants.KEY_2;
    //$$ public static final int DIGIT_3 = InputConstants.KEY_3;
    //$$ public static final int DIGIT_4 = InputConstants.KEY_4;
    //$$ public static final int DIGIT_5 = InputConstants.KEY_5;
    //$$ public static final int DIGIT_6 = InputConstants.KEY_6;
    //$$ public static final int DIGIT_7 = InputConstants.KEY_7;
    //$$ public static final int DIGIT_8 = InputConstants.KEY_8;
    //$$ public static final int DIGIT_9 = InputConstants.KEY_9;
    //$$ public static final int DOWN = InputConstants.KEY_DOWN;
    //$$ public static final int ENTER = InputConstants.KEY_RETURN;
    //$$ public static final int ESCAPE = InputConstants.KEY_ESCAPE;
    //$$ public static final int F3 = InputConstants.KEY_F3;
    //$$ public static final int F8 = InputConstants.KEY_F8;
    //$$ public static final int F9 = InputConstants.KEY_F9;
    //$$ public static final int H = InputConstants.KEY_H;
    //$$ public static final int J = InputConstants.KEY_J;
    //$$ public static final int KP_ENTER = InputConstants.KEY_NUMPADENTER;
    //$$ public static final int LEFT = InputConstants.KEY_LEFT;
    //$$ public static final int M = InputConstants.KEY_M;
    //$$ public static final int P = InputConstants.KEY_P;
    //$$ public static final int RIGHT = InputConstants.KEY_RIGHT;
    //$$ public static final int RIGHT_BRACKET = InputConstants.KEY_RBRACKET;
    //$$ public static final int U = InputConstants.KEY_U;
    //$$ public static final int UP = InputConstants.KEY_UP;
    //$$ public static final int Y = InputConstants.KEY_Y;
    //$$ public static final int Z = InputConstants.KEY_Z;
    //$$ public static final int UNKNOWN = InputConstants.UNKNOWN.getValue();
    //$$ public static final int MOD_CONTROL = InputConstants.MOD_CONTROL;
    //$$ public static final int MOD_SHIFT = InputConstants.MOD_SHIFT;
    //$$ public static final int MOD_ALT = InputConstants.MOD_ALT;
    //$$ public static final int MOD_SUPER = InputConstants.MOD_SUPER;
    //#else
    public static final int R = org.lwjgl.glfw.GLFW.GLFW_KEY_R;
    public static final int TAB = org.lwjgl.glfw.GLFW.GLFW_KEY_TAB;
    public static final int SPACE = org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE;
    public static final int A = org.lwjgl.glfw.GLFW.GLFW_KEY_A;
    public static final int W = org.lwjgl.glfw.GLFW.GLFW_KEY_W;
    public static final int S = org.lwjgl.glfw.GLFW.GLFW_KEY_S;
    public static final int D = org.lwjgl.glfw.GLFW.GLFW_KEY_D;
    public static final int LEFT_SHIFT = org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SHIFT;
    public static final int RIGHT_SHIFT = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_SHIFT;
    public static final int LEFT_CONTROL = org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_CONTROL;
    public static final int RIGHT_CONTROL = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_CONTROL;
    public static final int LEFT_ALT = org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_ALT;
    public static final int RIGHT_ALT = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_ALT;
    public static final int LEFT_SUPER = org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SUPER;
    public static final int RIGHT_SUPER = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_SUPER;
    public static final int B = org.lwjgl.glfw.GLFW.GLFW_KEY_B;
    public static final int COMMA = org.lwjgl.glfw.GLFW.GLFW_KEY_COMMA;
    public static final int DIGIT_1 = org.lwjgl.glfw.GLFW.GLFW_KEY_1;
    public static final int DIGIT_2 = org.lwjgl.glfw.GLFW.GLFW_KEY_2;
    public static final int DIGIT_3 = org.lwjgl.glfw.GLFW.GLFW_KEY_3;
    public static final int DIGIT_4 = org.lwjgl.glfw.GLFW.GLFW_KEY_4;
    public static final int DIGIT_5 = org.lwjgl.glfw.GLFW.GLFW_KEY_5;
    public static final int DIGIT_6 = org.lwjgl.glfw.GLFW.GLFW_KEY_6;
    public static final int DIGIT_7 = org.lwjgl.glfw.GLFW.GLFW_KEY_7;
    public static final int DIGIT_8 = org.lwjgl.glfw.GLFW.GLFW_KEY_8;
    public static final int DIGIT_9 = org.lwjgl.glfw.GLFW.GLFW_KEY_9;
    public static final int DOWN = org.lwjgl.glfw.GLFW.GLFW_KEY_DOWN;
    public static final int ENTER = org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;
    public static final int ESCAPE = org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;
    public static final int F3 = org.lwjgl.glfw.GLFW.GLFW_KEY_F3;
    public static final int F8 = org.lwjgl.glfw.GLFW.GLFW_KEY_F8;
    public static final int F9 = org.lwjgl.glfw.GLFW.GLFW_KEY_F9;
    public static final int H = org.lwjgl.glfw.GLFW.GLFW_KEY_H;
    public static final int J = org.lwjgl.glfw.GLFW.GLFW_KEY_J;
    public static final int KP_ENTER = org.lwjgl.glfw.GLFW.GLFW_KEY_KP_ENTER;
    public static final int LEFT = org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT;
    public static final int M = org.lwjgl.glfw.GLFW.GLFW_KEY_M;
    public static final int P = org.lwjgl.glfw.GLFW.GLFW_KEY_P;
    public static final int RIGHT = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT;
    public static final int RIGHT_BRACKET = org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_BRACKET;
    public static final int U = org.lwjgl.glfw.GLFW.GLFW_KEY_U;
    public static final int UP = org.lwjgl.glfw.GLFW.GLFW_KEY_UP;
    public static final int Y = org.lwjgl.glfw.GLFW.GLFW_KEY_Y;
    public static final int Z = org.lwjgl.glfw.GLFW.GLFW_KEY_Z;
    public static final int UNKNOWN = org.lwjgl.glfw.GLFW.GLFW_KEY_UNKNOWN;
    public static final int MOD_CONTROL = org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL;
    public static final int MOD_SHIFT = org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT;
    public static final int MOD_ALT = org.lwjgl.glfw.GLFW.GLFW_MOD_ALT;
    public static final int MOD_SUPER = org.lwjgl.glfw.GLFW.GLFW_MOD_SUPER;
    //#endif

    //#if MC>=260300
    //$$ public static boolean isKeyDown(final int key) {
    //$$     return InputConstants.isKeyDown(key);
    //$$ }
    //#elseif MC>=260100
    //$$ public static boolean isKeyDown(final int key) {
    //$$     return com.mojang.blaze3d.platform.InputConstants.isKeyDown(
    //$$         net.minecraft.client.Minecraft.getInstance().getWindow(), key
    //$$     );
    //$$ }
    //#elseif MC>=12109
    //$$ public static boolean isKeyDown(final int key) {
    //$$     return net.minecraft.client.util.InputUtil.isKeyPressed(
    //$$         net.minecraft.client.MinecraftClient.getInstance().getWindow(), key
    //$$     );
    //$$ }
    //#else
    public static boolean isKeyDown(final int key) {
        return net.minecraft.client.util.InputUtil.isKeyPressed(
            net.minecraft.client.MinecraftClient.getInstance().getWindow().getHandle(), key
        );
    }
    //#endif

    //#if MC>=12109
    //$$ /** Translation key for a captured key event (e.g. {@code key.keyboard.r}). */
    //$$ public static String keyName(final KeyInput input) {
    //#if MC>=260100
    //$$     return InputConstants.getKey(input).getName();
    //#else
    //$$     return InputUtil.fromKeyCode(input).getTranslationKey();
    //#endif
    //$$ }
    //#else
    public static String keyName(final int keyCode, final int scanCode) {
        return InputUtil.fromKeyCode(keyCode, scanCode).getTranslationKey();
    }
    //#endif

    /** Minecraft's localized display text for a saved key translation name. */
    public static String keyDisplayName(final String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        try {
            //#if MC>=260100
            //$$ return InputConstants.getKey(name).getDisplayName().getString();
            //#else
            return InputUtil.fromTranslationKey(name).getLocalizedText().getString();
            //#endif
        } catch (final LinkageError | RuntimeException unavailable) {
            return name;
        }
    }

    /** Resolves a saved key translation name to the current version's key code. */
    public static int keyCodeFromName(final String name) {
        if (name == null || name.isBlank()) {
            return UNKNOWN;
        }
        try {
            //#if MC>=260100
            //$$ return InputConstants.getKey(name).getValue();
            //#else
            return InputUtil.fromTranslationKey(name).getCode();
            //#endif
        } catch (final LinkageError | RuntimeException unavailable) {
            return fallbackKeyCode(name);
        }
    }

    /** Headless test fallback for the simple letter/digit names the settings UI writes. */
    private static int fallbackKeyCode(final String name) {
        final String prefix = "key.keyboard.";
        if (!name.startsWith(prefix) || name.length() != prefix.length() + 1) {
            return UNKNOWN;
        }
        final char key = Character.toLowerCase(name.charAt(prefix.length()));
        //#if MC>=260300
        //$$ if (key >= 'a' && key <= 'z') return 4 + (key - 'a');
        //$$ if (key >= '1' && key <= '9') return 30 + (key - '1');
        //$$ return key == '0' ? 39 : UNKNOWN;
        //#else
        if (key >= 'a' && key <= 'z') return Character.toUpperCase(key);
        if (key >= '0' && key <= '9') return key;
        return UNKNOWN;
        //#endif
    }

    private Keys() {
    }
}
