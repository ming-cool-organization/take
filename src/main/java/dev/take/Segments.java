package dev.take;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Owned by one writer. Chunk bases are disk references, not copies of loaded terrain. */
final class Segments implements AutoCloseable {
    static final int FORGET = 13, CHANGE = 8, RESET = 9, REFRESH = 10, ROTATE = 11, INITIAL = 12;
    private boolean originalDimension = true;
    record Seed(byte[] login, byte[] local, List<Archive.Item> entities) {
        int weight() {
            int n = login.length + local.length;
            for (var item : entities) n = Math.addExact(n, item.data().length);
            return n;
        }
    }
    private static final class Terrain {
        byte[] base;
        boolean raw;
        boolean refreshed;
        final List<byte[]> changes = new ArrayList<>();
        int bytes;
        boolean queued;
        Terrain(byte[] base) { this.base = base; }
    }

    private final ChunkPack pack;
    private final Path root;
    private final UUID player;
    private final List<byte[]> config;
    private final int checkpointSeconds;
    private final Map<Long, Terrain> visible = new LinkedHashMap<>();
    private final ConcurrentLinkedQueue<Long> refresh;
    private Archive current;
    private Seed pending;
    private int sequence, changeBytes, initialSize;
    private boolean folding;
    private long rawBytes;

    long retained() { return rawBytes + changeBytes; }
    void advance(Seed seed) { pending = seed; }
    void fold(int type, long key, byte[] bytes) throws IOException {
        folding = true;
        try { action(type, key, bytes); }
        finally { folding = false; }
    }

    Segments(Path root, ChunkPack pack, UUID player, List<byte[]> config, Seed seed,
             ConcurrentLinkedQueue<Long> refresh) {
        this(root, pack, player, config, seed, refresh, 2);
    }

    Segments(Path root, ChunkPack pack, UUID player, List<byte[]> config, Seed seed,
             ConcurrentLinkedQueue<Long> refresh, int checkpointSeconds) {
        this.pack = pack;
        this.root = root;
        this.player = player;
        this.config = config;
        this.pending = seed;
        this.refresh = refresh;
        this.checkpointSeconds = Math.max(1, checkpointSeconds);
    }

    private List<Archive.Item> startup;
    void prepare() throws IOException {
        startup = new ArrayList<>();
        for (Terrain chunk : visible.values()) {
            if (chunk.raw) {
                rawBytes -= chunk.base.length;
                chunk.base = pack.putImmutable(chunk.base);
                chunk.raw = false;
            }
            startup.add(new Archive.Item(Archive.CHUNK, chunk.base));
            for (byte[] change : chunk.changes) startup.add(new Archive.Item(Archive.GAME, change));
        }
        startup.addAll(pending.entities);
    }

    void begin() throws IOException {
        if (startup == null) prepare();
        current = new Archive(root, player, pack, sequence++, checkpointSeconds);
        current.start(config, pending.login, pending.local, startup);
        startup = null;
        initialSize = current.size();
        pending = null;
    }

    boolean overloaded() { return changeBytes > 8 << 20; }

    boolean due() {
        return pack != null && current != null &&
                (current.ticks() >= 12000 || current.size() - initialSize >= 64 << 20);
    }

    void rotate(Seed seed, boolean partial) throws IOException {
        if (current == null || current.ticks() == 0) throw new IOException("Rotation without a tick");
        current.publish(partial);
        current = null;
        pending = seed;
    }

    private void emit(int type, byte[] data) throws IOException {
        if (folding) return;
        if (startup == null) current.action(type, data);
        else startup.add(new Archive.Item(type, data));
    }

    void action(int type, long key, byte[] bytes) throws IOException {
        if (!folding && current == null && startup == null) begin();
        switch (type) {
            case RESET -> {
                originalDimension = false;
                visible.clear();
                refresh.clear();
                changeBytes = 0;
                rawBytes = 0;
                emit(Archive.GAME, bytes);
            }
            case FORGET -> {
                Terrain old = visible.remove(key);
                if (old != null) {
                    changeBytes -= old.bytes;
                    if (old.raw) rawBytes -= old.base.length;
                }
            }
            case Archive.CHUNK, REFRESH, INITIAL -> {
                if (type == REFRESH && !visible.containsKey(key)) return;
                byte[] ref = folding ? bytes : pack.putImmutable(bytes);
                Terrain previous = visible.get(key);
                if (previous != null && !previous.refreshed && previous.raw == folding && previous.changes.isEmpty()
                        && Arrays.equals(previous.base, ref)) return;
                Terrain next = new Terrain(ref);
                next.refreshed = type == REFRESH;
                next.raw = folding;
                if (folding) rawBytes += bytes.length;
                Terrain old = visible.put(key, next);
                if (old != null) {
                    changeBytes -= old.bytes;
                    if (old.raw) rawBytes -= old.base.length;
                }
                if (type == INITIAL && originalDimension && sequence == 1 && startup == null && !folding && pack != null)
                    current.initialChunk(ref);
                else if (type != REFRESH) emit(Archive.CHUNK, ref);
            }
            case CHANGE -> {
                Terrain terrain = visible.get(key);
                if (terrain != null) {
                    terrain.changes.add(bytes);
                    terrain.bytes += bytes.length + 32;
                    changeBytes += bytes.length + 32;
                    if (!terrain.queued && (terrain.bytes >= 32768 || changeBytes >= 2 << 20)) {
                        refresh.add(key);
                        terrain.queued = true;
                    }
                }
                emit(Archive.GAME, bytes);
            }
            default -> emit(type, bytes);
        }
    }

    void publish(boolean partial) throws IOException {
        if (current == null && sequence == 0) begin();
        if (current != null && (sequence == 1 || current.ticks() > 0)) current.publish(partial);
    }

    @Override public void close() throws IOException {
        if (current != null) current.close();
    }
}
