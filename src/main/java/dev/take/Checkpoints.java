package dev.take;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.*;
import org.slf4j.LoggerFactory;

import static java.nio.file.StandardOpenOption.*;

/** Append-only commit log. A record is durable only after the corresponding ZIP prefix. */
final class Checkpoints implements AutoCloseable {
    private static final int MAGIC = 0x54414b31; // TAK1
    static final String SHARED = "checkpoints.idx";
    private static final int SHARED_SIZE = 36;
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

    static boolean available(Path part) {
        return Files.isRegularFile(new Checkpoints(part).index, LinkOption.NOFOLLOW_LINKS) ||
                (part.toString().endsWith(".take.part") && part.getParent().getParent() != null &&
                 Files.isRegularFile(part.getParent().getParent().resolve(SHARED), LinkOption.NOFOLLOW_LINKS));
    }

    /** Packed segments share one durable log per run. Only writers wait for the group. */
    static final class Group implements AutoCloseable {
        private static final class Request {
            final UUID id;
            final Point point;
            boolean done;
            Request(UUID id, Point point) { this.id = id; this.point = point; }
        }

        private final ReentrantLock leader = new ReentrantLock();
        private final ConcurrentLinkedQueue<Request> pending = new ConcurrentLinkedQueue<>();
        private final AtomicInteger open = new AtomicInteger();
        private final ByteBuffer batch = ByteBuffer.allocate(16 * SHARED_SIZE);
        private final ChunkPack pack;
        private FileChannel log;
        private IOException failure;
        private int forces;

        Group(ChunkPack pack) { this.pack = pack; }
        void started() { open.incrementAndGet(); }
        void published() { open.decrementAndGet(); }
        int forces() { return forces; }

        // The caller has already forced its own segment. Commit the pack before its references.
        void commit(UUID id, int ticks, int length, int crc) throws IOException {
            var mine = new Request(id, new Point(ticks, length, crc));
            pending.add(mine);
            leader.lock();
            try {
                if (failure != null) throw new IOException("Checkpoint log unavailable", failure);
                if (!mine.done && open.get() > 1) LockSupport.parkNanos(1_000_000);
                while (!mine.done) writeBatch();
            } finally {
                if (!mine.done) pending.remove(mine);
                leader.unlock();
            }
        }

        private void writeBatch() throws IOException {
            try {
                batch.clear();
                Request r;
                while (batch.remaining() >= SHARED_SIZE && (r = pending.poll()) != null) {
                    int start = batch.position();
                    batch.putLong(r.id.getMostSignificantBits()).putLong(r.id.getLeastSignificantBits());
                    batch.putInt(MAGIC).putInt(r.point.ticks).putInt(r.point.length).putInt(r.point.crc);
                    CRC32C check = new CRC32C();
                    check.update(batch.array(), start, SHARED_SIZE - 4);
                    batch.putInt((int) check.getValue());
                    r.done = true; // observed only after releasing leader, with failure checked first
                }
                pack.sync();
                if (log == null) log = FileChannel.open(pack.directory.resolve(SHARED), CREATE_NEW, WRITE);
                batch.flip();
                while (batch.hasRemaining()) log.write(batch);
                log.force(true);
                forces++;
            } catch (IOException | RuntimeException | Error ex) {
                failure = new IOException("Failed to commit checkpoints", ex);
                throw ex;
            }
        }

        @Override public void close() throws IOException {
            if (log != null) {
                log.close();
                if (open.get() == 0) Files.deleteIfExists(pack.directory.resolve(SHARED));
            }
        }
    }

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

    private Point verify(Path part, UUID id, byte[] buffer) throws IOException {
        boolean shared = part.toString().endsWith(".take.part") && !Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS);
        Path source = shared ? part.getParent().getParent().resolve(SHARED) : index;
        ByteBuffer entry = shared ? ByteBuffer.allocate(SHARED_SIZE) : record;
        Point good = null;
        try (var entries = new BufferedInputStream(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS));
             var in = open(part)) {
            int pos = 0;
            while (entries.readNBytes(entry.array(), 0, entry.capacity()) == entry.capacity()) {
                entry.rewind();
                if (shared && (entry.getLong() != id.getMostSignificantBits() ||
                        entry.getLong() != id.getLeastSignificantBits())) continue;
                if (entry.getInt() != MAGIC) break;
                Point p = new Point(entry.getInt(), entry.getInt(), entry.getInt());
                if (entry.getInt() != crc(entry.array(), entry.capacity() - 4) || p.length <= pos ||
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
        if (base.length() < 36) throw new IOException("Invalid replay filename: " + name);
        UUID id = UUID.fromString(base.substring(base.length() - 36));
        Path result = part.resolveSibling(base + (packed ? ".recovered.take" : ".recovered.zip"));
        if (Files.exists(result)) return result;
        byte[] buffer = new byte[65536];
        Point good = new Checkpoints(part).verify(part, id, buffer);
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
            Policy.moveReplace(temp, result);
            LoggerFactory.getLogger("take").info("Recovered {} ticks to {}", good.ticks, result);
            return result;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
