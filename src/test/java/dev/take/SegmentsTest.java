package dev.take;

import com.google.gson.JsonParser;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SegmentsTest {
    @TempDir Path root;
    private static final byte[] EMPTY = new byte[0];
    private static final Segments.Seed SEED = new Segments.Seed(new byte[]{1}, new byte[]{2}, List.of());

    private Segments open(ChunkPack pack, String name) {
        return new Segments(root.resolve(name), pack, UUID.randomUUID(), List.of(), SEED,
                new ConcurrentLinkedQueue<>());
    }

    @Test void resumedTerrainPrecedesFirstTickButNewChunksStayInOrder() throws Exception {
        try (var pack = new ChunkPack(root); var session = open(pack, "resume")) {
            session.begin();
            session.action(Archive.TICK, 0, EMPTY);
            session.action(Segments.INITIAL, 1, new byte[]{42});
            session.action(Archive.CHUNK, 1, new byte[]{42});
            session.action(Archive.CHUNK, 2, new byte[]{43});
            session.action(Archive.TICK, 0, EMPTY);
            session.publish(false);
        }
        Path dest = root.resolve("resume.zip");
        assertEquals(2, new Export().write(root.resolve("resume"), dest));
        try (var zip = new ZipFile(dest.toFile())) {
            var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
            in.readInt();
            for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
            assertEquals(18, in.readInt());
            in.skipNBytes(12);
            assertArrayEquals(new byte[]{6,0,0,0,1,0, 4,0,0,0,0, 6,0,0,0,1,1, 4,0,0,0,0}, in.readAllBytes());
        }
    }

    @Test void previousSevenActionSessionsRemainExportable() throws Exception {
        var session = Files.createDirectory(root.resolve("old"));
        try (var z = new java.util.zip.ZipOutputStream(Files.newOutputStream(session.resolve("00000000-old.take")))) {
            z.putNextEntry(new java.util.zip.ZipEntry("c0.flashback"));
            var out = new DataOutputStream(z);
            Archive.header(out, true, false);
            out.writeInt(12);
            out.write(new byte[]{1,0,0,0,1,1,2,0,0,0,1,2,4,0,0,0,0});
        }
        assertEquals(1, new Export().write(session, root.resolve("old.zip")));
    }

    @Test void accurateCameraSurvivesExportBeforeTick() throws Exception {
        byte[] camera = new FirstPerson().camera(12, net.minecraft.util.math.Vec3d.ZERO, 90, 5, 1);
        try (var pack = new ChunkPack(root); var session = open(pack, "camera")) {
            session.begin();
            session.action(Archive.CAMERA, 0, camera);
            session.action(Archive.TICK, 0, EMPTY);
            session.publish(false);
        }
        Path dest = root.resolve("camera.zip");
        assertEquals(1, new Export().write(root.resolve("camera"), dest));
        try (var zip = new ZipFile(dest.toFile())) {
            var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
            in.readInt();
            assertEquals(8, in.readUnsignedByte());
            for (int i = 0; i < 7; i++) in.skipNBytes(in.readUnsignedByte());
            assertEquals("flashback:action/accurate_player_position_optional", new String(in.readNBytes(in.readUnsignedByte())));
            in.skipNBytes(in.readInt());
            assertEquals(7, in.readUnsignedByte());
            assertArrayEquals(camera, in.readNBytes(in.readInt()));
            assertEquals(Archive.TICK, in.readUnsignedByte());
        }
    }

    @Test void sharedAppendAndCorruption() throws Exception {
        byte[] raw = new byte[32768];
        new Random(4321).nextBytes(raw);
        Path source = root.resolve(ChunkPack.NAME);
        try (var pack = new ChunkPack(root); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<byte[]>> futures = new ArrayList<>();
            var barrier = new CyclicBarrier(16);
            for (int i = 0; i < 16; i++) futures.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return pack.put(raw.clone());
            }));
            for (var f : futures) assertArrayEquals(futures.getFirst().get(), f.get());
            assertEquals(15 * raw.length, pack.reusedBytes());
            pack.sync();
            long length = Files.size(source);
            for (String name : List.of("one", "two")) {
                try (var session = open(pack, name)) {
                    session.action(Archive.CHUNK, 5, raw);
                    session.action(Archive.TICK, 0, EMPTY);
                    session.publish(false);
                }
            }
            assertEquals(length, Files.size(source));
        }
        Path result = root.resolve("one.zip");
        new Export().write(root.resolve("one"), result);
        try (ZipFile zip = new ZipFile(result.toFile())) {
            var data = new DataInputStream(zip.getInputStream(zip.getEntry("level_chunk_caches/0")));
            assertArrayEquals(raw, data.readNBytes(data.readInt()));
            assertEquals(-1, data.read());
        }
        Files.write(source, new byte[]{0});
        assertThrows(IOException.class, () -> new Export().write(root.resolve("two"), root.resolve("bad.zip")));
        assertFalse(Files.exists(root.resolve("bad.zip")));
    }

    @Test void fourHoursAndMoreThan256MiB() throws Exception {
        byte[] data = new byte[1024];
        int ticks = 4 * 60 * 60 * 20;
        int count = 1;
        try (var pack = new ChunkPack(root); var session = open(pack, "long")) {
            for (int i = 0; i < ticks; i++) {
                session.action(Archive.GAME, 0, data);
                session.action(Archive.TICK, 0, EMPTY);
                if (session.due() && i + 1 < ticks) {
                    session.rotate(SEED, false);
                    count++;
                }
            }
            session.publish(false);
        }
        assertEquals(24, count);
        Path dest = root.resolve("long.zip");
        new Export().write(root.resolve("long"), dest);
        try (var zip = new ZipFile(dest.toFile())) {
            var meta = JsonParser.parseReader(new InputStreamReader(zip.getInputStream(
                    zip.getEntry("metadata.json")))).getAsJsonObject();
            assertEquals(ticks, meta.get("total_ticks").getAsInt());
            assertEquals(24, meta.getAsJsonObject("chunks").size());
            assertTrue(zip.stream().mapToLong(ZipEntry::getSize).sum() > 256L << 20);
        }
    }

    @Test void byteRotation() throws Exception {
        try (var pack = new ChunkPack(root); var session = open(pack, "size")) {
            byte[] data = new byte[1 << 20];
            for (int i = 0; i < 64; i++) session.action(Archive.GAME, 0, data);
            session.action(Archive.TICK, 0, EMPTY);
            assertTrue(session.due());
            session.rotate(SEED, false);
            session.action(Archive.TICK, 0, EMPTY);
            session.publish(false);
        }
        assertEquals(2, root.resolve("size").toFile().list().length);
    }

    @Test void seekIncludesOnlyCurrentChunksAndDeltas() throws Exception {
        try (var pack = new ChunkPack(root); var session = open(pack, "seek")) {
            for (int i = 0; i < 513; i++) {
                session.action(Archive.CHUNK, i, new byte[]{(byte) i, (byte)(i >>> 8)});
                if (i < 512) session.action(Segments.FORGET, i, EMPTY);
            }
            session.action(Segments.CHANGE, 512, new byte[]{33});
            session.action(Archive.TICK, 0, EMPTY);
            session.rotate(SEED, false);
            session.action(Archive.TICK, 0, EMPTY);
            session.publish(false);
        }
        Path dest = root.resolve("seek.zip");
        new Export().write(root.resolve("seek"), dest);
        try (ZipFile zip = new ZipFile(dest.toFile())) {
            assertNotNull(zip.getEntry("level_chunk_caches/1"));
            var in = new DataInputStream(zip.getInputStream(zip.getEntry("c1.flashback")));
            assertEquals(0xD780E884, in.readInt());
            assertEquals(8, in.readByte());
            for (int i = 0; i < 8; i++) in.skipNBytes(in.readUnsignedByte());
            assertEquals(25, in.readInt());
            in.skipNBytes(12);
            assertEquals(6, in.readUnsignedByte());
            assertEquals(2, in.readInt());
            assertEquals(0x90, in.readUnsignedByte());
            assertEquals(0x4e, in.readUnsignedByte());
            assertEquals(1, in.readByte());
            assertEquals(1, in.readInt());
            assertEquals(33, in.readByte());
            assertEquals(4, in.readByte());
        }
    }

    @Test void bufferedAndOversizeChunksKeepOffsetsAndChecksums() throws Exception {
        var samples = List.of(new byte[13], new byte[180000], new byte[4096]);
        var refs = new ArrayList<byte[]>();
        var random = new Random(28);
        try (var pack = new ChunkPack(root)) {
            for (var data : samples) {
                random.nextBytes(data);
                refs.add(pack.put(data));
            }
            pack.sync();
        }
        try (var file = java.nio.channels.FileChannel.open(root.resolve(ChunkPack.NAME));
             var reader = new ChunkPack.Reader(file)) {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            for (var ref : refs) reader.transfer(ref, out);
            var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
            for (var sample : samples) assertArrayEquals(sample, in.readNBytes(in.readInt()));
            assertEquals(-1, in.read());
            byte[] damaged = refs.getLast().clone();
            damaged[16] ^= 1;
            bytes.reset();
            assertThrows(IOException.class, () -> reader.transfer(damaged, out));
            assertEquals(0, bytes.size());
            java.nio.ByteBuffer.wrap(damaged).putInt(12, 2);
            assertThrows(IOException.class, () -> reader.transfer(damaged, out));
        }
    }
}
