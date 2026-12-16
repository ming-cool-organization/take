package dev.take;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MixinTest {
    @Test void dedicatedServerTransforms() throws Exception {
        for (String type : new String[]{"net.minecraft.server.MinecraftServer", "net.minecraft.server.network.ServerPlayerEntity", "net.minecraft.server.PlayerManager",
                "net.minecraft.network.ClientConnection", "net.minecraft.network.handler.EncoderHandler"}) {
            Class<?> target = Class.forName(type, false, getClass().getClassLoader());
            assertTrue(java.util.Arrays.stream(target.getDeclaredMethods())
                    .anyMatch(m -> m.getName().contains("take$")), type);
        }
    }
}
