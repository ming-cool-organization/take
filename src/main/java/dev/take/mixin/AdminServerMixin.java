package dev.take.mixin;

import dev.take.AdminPayload;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.server.network.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayNetworkHandler.class)
abstract class AdminServerMixin {
    @Inject(method = "onCustomPayload", at = @At("HEAD"), cancellable = true)
    private void take$settings(CustomPayloadC2SPacket packet, CallbackInfo ci) {
        if (!(packet.payload() instanceof AdminPayload options)) return;
        ci.cancel();
        var handler = (ServerPlayNetworkHandler)(Object)this;
        handler.player.getServerWorld().getServer().execute(() -> {
            if (handler.isConnectionOpen()) options.save(handler.player);
        });
    }
}
