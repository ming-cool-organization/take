package dev.take;

import com.mojang.brigadier.CommandDispatcher;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.DataInputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LocalCaptureTest {
    @Test void registersControls() {
        CommandDispatcher<ServerCommandSource> dispatcher = new CommandDispatcher<>();
        Take.register(dispatcher);
        for (String action : List.of("smp", "config", "start", "stop", "pause", "resume", "status", "clip", "diagnostics"))
            assertNotNull(dispatcher.findNode(List.of("take", action)).getCommand(), action);
        assertNotNull(dispatcher.findNode(List.of("take", "mark", "label")).getCommand());
        assertNotNull(dispatcher.findNode(List.of("take", "export", "session")).getCommand());
    }

    @Test void terrainBurstsAreDeferredUntilUnloadOrDimensionChange() {
        var rec = new Recording(UUID.randomUUID(), List.of(), new byte[]{2});
        rec.packet(new byte[]{1}, true);
        rec.packet(new byte[4 << 20], false);
        rec.terrain(Archive.CHUNK, 41L, new byte[]{1});
        rec.terrain(Archive.CHUNK, 42L, new byte[]{1});
        assertFalse(rec.canBackfill());
        assertEquals(Set.of(41L, 42L), rec.initialChunks);
        rec.terrain(Segments.FORGET, 41L, new byte[0]);
        assertEquals(Set.of(42L), rec.initialChunks);
        rec.terrain(Segments.RESET, 0L, new byte[]{3});
        assertTrue(rec.initialChunks.isEmpty());
        assertTrue(rec.active());
    }

    @Test void capturesHostBundleOnceWithoutChangingClientPackets(@TempDir Path dir) throws Exception {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        EmbeddedChannel host = new EmbeddedChannel(new LocalCapture(DynamicRegistryManager.EMPTY));
        Recording rec = new Recording(UUID.randomUUID(), List.of(), new byte[]{2});
        host.attr(Take.KEY).set(rec);
        rec.packet(new byte[]{1}, true);
        try {
            var bundle = new BundleS2CPacket(List.of(new WorldTimeUpdateS2CPacket(500, 600, true),
                    new EntityS2CPacket.MoveRelative(9, (short)1, (short)2, (short)3, true),
                    new GameMessageS2CPacket(Text.literal("private"), false)));
            host.writeOutbound(bundle);
            assertSame(bundle, host.readOutbound());
            assertEquals(Set.of(9), rec.takeMoved());
            rec.tick(null);
            rec.stop(null);
            host.writeOutbound(bundle);
            assertSame(bundle, host.readOutbound());
            rec.write(dir);
            assertTrue(rec.committed);
            try (ZipFile file = new ZipFile(dir.toFile().listFiles()[0])) {
                var in = new DataInputStream(file.getInputStream(file.getEntry("c0.flashback")));
                in.readInt();
                for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
                in.skipNBytes(in.readInt());
                assertEquals(Archive.GAME, in.readByte());
                assertEquals(17, in.readInt());
                in.readUnsignedByte();
                assertEquals(500, in.readLong());
                assertEquals(600, in.readLong());
                assertEquals(Archive.TICK, in.readByte());
                assertEquals(0, in.readInt());
                assertEquals(-1, in.read());
            }
        } finally { host.finishAndReleaseAll(); }
    }

    @Test void idleHostRetainsOnlyVisibleEntitiesForManualStart() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        var host = new EmbeddedChannel(new LocalCapture(DynamicRegistryManager.EMPTY));
        try {
            var view = new PlayerView(host);
            host.attr(PlayerView.KEY).set(view);
            for (int id : new int[]{5, 9}) {
                var spawn = new EntitySpawnS2CPacket(id, UUID.randomUUID(), 0, 0, 0, 0, 0,
                        net.minecraft.entity.EntityType.COW, 0, net.minecraft.util.math.Vec3d.ZERO, 0);
                host.writeOutbound(spawn);
                assertSame(spawn, host.readOutbound());
            }
            host.writeOutbound(new EntitiesDestroyS2CPacket(5));
            host.writeOutbound(new WorldTimeUpdateS2CPacket(1, 2, true));
            var rec = new Recording(UUID.randomUUID(), List.of(), new byte[]{1});
            view.resume(rec);
            assertEquals(Set.of(9), rec.tracked);
            assertNull(host.attr(Take.KEY).get());
        } finally { host.finishAndReleaseAll(); }
    }
}
