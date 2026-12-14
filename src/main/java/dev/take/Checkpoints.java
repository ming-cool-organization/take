package dev.take;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;
import java.util.zip.*;
import org.slf4j.LoggerFactory;

import static java.nio.file.StandardOpenOption.*;

/** Append-only commit log. A record is durable only after the corresponding ZIP prefix. */
final class Checkpoints implements AutoCloseable {
    private static final int MAGIC = 0x54414b31; // TAK1
    private final Path index;
    private FileChannel log;
    private final ByteBuffer record = ByteBuffer.allocate(20);

    Checkpoints(Path part) {
        index = part.resolveSibling(part.getFileName() + ".idx");
    }

    void commit(int ticks, int length, int crc) throws IOException {
        if (log == null) log = FileChannel.open(index, CREATE_NEW, WRITE);
        record.clear().putInt(MAGIC).putInt(ticks).putInt(length).putInt(crc);
        record.putInt(crc(record.array(), 16)).flip();
        while (record.hasRemaining()) log.write(record);
        log.force(true);
    }

    private static int crc(byte[] data, int length) {
        CRC32C sum = new CRC32C();
        sum.update(data, 0, length);
        return (int) sum.getValue();
    }

    void remove() throws IOException { Files.deleteIfExists(index); }
    @Override public void close() throws IOException { if (log != null) log.close(); }

    private record Point(int ticks, int length, int crc) {}

    private static CheckedInputStream open(Path part) throws IOException {
        var zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(part), 65536));
        try {
            var entry = zip.getNextEntry();
            if (entry == null || !"c0.flashback".equals(entry.getName())) throw new IOException("Invalid replay");
            return new CheckedInputStream(zip, new CRC32C());
        } catch (IOException | RuntimeException ex) {
            zip.close();
            throw ex;
        }
    }

    private static void copy(InputStream in, OutputStream out, byte[] buffer, int left) throws IOException {
        while (left > 0) {
            int n = in.read(buffer, 0, Math.min(buffer.length, left));
            if (n < 0) throw new EOFException();
            out.write(buffer, 0, n);
            left -= n;
        }
    }

    private Point verify(Path part, byte[] buffer) throws IOException {
        Point good = null;
        try (var entries = new BufferedInputStream(Files.newInputStream(index));
             var in = open(part)) {
            int pos = 0;
            while (entries.readNBytes(record.array(), 0, 20) == 20) {
                record.rewind();
                if (record.getInt() != MAGIC) break;
                Point p = new Point(record.getInt(), record.getInt(), record.getInt());
                if (record.getInt() != crc(record.array(), 16) || p.length <= pos ||
                        p.ticks <= (good == null ? 0 : good.ticks)
                        || p.ticks > p.length / 5) break;
                try {
                    copy(in, OutputStream.nullOutputStream(), buffer, p.length - pos);
                } catch (ZipException | EOFException brokenTail) { break; }
                if ((int) in.getChecksum().getValue() != p.crc) break;
                good = p;
                pos = p.length;
            }
        }
        if (good == null) throw new IOException("No intact committed tick");
        return good;
    }

    static Path recover(Path part) throws IOException {
        String name = part.getFileName().toString();
        String base = name.substring(0, name.length() - ".part".length());
        boolean packed = base.endsWith(".take");
        if (packed) base = base.substring(0, base.length() - 5);
        UUID id = UUID.fromString(base.substring(base.length() - 36));
        Path result = part.resolveSibling(base + (packed ? ".recovered.take" : ".recovered.zip"));
        if (Files.exists(result)) return result;
        byte[] buffer = new byte[65536];
        Point good = new Checkpoints(part).verify(part, buffer);
        Path temp = Files.createTempFile(part.getParent(), "recover-", ".tmp");
        try {
            try (var in = open(part);
                 var file = FileChannel.open(temp, WRITE);
                 var zip = new Archive.ReplayZip(file)) {
                zip.putNextEntry(new ZipEntry("c0.flashback"));
                copy(in, zip, buffer, good.length);
                if ((int) in.getChecksum().getValue() != good.crc) throw new IOException("Replay changed");
                Archive.finish(zip, file, id, good.ticks, true);
            }
            Files.move(temp, result, StandardCopyOption.ATOMIC_MOVE);
            LoggerFactory.getLogger("take").info("Recovered {} ticks to {}", good.ticks, result);
            return result;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
