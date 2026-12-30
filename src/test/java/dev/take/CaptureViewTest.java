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

    @Test void firstPersonHandlesNegativeNanoTime() {
        var view = new FirstPerson();
        view.camera(10, Vec3d.ZERO, 0, 0, -500);
        view.look(-475, new Vec3d(0.5, 0, 0), 10, 5);
        view.look(-450, new Vec3d(1.0, 0, 0), 20, 10);
        byte[] packet = view.camera(10, new Vec3d(1.0, 0, 0), 20, 10, -440);
        assertNotNull(packet);
        var buf = new PacketByteBuf(Unpooled.wrappedBuffer(packet));
        try {
            assertEquals(10, buf.readVarInt());
            assertEquals(3, buf.readVarInt());
        } finally { buf.release(); }
    }

    @Test void trackVolumeHandles8BitBigEndianOddLengthMuteAndSolo() {
        // 8-bit unsigned PCM (midpoint 128)
        var fmt8 = new AudioFormat(48000, 8, 1, false, false);
        var pcm8 = ByteBuffer.wrap(new byte[]{(byte) 128, (byte) 200, (byte) 28});
        var scaled8 = TrackVolume.scale(pcm8, fmt8, 50);
        assertEquals(128, scaled8.get() & 255);
        assertEquals(164, scaled8.get() & 255);
        assertEquals(78, scaled8.get() & 255);

        // 16-bit big-endian + odd trailing byte
        var fmt16be = new AudioFormat(48000, 16, 1, true, true);
        var pcmOdd = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN);
        pcmOdd.putShort((short) 1000).putShort((short) -1000).put((byte) 42).flip();
        var scaledOdd = TrackVolume.scale(pcmOdd, fmt16be, 50);
        assertEquals(5, scaledOdd.remaining());
        assertEquals(500, scaledOdd.getShort());
        assertEquals(-500, scaledOdd.getShort());
        assertEquals(42, scaledOdd.get());

        // Unsupported 24-bit throws IllegalArgumentException
        var fmt24 = new AudioFormat(48000, 24, 1, true, false);
        assertThrows(IllegalArgumentException.class, () -> TrackVolume.scale(ByteBuffer.allocate(6), fmt24, 50));

        // Mute & Solo logic
        class DummyTrack implements TrackVolume.Control {
            int vol = 120; boolean muted;
            @Override public int take$volume() { return vol; }
            @Override public void take$volume(int v) { vol = v; }
            @Override public boolean take$muted() { return muted; }
            @Override public void take$muted(boolean m) { muted = m; }
        }
        var a = new DummyTrack();
        var b = new DummyTrack();
        try {
            assertEquals(120, TrackVolume.effectiveVolume(a));
            a.take$muted(true);
            assertEquals(0, TrackVolume.effectiveVolume(a));
            a.take$muted(false);
            TrackVolume.toggleSolo(a);
            assertTrue(TrackVolume.isSolo(a));
            assertEquals(120, TrackVolume.effectiveVolume(a));
            assertEquals(0, TrackVolume.effectiveVolume(b));
            TrackVolume.toggleSolo(a);
            assertFalse(TrackVolume.isSolo(a));
            assertEquals(120, TrackVolume.effectiveVolume(b));
        } finally { TrackVolume.clearSolo(); }
    }
}
