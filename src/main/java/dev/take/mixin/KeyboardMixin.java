package dev.take.mixin;

import dev.take.TakeKeys;
import dev.take.TakeScreen;
import net.minecraft.client.Keyboard;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Keyboard.class)
abstract class KeyboardMixin {
    @Shadow @Final private MinecraftClient client;

    @Inject(method = "onKey", at = @At("HEAD"), cancellable = true)
    private void take$key(long window, int key, int scanCode, int action, int modifiers, CallbackInfo ci) {
        if (action != GLFW.GLFW_PRESS || modifiers != 0 || key == GLFW.GLFW_KEY_UNKNOWN
                || window != client.getWindow().getHandle()
                || client.currentScreen != null || client.player == null) return;
        if (key == TakeKeys.menuKey()) {
            TakeScreen.open(client, null);
            ci.cancel();
        } else if (key == TakeKeys.clipKey()) {
            var handler = client.getNetworkHandler();
            if (handler != null) {
                var root = handler.getCommandDispatcher().getRoot().getChild("take");
                if (root != null && root.getChild("clip") != null) {
                    handler.sendChatCommand("take clip");
                    ci.cancel();
                }
            }
        }
    }
}
