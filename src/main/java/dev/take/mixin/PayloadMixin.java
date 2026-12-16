package dev.take.mixin;

import dev.take.AdminPayload;
import java.util.List;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin({CustomPayloadC2SPacket.class, CustomPayloadS2CPacket.class})
abstract class PayloadMixin {
    @ModifyArg(method = "<clinit>", index = 1, at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/network/packet/CustomPayload;createCodec(Lnet/minecraft/network/packet/CustomPayload$CodecFactory;Ljava/util/List;)Lnet/minecraft/network/codec/PacketCodec;"))
    private static <B extends PacketByteBuf> List<CustomPayload.Type<? super B, ?>> take$register(
            List<CustomPayload.Type<? super B, ?>> types) {
        return AdminPayload.codecs(types);
    }
}
