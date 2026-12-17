package dev.take;

import io.netty.buffer.Unpooled;
import java.nio.*;
import javax.sound.sampled.AudioFormat;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CaptureViewTest {
    @Test void capturesMidTickTurnsAndCutsTeleports() {
        var view = new FirstPerson();
        view.camera(341, Vec3d.ZERO, 179, 0, 100);
        view.look(125, new Vec3d(0.5, 0.05, 0), -179, 6);
        view.look(150, new Vec3d(1,0,0), 179, 0);
        var data = new PacketByteBuf(Unpooled.wrappedBuffer(view.camera(341, new Vec3d(1,0,0), 179, 0, 151)));
        try {
            assertEquals(341, data.readVarInt());
            assertEquals(3, data.readVarInt());
            for (int i = 0; i < 3; i++) {
                assertEquals(new Vec3d(i/2d, i == 1 ? 0.05 : 0, 0), data.readVec3d());
                assertEquals(i == 1 ? -179f : 179f, data.readFloat());
                assertEquals(i == 1 ? 6f : 0f, data.readFloat());
            }
            assertFalse(data.isReadable());
        } finally { data.release(); }
        assertNull(view.camera(341, new Vec3d(1,0,0), 179, 0, 200));
        var dest = new Vec3d(200, 1, 2);
        var cut = new PacketByteBuf(Unpooled.wrappedBuffer(view.camera(341, dest, 45, 15, 250)));
        try {
            assertEquals(341, cut.readVarInt());
            assertEquals(2, cut.readVarInt());
            for (int i = 0; i < 2; i++) {
                assertEquals(dest, cut.readVec3d());
                assertEquals(45f, cut.readFloat());
                assertEquals(15f, cut.readFloat());
            }
        } finally { cut.release(); }
    }

    @Test void repeatedSwingsOnlyTriggerOnStartOrRestart() {
        var view = new FirstPerson();
        assertFalse(view.swingStarted(false, 0));
        assertTrue(view.swingStarted(true, 0));
        assertFalse(view.swingStarted(true, 3));
        assertTrue(view.swingStarted(true, 0));
        assertFalse(view.swingStarted(false, 0));
        assertTrue(view.swingStarted(true, 0));
    }

    @Test void audioGainPreservesOriginalAndSaturatesInsteadOfWrapping() {
        var format = new AudioFormat(48000, 16, 2, true, false);
        var pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        for (int s : new int[]{1600,-1600,24000,-24000}) pcm.putShort((short)s);
        pcm.flip();
        var quiet = TrackVolume.scale(pcm, format, 50);
        var loud = TrackVolume.scale(pcm, format, 200);
        var mute = TrackVolume.scale(pcm, format, 0);
        assertEquals(0, mute.getLong());
        assertEquals(800, quiet.getShort());
        assertEquals(-800, quiet.getShort());
        assertEquals(3200, loud.getShort());
        assertEquals(-3200, loud.getShort());
        assertEquals(32767, loud.getShort());
        assertEquals(-32768, loud.getShort());
        assertEquals(1600, pcm.getShort());
        assertEquals(100, TrackVolume.percent(null));
    }
}
