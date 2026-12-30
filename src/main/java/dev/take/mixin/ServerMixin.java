package dev.take.mixin;

import dev.take.Take;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class ServerMixin {
    @Inject(method = "tick", at = @At("RETURN"))
    private void take$tick(BooleanSupplier keepTicking, CallbackInfo ci) {
        if (!getClass().getName().startsWith("com.moulberry.flashback."))
            Take.tick((MinecraftServer) (Object) this);
    }

    @Inject(method = "shutdown", at = @At("HEAD"))
    private void take$shutdown(CallbackInfo ci) {
        if (!getClass().getName().startsWith("com.moulberry.flashback."))
            Take.shutdown();
    }
}
