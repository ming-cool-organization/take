package dev.take.mixin;

import dev.take.Take;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.handler.EncoderHandler;
import net.minecraft.network.packet.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EncoderHandler.class)
abstract class EncoderMixin {
    @Inject(method = "encode(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/packet/Packet;Lio/netty/buffer/ByteBuf;)V",
            at = @At("RETURN"))
    private void take$encoded(ChannelHandlerContext context, Packet<?> packet, ByteBuf bytes, CallbackInfo ci) {
        Take.encoded(context.channel(), packet, bytes);
    }
}
