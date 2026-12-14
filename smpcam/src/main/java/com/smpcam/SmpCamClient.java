package com.smpcam;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SmpCamClient implements ClientModInitializer {
    public static final String MOD_ID = "smpcam";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public static SmpCamConfig config = new SmpCamConfig();
    public static CameraMode mode = CameraMode.FIRST_PERSON;

    private static KeyBinding cycleKey;
    private static KeyBinding closerKey;
    private static KeyBinding fartherKey;
    private static KeyBinding smoothingKey;

    @Override
    public void onInitializeClient() {
        config = SmpCamConfig.load();

        String category = "key.categories.smpcam";
        cycleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smpcam.cycle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F6, category));
        closerKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smpcam.closer", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_MINUS, category));
        fartherKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smpcam.farther", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_EQUAL, category));
        smoothingKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smpcam.smoothing", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_U, category));

        // Keys are read every frame, not every tick: a paused Replay Mod replay
        // (and its video renderer) stops client ticks but keeps drawing frames.
        WorldRenderEvents.START.register(ctx -> onTick(MinecraftClient.getInstance()));
        LOGGER.info("SMP Cam loaded");
    }

    /** Distance the camera should sit from the player in the current mode. */
    public static float currentDistance() {
        return mode == CameraMode.DISTANT ? config.distantDistance : config.thirdPersonDistance;
    }

    private static void onTick(MinecraftClient client) {
        syncWithVanillaPerspective(client);

        while (cycleKey.wasPressed()) {
            setMode(client, mode.next());
        }
        while (closerKey.wasPressed()) {
            adjustDistance(client, -0.5f);
        }
        while (fartherKey.wasPressed()) {
            adjustDistance(client, 0.5f);
        }
        while (smoothingKey.wasPressed()) {
            config.distantSmoothing = !config.distantSmoothing;
            config.save();
            CameraSmoother.reset();
            message(client, Text.translatable(config.distantSmoothing
                    ? "smpcam.msg.smoothing_on" : "smpcam.msg.smoothing_off"));
        }
    }

    /** Keep our mode in step when the player uses vanilla F5. */
    private static void syncWithVanillaPerspective(MinecraftClient client) {
        Perspective p = client.options.getPerspective();
        if (p == Perspective.FIRST_PERSON && mode != CameraMode.FIRST_PERSON) {
            mode = CameraMode.FIRST_PERSON;
        } else if (p == Perspective.THIRD_PERSON_BACK && mode == CameraMode.FIRST_PERSON) {
            mode = CameraMode.THIRD_PERSON;
        }
    }

    public static void setMode(MinecraftClient client, CameraMode newMode) {
        mode = newMode;
        client.options.setPerspective(newMode == CameraMode.FIRST_PERSON
                ? Perspective.FIRST_PERSON : Perspective.THIRD_PERSON_BACK);
        CameraSmoother.reset();
        showMode(client);
    }

    private static void adjustDistance(MinecraftClient client, float delta) {
        if (mode == CameraMode.FIRST_PERSON) return;
        if (mode == CameraMode.DISTANT) {
            config.distantDistance = SmpCamConfig.clampDistance(config.distantDistance + delta);
        } else {
            config.thirdPersonDistance = SmpCamConfig.clampDistance(config.thirdPersonDistance + delta);
        }
        config.save();
        showMode(client);
    }

    private static void showMode(MinecraftClient client) {
        Text name = Text.translatable(mode.translationKey());
        if (mode == CameraMode.FIRST_PERSON) {
            message(client, Text.translatable("smpcam.msg.mode", name));
        } else {
            String dist = String.format(java.util.Locale.ROOT, "%.1f", currentDistance());
            message(client, Text.translatable("smpcam.msg.mode_distance", name, dist));
        }
    }

    private static void message(MinecraftClient client, Text text) {
        if (config.showModeMessages && client.inGameHud != null) {
            client.inGameHud.setOverlayMessage(text, false);
        }
    }
}
