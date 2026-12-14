package dev.take;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.*;

import static java.nio.file.StandardOpenOption.*;

/** One append-only compressed pack per server run. References are self-contained except for the pack. */
final class ChunkPack implements AutoCloseable {
    static final int REF_SIZE = 48;
    static final String NAME = "chunks.pack";
    private static final int MAX_PACKET = 8 << 20;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<ByteBuffer, byte[]> recent = new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<ByteBuffer, byte[]> e) {
            return size() > 131072;
        }
    };
    // Limit simultaneous native compression and leave CPU time for the tick and network.
    static final int WORKERS = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 6);
    private final Semaphore budget = new Semaphore(WORKERS, true);
    private final ConcurrentLinkedQueue<Compressor> idle = new ConcurrentLinkedQueue<>();
    private final ConcurrentMap<ByteBuffer, CompletableFuture<byte[]>> flights = new ConcurrentHashMap<>();

    private static final class Compressor {
        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final ByteArrayOutputStream compressed = new ByteArrayOutputStream(8192);
        final byte[] buffer = new byte[8192];

        ByteBuffer run(byte[] data) {
            compressed.reset();
            deflater.reset();
            deflater.setInput(data);
            deflater.finish();
            while (!deflater.finished()) {
                int n = deflater.deflate(buffer);
                compressed.write(buffer, 0, n);
            }
            return ByteBuffer.wrap(compressed.toByteArray());
        }
    }

    final Path directory;
    private FileChannel file;
    private long synced;
    private long reused;

    ChunkPack(Path directory) { this.directory = directory; }

    static byte[] hash(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    byte[] put(byte[] data) throws IOException {
        if (data.length == 0 || data.length > MAX_PACKET) throw new IOException("Invalid chunk size");
        ByteBuffer key = ByteBuffer.wrap(hash(data));
        lock.lock();
        try {
            byte[] known = recent.get(key);
            if (known != null) {
                reused += data.length;
                return known;
            }
        } finally { lock.unlock(); }

        // Concurrent misses for the same content share one compression and one disk append.
        var mine = new CompletableFuture<byte[]>();
        var pending = flights.putIfAbsent(key, mine);
        if (pending != null) {
            try {
                byte[] result = pending.join();
                lock.lock();
                try { reused += data.length; } finally { lock.unlock(); }
                return result;
            } catch (CompletionException ex) { throw new IOException("Shared append failed", ex.getCause()); }
        }
        try {
            byte[] ref = append(key, data);
            mine.complete(ref);
            return ref;
        } catch (IOException | RuntimeException | Error ex) {
            mine.completeExceptionally(ex);
            throw ex;
        } finally { flights.remove(key, mine); }
    }

    private byte[] append(ByteBuffer key, byte[] data) throws IOException {
        budget.acquireUninterruptibly();
        ByteBuffer payload;
        try {
            Compressor worker = idle.poll();
            if (worker == null) worker = new Compressor();
            try { payload = worker.run(data); }
            finally {
                if (data.length > 256 * 1024) worker.deflater.end();
                else idle.add(worker);
            }
        } finally { budget.release(); }
        lock.lock();
        try {
            byte[] known = recent.get(key);
            if (known != null) {
                reused += data.length;
                return known;
            }
            if (file == null) {
                Files.createDirectories(directory);
                file = FileChannel.open(directory.resolve(NAME), CREATE_NEW, WRITE);
            }
            byte[] ref = ByteBuffer.allocate(REF_SIZE).putLong(file.position()).putInt(payload.remaining())
                    .putInt(data.length).put(key.array()).array();
            while (payload.hasRemaining()) file.write(payload);
            recent.put(key, ref);
            return ref;
        } finally { lock.unlock(); }
    }

    void sync() throws IOException {
        lock.lock();
        try {
            if (file != null && file.position() != synced) {
                file.force(true);
                synced = file.position();
            }
        } finally { lock.unlock(); }
    }

    long reusedBytes() { return reused; }

    static byte[] read(FileChannel file, byte[] ref) throws IOException {
        ByteBuffer fields = ByteBuffer.wrap(ref);
        long offset = fields.getLong();
        int compressed = fields.getInt(), length = fields.getInt();
        if (offset < 0 || compressed <= 0 || compressed > MAX_PACKET + 65536 ||
                length <= 0 || length > MAX_PACKET || offset > file.size() - compressed)
            throw new IOException("Invalid chunk reference at " + offset);
        ByteBuffer input = ByteBuffer.allocate(compressed);
        while (input.hasRemaining()) {
            if (file.read(input, offset + input.position()) < 0) throw new EOFException();
        }
        byte[] data = new byte[length];
        try (var in = new InflaterInputStream(new ByteArrayInputStream(input.array()))) {
            if (in.readNBytes(data, 0, length) != length || in.read() != -1 ||
                    !Arrays.equals(ref, 16, REF_SIZE, hash(data), 0, 32))
                throw new IOException("Corrupt chunk at " + offset);
        }
        return data;
    }

    @Override public void close() throws IOException {
        for (Compressor worker : idle) worker.deflater.end();
        idle.clear();
        if (file != null) file.close();
        recent.clear();
    }
}
