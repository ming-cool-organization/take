package dev.take;

import java.io.*;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import com.github.luben.zstd.*;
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
    private final Object recentLock = new Object();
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

    private final class Compressor {
        final ZstdCompressCtx ctx;
        final Deflater deflater;
        Compressor() {
            if (zstd) {
                ZstdCompressCtx created = new ZstdCompressCtx();
                try { created.setLevel(zstdLevel); }
                catch (RuntimeException | Error ex) { created.close(); throw ex; }
                ctx = created;
                deflater = null;
            } else {
                ctx = null;
                deflater = new Deflater(Deflater.BEST_SPEED);
            }
        }
        void close() { if (ctx != null) ctx.close(); else deflater.end(); }
        byte[] buffer = new byte[8192];

        ByteBuffer run(byte[] data) {
            if (ctx != null) {
                int bound = Math.toIntExact(Zstd.compressBound(data.length));
                if (buffer.length < bound) buffer = new byte[Math.max(bound, 65536)];
                int n = ctx.compressByteArray(buffer, 0, buffer.length, data, 0, data.length);
                return ByteBuffer.wrap(buffer, 0, n);
            }
            int size = 0;
            deflater.reset();
            deflater.setInput(data);
            deflater.finish();
            while (!deflater.finished()) {
                if (size == buffer.length) buffer = Arrays.copyOf(buffer, size * 2);
                size += deflater.deflate(buffer, size, buffer.length - size);
            }
            return ByteBuffer.wrap(buffer, 0, size);
        }
    }

    final Path directory;
    final Checkpoints.Group checkpoints = new Checkpoints.Group(this);
    private FileChannel file;
    private final ByteBuffer writes = ByteBuffer.allocate(65536);
    private long end, synced;
    private IOException failure;
    private final LongAdder reused = new LongAdder();
    private record Shared(WeakReference<byte[]> source, byte[] ref) {}
    private final AtomicReferenceArray<Shared> shared = new AtomicReferenceArray<>(512);

    final boolean zstd;
    final int zstdLevel;
    ChunkPack(Path directory) { this(directory, true, 1); }
    ChunkPack(Path directory, boolean preferZstd) { this(directory, preferZstd, 1); }
    ChunkPack(Path directory, boolean preferZstd, int level) {
        this.directory = directory;
        this.zstdLevel = Math.clamp(level, 1, 9);
        boolean available = false;
        if (preferZstd) {
            try { available = Zstd.compressBound(1) > 0; }
            catch (LinkageError | RuntimeException unsupported) {
                System.err.println("Take: Zstandard unavailable, using Deflate. " + unsupported);
            }
        }
        zstd = available;
    }

    private static final ThreadLocal<MessageDigest> SHA = ThreadLocal.withInitial(() -> {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    });

    static byte[] hash(byte[] data) { return SHA.get().digest(data); }

    // Only for immutable Take-owned copies. The identity hit skips even SHA-256, while
    // equal but separately allocated packets still take the full content-based path.
    byte[] putImmutable(byte[] data) throws IOException {
        int slot = System.identityHashCode(data) & (shared.length() - 1);
        Shared known = shared.get(slot);
        if (known != null && known.source.refersTo(data)) {
            reused.add(data.length);
            Costs.REUSED.add(data.length);
            Costs.IDENTITY.add(data.length);
            return known.ref;
        }
        byte[] ref = put(data);
        shared.set(slot, new Shared(new WeakReference<>(data), ref));
        return ref;
    }

    byte[] put(byte[] data) throws IOException {
        if (data.length == 0 || data.length > MAX_PACKET) throw new IOException("Invalid chunk size");
        long start = Costs.start();
        ByteBuffer key = ByteBuffer.wrap(hash(data));
        Costs.HASH.end(start, data.length);
        synchronized (recentLock) {
            byte[] known = recent.get(key);
            if (known != null) {
                reused.add(data.length);
                Costs.REUSED.add(data.length);
                return known;
            }
        }

        // Concurrent misses for the same content share one compression and one disk append.
        var mine = new CompletableFuture<byte[]>();
        var pending = flights.putIfAbsent(key, mine);
        if (pending != null) {
            try {
                byte[] result = pending.join();
                reused.add(data.length);
                Costs.REUSED.add(data.length);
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
        try {
            Compressor worker = idle.poll();
            if (worker == null) worker = new Compressor();
            try {
                long start = Costs.start();
                ByteBuffer encoded = worker.run(data);
                Costs.COMPRESS.end(start, data.length);
                return store(key, data.length, encoded);
            }
            finally {
                if (data.length > 256 * 1024) worker.close();
                else idle.add(worker);
            }
        } finally { budget.release(); }
    }

    private void flush() throws IOException {
        writes.flip();
        while (writes.hasRemaining()) file.write(writes);
        writes.clear();
    }

    private byte[] store(ByteBuffer key, int length, ByteBuffer payload) throws IOException {
        lock.lock();
        try {
            if (failure != null) throw new IOException("Chunk pack unavailable", failure);
            byte[] known;
            synchronized (recentLock) { known = recent.get(key); }
            if (known != null) {
                reused.add(length);
                Costs.REUSED.add(length);
                return known;
            }
            if (file == null) {
                Files.createDirectories(directory);
                file = FileChannel.open(directory.resolve(NAME), CREATE_NEW, WRITE);
            }
            // The sign bit selects the codec. Legacy references always have positive sizes.
            long start = Costs.start();
            int size = payload.remaining();
            byte[] ref = ByteBuffer.allocate(REF_SIZE).putLong(end).putInt(zstd ? -size : size)
                    .putInt(length).put(key.array()).array();
            if (writes.remaining() < size) flush();
            if (size <= writes.capacity()) writes.put(payload);
            else while (payload.hasRemaining()) file.write(payload);
            end += size;
            Costs.WRITE.end(start, size);
            synchronized (recentLock) { recent.put(key, ref); }
            return ref;
        } catch (IOException ex) {
            failure = ex;
            throw ex;
        } finally { lock.unlock(); }
    }

    void sync() throws IOException {
        lock.lock();
        try {
            if (failure != null) throw new IOException("Chunk pack unavailable", failure);
            if (end != synced) {
                try {
                    flush();
                    file.force(true);
                    synced = end;
                } catch (IOException ex) {
                    failure = ex;
                    throw ex;
                }
            }
        } finally { lock.unlock(); }
    }

    long reusedBytes() { return reused.sum(); }

    /** One decoder per export. No packet buffer escapes into the next iteration. */
    static final class Reader implements AutoCloseable {
        private final FileChannel file;
        private ZstdDecompressCtx ctx;
        private final Inflater inflater = new Inflater();
        private ByteBuffer input = ByteBuffer.allocate(8192);
        private byte[] data = new byte[32768];

        Reader(FileChannel file) { this.file = file; }

        void transfer(byte[] ref, DataOutputStream out) throws IOException {
            if (ref == null || ref.length != REF_SIZE) throw new IOException("Invalid chunk reference size");
            ByteBuffer fields = ByteBuffer.wrap(ref);
            long offset = fields.getLong();
            int encoded = fields.getInt(), length = fields.getInt();
            int compressed = Math.abs(encoded);
            if (offset < 0 || compressed <= 0 || compressed > MAX_PACKET + 65536 ||
                    length <= 0 || length > MAX_PACKET || offset > Long.MAX_VALUE - compressed)
                throw new IOException("Invalid chunk reference at " + offset);
            if (input.capacity() < compressed) input = ByteBuffer.allocate(Math.max(compressed, 65536));
            input.clear().limit(compressed);
            while (input.hasRemaining()) {
                if (file.read(input, offset + input.position()) < 0) throw new EOFException();
            }
            if (data.length <= length) data = new byte[Math.max(length + 1, 65536)];
            long start = Costs.start();
            if (encoded < 0) {
                try {
                    if (ctx == null) ctx = new ZstdDecompressCtx();
                    if (ctx.decompressByteArray(data, 0, length, input.array(), 0, compressed) != length)
                        throw new IOException("Invalid Zstandard chunk at " + offset);
                } catch (RuntimeException | LinkageError ex) {
                    throw new IOException("Cannot decode Zstandard chunk at " + offset, ex);
                }
            } else {
                inflater.reset();
                inflater.setInput(input.array(), 0, compressed);
                try {
                    // An extra byte detects streams larger than the declared packet.
                    int decoded = 0;
                    while (!inflater.finished() && decoded <= length) {
                        int n = inflater.inflate(data, decoded, length + 1 - decoded);
                        if (n == 0) break;
                        decoded += n;
                    }
                    if (decoded != length || !inflater.finished() || inflater.getRemaining() != 0)
                        throw new IOException("Invalid compressed chunk at " + offset);
                } catch (DataFormatException ex) {
                    throw new IOException("Corrupt chunk at " + offset, ex);
                }
            }
            Costs.DECOMPRESS.end(start, length);
            MessageDigest digest = SHA.get();
            digest.update(data, 0, length);
            if (!Arrays.equals(ref, 16, REF_SIZE, digest.digest(), 0, 32))
                throw new IOException("Chunk checksum mismatch at " + offset);
            out.writeInt(length);
            out.write(data, 0, length);
        }

        @Override public void close() { inflater.end(); if (ctx != null) ctx.close(); }
    }

    @Override public void close() throws IOException {
        lock.lock();
        try {
            for (Compressor worker; (worker = idle.poll()) != null;) worker.close();
            try (checkpoints; var channel = file) { sync(); }
            finally { file = null; }
            synchronized (recentLock) { recent.clear(); }
            for (int i = 0; i < shared.length(); i++) shared.set(i, null);
        } finally { lock.unlock(); }
    }
}
