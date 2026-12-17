package dev.take;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.handler.EncoderHandler;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.network.state.PlayStateFactories;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.text.Text;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class EncoderTest {
    @Test void realPlayCodecAndFiltering(@TempDir Path root) throws Exception {
        verifyCapture(root, false);
    }

    @Test void hostWithNetworkEncoderCapturesOnlyOnce(@TempDir Path root) throws Exception {
        verifyCapture(root, true);
    }

    private void verifyCapture(Path root, boolean host) throws Exception {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        var state = PlayStateFactories.S2C.bind(RegistryByteBuf.makeFactory(DynamicRegistryManager.EMPTY));
        var channel = new EmbeddedChannel(new EncoderHandler<>(state));
        if (host) channel.pipeline().addLast(new LocalCapture(DynamicRegistryManager.EMPTY));
        Recording rec = new Recording(UUID.randomUUID(), List.of(), new byte[]{1});
        rec.packet(new byte[]{0}, true);
        rec.packet(new byte[]{0}, true); // duplicate login must not follow the local spawn
        channel.attr(Take.KEY).set(rec);
        try {
            channel.writeOutbound(new GameMessageS2CPacket(Text.literal("do not record"), false));
            channel.writeOutbound(new EntityS2CPacket.MoveRelative(300, (short)1, (short)2, (short)3, true));
            channel.writeOutbound(new WorldTimeUpdateS2CPacket(500, 600, true));
            assertEquals(Set.of(300), rec.takeMoved());
            rec.moved(300);
            rec.moved(300);
            assertEquals(Set.of(300), rec.takeMoved());
            assertTrue(rec.takeMoved().isEmpty());
            byte[] expected = null;
            for (int i = 0; i < 3; i++) {
                ByteBuf packet = channel.readOutbound();
                try {
                    assertEquals(0, packet.readerIndex());
                    expected = new byte[packet.readableBytes()];
                    packet.getBytes(0, expected);
                    if (i == 2) assertInstanceOf(WorldTimeUpdateS2CPacket.class, state.codec().decode(packet));
                } finally { packet.release(); }
            }
            rec.tick(null);
            rec.stop(null);
            rec.write(root);
            try (ZipFile zip = new ZipFile(root.toFile().listFiles()[0])) {
                var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
                in.readInt();
                for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
                in.skipNBytes(in.readInt());
                assertEquals(Archive.GAME, in.readByte());
                assertArrayEquals(expected, in.readNBytes(in.readInt()));
                assertEquals(Archive.TICK, in.readByte());
            }
        } finally { channel.finishAndReleaseAll(); }
    }
}
