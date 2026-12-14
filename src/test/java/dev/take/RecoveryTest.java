package dev.take;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryTest {
    @TempDir Path root;

    private String classes(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private Path halt() throws Exception { return halt(false); }

    private Path halt(boolean packed) throws Exception {
        Path folder = packed ? root.resolve("session") : root;
        String cp = classes(CrashWriter.class) + File.pathSeparator + classes(Archive.class);
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", cp, CrashWriter.class.getName(), folder.toString());
        if (packed) command.command().add("packed");
        Process child = command.redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS));
            assertEquals(73, child.exitValue(), new String(child.getInputStream().readAllBytes()));
        } finally { child.destroyForcibly(); }
        try (var files = Files.list(folder)) {
            return files.filter(p -> p.toString().endsWith(".part")).findFirst().orElseThrow();
        }
    }

    @Test void interruptedSharedSessionExportsWithStandaloneJar() throws Exception {
        Path part = halt(true);
        Path recovered = Checkpoints.recover(part);
        assertTrue(recovered.toString().endsWith(".recovered.take"));
        Path result = root.resolve("portable.zip");
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", System.getProperty("take.jar"), part.getParent().toString(), result.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(cli.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, cli.exitValue(), new String(cli.getInputStream().readAllBytes()));
        } finally { cli.destroyForcibly(); }
        try (ZipFile zip = new ZipFile(result.toFile())) {
            assertArrayEquals(new byte[]{0, 0, 0, 3, 9, 8, 7},
                    zip.getInputStream(zip.getEntry("level_chunk_caches/0")).readAllBytes());
            assertTrue(new String(zip.getInputStream(zip.getEntry("metadata.json")).readAllBytes())
                    .contains("\"total_ticks\":2"));
        }
    }

    private void check(Path part, int ticks) throws Exception {
        byte[] original = Files.readAllBytes(part);
        Path result = Checkpoints.recover(part);
        assertEquals(result, Checkpoints.recover(part));
        assertArrayEquals(original, Files.readAllBytes(part));
        try (ZipFile zip = new ZipFile(result.toFile())) {
            assertEquals(2, zip.size());
            String meta = new String(zip.getInputStream(zip.getEntry("metadata.json")).readAllBytes());
            assertTrue(meta.contains("\"total_ticks\":" + ticks));
            var entry = zip.getEntry("c0.flashback");
            byte[] payload = zip.getInputStream(entry).readAllBytes();
            CRC32 crc = new CRC32();
            crc.update(payload);
            assertEquals(entry.getCrc(), crc.getValue());
            var in = new DataInputStream(new ByteArrayInputStream(payload));
            assertEquals(0xD780E884, in.readInt());
            for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
            in.skipNBytes(in.readInt());
            assertEquals(4, in.readByte());
            assertEquals(0, in.readInt());
            if (ticks == 2) {
                assertEquals(1, in.readByte());
                byte[] data = new byte[128 * 1024];
                new Random(2026).nextBytes(data);
                assertArrayEquals(data, in.readNBytes(in.readInt()));
                assertEquals(4, in.readByte());
                assertEquals(0, in.readInt());
            }
            assertEquals(-1, in.read());
        }
    }

    @Test void abruptExitRestoresCommittedPrefix() throws Exception { check(halt(), 2); }

    @Test void truncatedDataFallsBack() throws Exception {
        Path part = halt();
        try (var file = new RandomAccessFile(part.toFile(), "rw")) { file.setLength(4096); }
        check(part, 1);
    }

    @Test void tornIndexFallsBack() throws Exception {
        Path part = halt();
        try (var file = new RandomAccessFile(part + ".idx", "rw")) { file.setLength(33); }
        check(part, 1);
    }

    @Test void corruptDataFallsBack() throws Exception {
        Path part = halt();
        try (var file = new RandomAccessFile(part.toFile(), "rw")) {
            file.seek(2048);
            int value = file.read();
            file.seek(2048);
            file.write(value ^ 1);
        }
        check(part, 1);
    }

    @Test void noGoodPointPreservesOriginals() throws Exception {
        Path part = halt();
        try (var file = new RandomAccessFile(part + ".idx", "rw")) { file.setLength(12); }
        assertThrows(IOException.class, () -> Checkpoints.recover(part));
        assertEquals(2, root.toFile().list().length);
    }
}
