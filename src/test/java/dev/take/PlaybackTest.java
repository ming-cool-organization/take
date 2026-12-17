package dev.take;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackTest {
    @Test void duplicateAfterSpawnIsConsumedButOtherLoginsSurvive() {
        var guard = new ReplayLogin();
        var packet = Unpooled.wrappedBuffer(new byte[]{9, 43, 0, 0, 0, 82, 1}).readerIndex(1);
        try {
            assertFalse(guard.packet(packet));
            assertFalse(guard.packet(packet));
            guard.spawned();
            assertTrue(guard.packet(packet));
            assertFalse(packet.isReadable());
            packet.readerIndex(1);
            assertFalse(guard.packet(packet));
            guard.spawned();
            packet.setByte(6, 2);
            assertFalse(guard.packet(packet));
            guard.spawned();
            guard.reset();
            assertFalse(guard.packet(packet));
            assertEquals(1, packet.readerIndex());
        } finally { packet.release(); }
    }

    @Test void worldSoundsAndReusedSourcesKeepPhysics() {
        Object voice = new Object();
        VoiceSources.mark(voice);
        assertTrue(VoiceSources.bind(7, voice));
        assertTrue(VoiceSources.voice(7));
        assertFalse(VoiceSources.voice(8));
        assertFalse(VoiceSources.bind(7, new Object()));
        assertFalse(VoiceSources.voice(7));
        VoiceSources.bind(7, voice);
        VoiceSources.bind(7, null);
        assertFalse(VoiceSources.voice(7));
    }
}
