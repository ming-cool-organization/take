package dev.take.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.take.FlashbackExport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.exporting.ExportJob", remap = false)
abstract class ExportJobMixin {
    @WrapMethod(method = "run", require = 0)
    private void take$camera(Operation<Void> original) {
        FlashbackExport.run(this, () -> original.call());
    }
}
