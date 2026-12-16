package dev.take;

import io.netty.buffer.Unpooled;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import net.minecraft.registry.DynamicRegistryManager;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AdminTest {
    @Test void roundTripThroughVanillaPacketCodecs() throws Exception {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        var buffer = new RegistryByteBuf(Unpooled.buffer(), DynamicRegistryManager.EMPTY);
        try {
            var settings = Policy.smp(Policy.DEFAULTS);
            settings.setProperty("otherMod", "private");
            var payload = AdminPayload.encode(settings);
            assertFalse(payload.data().contains("private"));
            CustomPayloadS2CPacket.PLAY_CODEC.encode(buffer, new CustomPayloadS2CPacket(payload));
            var received = CustomPayloadS2CPacket.PLAY_CODEC.decode(buffer).payload();
            assertEquals(payload, received);
            CustomPayloadC2SPacket.CODEC.encode(buffer, new CustomPayloadC2SPacket(received));
            var response = CustomPayloadC2SPacket.CODEC.decode(buffer).payload();
            var policy = Policy.parse(assertInstanceOf(AdminPayload.class, response).decode());
            assertTrue(policy.groups() && policy.voiceAll() && policy.all());
            assertEquals(0, buffer.readableBytes());
        } finally { buffer.release(); }
    }

    @Test void rejectPartialOrUnknownOptions() throws Exception {
        assertThrows(IOException.class, () -> new AdminPayload("all=true").decode());
        String settings = AdminPayload.encode(Policy.DEFAULTS).data();
        assertThrows(IOException.class, () -> new AdminPayload(settings + "\nextra=true").decode());
        assertThrows(IllegalArgumentException.class, () -> new AdminPayload(settings + "\ngroups=invalid").decode());
    }
}
