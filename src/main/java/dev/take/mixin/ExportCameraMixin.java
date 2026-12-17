package dev.take.mixin;

import dev.take.FlashbackExport;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class ExportCameraMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void take$view(CallbackInfo ci) {
        FlashbackExport.beforeRender();
    }
}
