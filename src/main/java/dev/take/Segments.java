package dev.take;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Owned by one writer. Chunk bases are disk references, not copies of loaded terrain. */
final class Segments implements AutoCloseable {
    static final int FORGET = 7, CHANGE = 8, RESET = 9, REFRESH = 10, ROTATE = 11;
    record Seed(byte[] login, byte[] local, List<Archive.Item> entities) {
        int weight() {
            int n = login.length + local.length;
            for (var item : entities) n = Math.addExact(n, item.data().length);
            return n;
        }
    }
    private static final class Terrain {
        final byte[] base;
        final List<byte[]> changes = new ArrayList<>();
        int bytes;
        boolean queued;
        Terrain(byte[] base) { this.base = base; }
    }

    private final ChunkPack pack;
    private final Path root;
    private final UUID player;
    private final List<byte[]> config;
    private final Map<Long, Terrain> visible = new LinkedHashMap<>();
    private final ConcurrentLinkedQueue<Long> refresh;
    private Archive current;
    private Seed pending;
    private int sequence, changeBytes, initialSize;

    Segments(Path root, ChunkPack pack, UUID player, List<byte[]> config, Seed seed,
             ConcurrentLinkedQueue<Long> refresh) {
        this.pack = pack;
        this.root = root;
        this.player = player;
        this.config = config;
        this.pending = seed;
        this.refresh = refresh;
    }

    void begin() throws IOException {
        var state = new ArrayList<Archive.Item>();
        for (Terrain chunk : visible.values()) {
            state.add(new Archive.Item(Archive.CHUNK, chunk.base));
            for (byte[] change : chunk.changes) state.add(new Archive.Item(Archive.GAME, change));
        }
        state.addAll(pending.entities);
        current = new Archive(root, player, pack, sequence++);
        current.start(config, pending.login, pending.local, state);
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

    void action(int type, long key, byte[] bytes) throws IOException {
        if (current == null) begin();
        switch (type) {
            case RESET -> {
                visible.clear();
                refresh.clear();
                changeBytes = 0;
                current.action(Archive.GAME, bytes);
            }
            case FORGET -> {
                Terrain old = visible.remove(key);
                if (old != null) changeBytes -= old.bytes;
            }
            case Archive.CHUNK, REFRESH -> {
                if (type == REFRESH && !visible.containsKey(key)) return;
                byte[] ref = pack.put(bytes);
                Terrain old = visible.put(key, new Terrain(ref));
                if (old != null) changeBytes -= old.bytes;
                if (type == Archive.CHUNK) current.action(type, ref);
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
                current.action(Archive.GAME, bytes);
            }
            default -> current.action(type, bytes);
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
