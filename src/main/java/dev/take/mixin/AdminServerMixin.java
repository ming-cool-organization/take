package dev.take.mixin;

import dev.take.AdminPayload;
import dev.take.Take;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.network.packet.c2s.play.ChatMessageC2SPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayNetworkHandler.class)
abstract class AdminServerMixin extends ServerCommonNetworkHandler {
    protected AdminServerMixin(MinecraftServer server, ClientConnection connection, ConnectedClientData clientData) {
        super(server, connection, clientData);
    }

    @Inject(method = "onCustomPayload", at = @At("HEAD"), cancellable = true)
    private void take$settings(CustomPayloadC2SPacket packet, CallbackInfo ci) {
        if (!(packet.payload() instanceof AdminPayload options)) return;
        ci.cancel();
        var handler = (ServerPlayNetworkHandler)(Object)this;
        this.server.execute(() -> {
            if (handler.isConnectionOpen()) options.save(handler.player);
        });
    }

    @Inject(method = "onChatMessage", at = @At("HEAD"))
    private void take$chat(ChatMessageC2SPacket packet, CallbackInfo ci) {
        String message = packet.chatMessage();
        if (message == null || message.isEmpty()) return;
        var handler = (ServerPlayNetworkHandler)(Object)this;
        this.server.execute(() -> {
            if (handler.isConnectionOpen() && handler.player != null)
                Take.onChat(handler.player, message);
        });
    }
}
