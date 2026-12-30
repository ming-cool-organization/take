package dev.take;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MixinTest {
    @Test void dedicatedServerTransforms() throws Exception {
        for (String type : new String[]{
                "net.minecraft.server.MinecraftServer",
                "net.minecraft.server.network.ServerPlayerEntity",
                "net.minecraft.server.PlayerManager",
                "net.minecraft.network.ClientConnection",
                "net.minecraft.network.handler.EncoderHandler",
                "net.minecraft.server.network.ServerPlayNetworkHandler",
                "net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket",
                "net.minecraft.server.command.CommandManager",
                "net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket",
                "net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket",
                "net.minecraft.network.packet.s2c.play.EntityS2CPacket",
                "net.minecraft.entity.LivingEntity",
                "net.minecraft.advancement.PlayerAdvancementTracker"
        }) {
            Class<?> target = Class.forName(type, false, getClass().getClassLoader());
            assertTrue(java.util.Arrays.stream(target.getDeclaredMethods())
                    .anyMatch(m -> m.getName().contains("take$")), type);
        }
    }
}
