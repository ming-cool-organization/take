package dev.take.mixin;

import dev.take.TakeScreen;
import net.minecraft.client.Keyboard;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Keyboard.class)
abstract class KeyboardMixin {
    @Inject(method = "onKey", at = @At("HEAD"))
    private void take$key(long window, int key, int scanCode, int action, int modifiers, CallbackInfo ci) {
        var client = MinecraftClient.getInstance();
        if (key == GLFW.GLFW_KEY_F8 && action == GLFW.GLFW_PRESS && window == client.getWindow().getHandle()
                && client.currentScreen == null && client.player != null)
            TakeScreen.open(client, null);
    }
}
