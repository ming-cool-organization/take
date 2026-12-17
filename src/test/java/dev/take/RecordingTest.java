package dev.take;

import com.google.gson.JsonParser;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecordingTest {
    @TempDir Path dir;

    private Recording session() {
        Recording rec = new Recording(UUID.randomUUID(), List.of(new byte[]{10}), new byte[]{30});
        rec.packet(new byte[]{99}, false);
        rec.packet(new byte[]{20}, true);
        return rec;
    }

    private static void frame(DataInputStream in, int type, int value) throws IOException {
        assertEquals(type, in.readUnsignedByte());
        assertEquals(1, in.readInt());
        assertEquals(value, in.readUnsignedByte());
    }

    @Test void orderSnapshotVoiceAndMetadata() throws Exception {
        Recording rec = session();
        byte[] samples = {42};
        boolean[] closed = {false};
        rec.voice(UUID.randomUUID(), samples, false, false, 10, id -> new Recording.Decoder() {
            public byte[] decode(byte[] opus, boolean group, boolean whisper, float distance) { return opus; }
            public void close() { closed[0] = true; }
        });
        samples[0] = 0;
        rec.tick(new byte[]{40});
        rec.stop(null);
        rec.tick(null);
        rec.write(dir);
        assertTrue(closed[0]);
        try (ZipFile zip = new ZipFile(dir.toFile().listFiles()[0])) {
            var meta = JsonParser.parseReader(new InputStreamReader(zip.getInputStream(
                    zip.getEntry("metadata.json")))).getAsJsonObject();
            assertEquals(1, meta.get("total_ticks").getAsInt());
            var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
            assertEquals(0xD780E884, in.readInt());
            assertEquals(6, in.readByte());
            for (String name : List.of("configuration_packet","game_packet","create_local_player",
                    "move_entities","next_tick","simple_voice_chat_sound_optional"))
                assertEquals("flashback:action/" + name, new String(in.readNBytes(in.readUnsignedByte())));
            assertEquals(18, in.readInt());
            frame(in, 0, 10);
            frame(in, 1, 20);
            frame(in, 2, 30);
            frame(in, 5, 42);
            frame(in, 3, 40);
            assertEquals(4, in.readByte());
            assertEquals(0, in.readInt());
            assertEquals(-1, in.read());
        }
    }

    @Test void decoderFailureKeepsWorldAndOtherSpeakers() throws Exception {
        Recording rec = session();
        rec.voice(UUID.randomUUID(), new byte[]{1}, false, false, 16, id -> {
            throw new IllegalStateException("no decoder");
        });
        rec.voice(UUID.randomUUID(), new byte[]{2}, true, false, 0, id -> new Recording.Decoder() {
            public byte[] decode(byte[] opus, boolean group, boolean whisper, float distance) { return opus; }
            public void close() {}
        });
        rec.tick(null);
        rec.stop(null);
        rec.write(dir);
        assertTrue(dir.toFile().list()[0].endsWith(".partial.zip"));
        try (ZipFile zip = new ZipFile(dir.toFile().listFiles()[0])) {
            var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
            in.readInt();
            for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
            in.skipNBytes(in.readInt());
            frame(in, Archive.SOUND, 2);
        }
    }

    @Test void overflowIsMarked() throws Exception {
        Recording rec = session();
        rec.tick(null);
        rec.packet(new byte[8 << 20], false);
        assertFalse(rec.active());
        rec.write(dir);
        assertTrue(dir.toFile().list()[0].endsWith(".partial.zip"));
    }

    @Test void staleTerrainCannotReturnAfterUnloadOrDimensionChange() {
        var rec = session();
        Object world = new Object();
        rec.dimension = world;
        rec.initialChunks.add(42L);
        int pending = rec.queued();
        rec.completeRefresh(Archive.CHUNK, 42L, new byte[]{1}, new Object());
        assertEquals(pending, rec.queued());
        assertTrue(rec.initialChunks.contains(42L));
        rec.terrain(Segments.FORGET, 42L, new byte[0]);
        rec.completeRefresh(Archive.CHUNK, 42L, new byte[]{1}, world);
        assertEquals(pending, rec.queued());
        assertFalse(rec.initialChunks.contains(42L));
    }

    @Test void incompleteNeverPublished() {
        Recording rec = session();
        rec.stop(null);
        assertThrows(IOException.class, () -> rec.write(dir));
        assertTrue(dir.toFile().list()[0].endsWith(".part"));
    }

    @Test void diskFailureStopsCapture() throws Exception {
        Recording rec = session();
        Path file = Files.createFile(dir.resolve("blocked"));
        assertThrows(IOException.class, () -> rec.write(file));
        assertFalse(rec.active());
    }

    @Test void simultaneousWriters() throws Exception {
        var futures = new ArrayList<Future<Void>>();
        var start = new CyclicBarrier(32);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 16; i++) {
                Recording rec = session();
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    rec.write(dir);
                    return null;
                }));
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        for (int tick = 0; tick < 1200; tick++) {
                            rec.packet(new byte[512], false);
                            rec.tick(new byte[64]);
                        }
                    } finally { rec.stop(null); }
                    return null;
                }));
            }
            for (var f : futures) f.get(15, TimeUnit.SECONDS);
        }
        assertEquals(16, dir.toFile().list().length);
        for (File file : dir.toFile().listFiles()) {
            assertFalse(file.getName().contains("part"));
            try (ZipFile zip = new ZipFile(file)) {
                assertEquals(18 + 1200 * (517 + 69 + 5),
                        zip.getEntry("c0.flashback").getSize() - headerSize(zip));
            }
        }
    }

    private int headerSize(ZipFile zip) throws IOException {
        var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
        in.readInt();
        int count = in.readUnsignedByte(), size = 9;
        for (int i = 0; i < count; i++) {
            int length = in.readUnsignedByte();
            in.skipNBytes(length);
            size += length + 1;
        }
        return size;
    }
}
