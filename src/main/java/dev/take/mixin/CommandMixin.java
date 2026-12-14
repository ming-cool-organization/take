package dev.take.mixin;

import dev.take.Take;
import net.minecraft.server.command.CommandManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CommandManager.class)
abstract class CommandMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void take$register(CallbackInfo ci) {
        Take.register(((CommandManager) (Object) this).getDispatcher());
    }
}
