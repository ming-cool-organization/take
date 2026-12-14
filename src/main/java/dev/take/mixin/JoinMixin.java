package dev.take.mixin;

import dev.take.Take;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerManager.class)
abstract class JoinMixin {
    @Inject(method = "onPlayerConnect", at = @At(value = "NEW",
            target = "net/minecraft/network/packet/s2c/play/GameJoinS2CPacket"))
    private void take$join(ClientConnection connection, ServerPlayerEntity player,
                           ConnectedClientData data, CallbackInfo ci) {
        Take.join(((ConnectionAccess) connection).take$getChannel(), player, connection.isLocal());
    }
}
