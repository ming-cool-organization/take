package dev.take.mixin;

import dev.take.AdminPayload;
import dev.take.TakeScreen;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.*;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientCommonNetworkHandler.class)
abstract class AdminClientMixin {
    @Inject(method = "onCustomPayload(Lnet/minecraft/network/packet/s2c/common/CustomPayloadS2CPacket;)V",
            at = @At("HEAD"), cancellable = true)
    private void take$settings(CustomPayloadS2CPacket packet, CallbackInfo ci) {
        if (!(packet.payload() instanceof AdminPayload options)) return;
        ci.cancel();
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.getNetworkHandler() == (Object)this) TakeScreen.receive(client, options);
        });
    }
}
