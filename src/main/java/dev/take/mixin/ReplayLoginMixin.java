package dev.take.mixin;

import dev.take.ReplayLogin;
import net.minecraft.network.RegistryByteBuf;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.playback.ReplayServer", remap = false)
abstract class ReplayLoginMixin {
    @Unique private final ReplayLogin take$login = new ReplayLogin();

    @Inject(method = "handleGamePacket", at = @At("HEAD"), cancellable = true, require = 0)
    private void take$game(RegistryByteBuf packet, CallbackInfo ci) {
        if (take$login.packet(packet)) ci.cancel();
    }

    @Inject(method = "handleCreateLocalPlayer", at = @At("RETURN"), require = 0)
    private void take$spawn(CallbackInfo ci) { take$login.spawned(); }

    @Inject(method = {"handleNextTick", "handleConfigurationPacket"}, at = @At("HEAD"), require = 0)
    private void take$reset(CallbackInfo ci) { take$login.reset(); }
}
