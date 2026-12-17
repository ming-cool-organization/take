package dev.take.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.take.FlashbackExport;
import java.util.concurrent.CompletableFuture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.editor.ui.windows.StartExportWindow", remap = false)
abstract class ExportOptionsMixin {
    @Inject(method = "renderVideoOptions", at = @At("TAIL"), require = 0)
    private static void take$options(CallbackInfo ci) {
        FlashbackExport.options();
    }

    @ModifyReturnValue(method = "createExportSettings", at = @At("RETURN"), require = 0)
    private static CompletableFuture<?> take$settings(CompletableFuture<?> settings) {
        return FlashbackExport.remember(settings);
    }
}
