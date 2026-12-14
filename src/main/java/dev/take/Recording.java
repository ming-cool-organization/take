package dev.take;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

final class Recording {
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final Frame END = new Frame(-1, new byte[0], null, false, 0, null);
    private static final Frame NEXT_TICK = new Frame(Archive.TICK, new byte[0], null, false, 0, null);
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(8193);
    private final Map<UUID, Decoder> audio = new HashMap<>();
    private int pending;
    private volatile boolean closing;
    private volatile String fault;
    final UUID player;
    final ConcurrentLinkedQueue<Long> refresh = new ConcurrentLinkedQueue<>();
    final Set<Integer> tracked = ConcurrentHashMap.newKeySet();
    volatile Object dimension;
    volatile boolean rotationRequested;
    private ChunkPack pack;
    final Set<Long> initialChunks = ConcurrentHashMap.newKeySet();
    private List<Archive.Item> initialState = List.of();
    volatile boolean committed;
    boolean announced;
    private final List<byte[]> config;
    private final byte[] local;
    private volatile boolean login;
    final Snapshot.Motion motion = new Snapshot.Motion();
    // Netty adds IDs to incoming. Only the tick thread reads and clears the previous batch.
    private IntOpenHashSet incoming = new IntOpenHashSet();
    private IntOpenHashSet batch = new IntOpenHashSet();

    synchronized void moved(int id) {
        if (!closing) incoming.add(id);
    }

    IntOpenHashSet takeMoved() {
        batch.clear();
        synchronized (this) {
            var next = incoming;
            incoming = batch;
            batch = next;
            return batch;
        }
    }

    interface Decoder extends AutoCloseable {
        byte[] decode(byte[] opus, boolean whisper, float distance);
        void close();
    }
    interface Factory { Decoder create(UUID speaker); }
    private record Frame(int type, byte[] data, UUID speaker, boolean whisper, float distance, Factory factory,
                         long key, Segments.Seed seed) {
        Frame(int type, byte[] data, UUID speaker, boolean whisper, float distance, Factory factory) {
            this(type, data, speaker, whisper, distance, factory, 0, null);
        }
        int weight() { return seed == null ? data.length : seed.weight(); }
    }

    Recording(UUID player, List<byte[]> config, byte[] local) {
        this.player = player;
        this.config = config;
        this.local = local;
    }

    void resume(Segments.Seed seed) {
        initialState = seed.entities();
        packet(seed.login(), true);
    }

    String fault() { return fault; }

    synchronized void packet(byte[] data, boolean first) {
        if (first && !login) login = true;
        if (login) offer(new Frame(Archive.GAME, data, null, false, 0, null));
    }

    synchronized boolean canBackfill() { return pending < LIMIT / 4; }

    synchronized void terrain(int type, long key, byte[] data) {
        if (!login || closing) return;
        if (type == Segments.RESET) initialChunks.clear();
        if (type == Segments.FORGET) initialChunks.remove(key);
        if (type == Archive.CHUNK) {
            // Local connections can send the entire view in one burst. Rebuild pending
            // terrain from loaded chunks on the server thread when the writer catches up.
            if (pending > LIMIT / 2) {
                initialChunks.add(key);
                return;
            }
            initialChunks.remove(key);
        }
        offer(new Frame(type, data, null, false, 0, null, key, null));
    }

    synchronized void rotate(Segments.Seed seed) {
        if (login) offer(new Frame(Segments.ROTATE, NEXT_TICK.data, null, false, 0, null, 0, seed));
        rotationRequested = false;
    }

    synchronized void tick(byte[] position) {
        if (!login) return;
        if (position != null) offer(new Frame(Archive.MOVE, position, null, false, 0, null));
        offer(NEXT_TICK);
    }

    synchronized void voice(UUID speaker, byte[] data, boolean whisper, float distance, Factory factory) {
        if (login && !closing && data.length > 0 && data.length <= 4096)
            offer(new Frame(Archive.SOUND, data.clone(), speaker, whisper, distance, factory));
    }

    private void offer(Frame frame) {
        if (closing) return;
        int bytes = frame.weight();
        if (bytes > LIMIT - pending || queue.remainingCapacity() <= 1) {
            stop("queue full");
            return;
        }
        pending += bytes;
        queue.add(frame);
    }

    synchronized void stop(String reason) {
        if (closing) return;
        fault = reason;
        closing = true;
        queue.add(END);
    }

    boolean ready() { return login && !closing; }

    boolean active() { return !closing; }

    private Frame next() throws InterruptedException {
        Frame frame = queue.take();
        if (frame == END) return null;
        int bytes = frame.weight();
        if (bytes > 0) {
            synchronized (this) { pending -= bytes; }
        }
        return frame;
    }

    Path write(ChunkPack storage) throws Exception {
        pack = storage;
        Path session = pack.directory.resolve("session-" + player + "-" + System.currentTimeMillis() + "-" + UUID.randomUUID());
        write(session);
        return session;
    }

    void write(Path root) throws Exception {
        try {
            Frame first = next();
            if (first == null) throw new IOException("Missing login");
            try (Segments archive = new Segments(root, pack, player, config,
                    new Segments.Seed(first.data, local, initialState), refresh)) {
                archive.begin();
                initialState = List.of();
                boolean requested = false;
                boolean audioFailed = false;
                Frame frame;
                while ((frame = next()) != null) {
                    byte[] bytes = frame.data;
                    if (frame.type == Archive.SOUND) {
                        if (audioFailed) continue;
                        try {
                            if (audio.size() >= 64 && !audio.containsKey(frame.speaker))
                                throw new IllegalStateException("Too many voice streams");
                            Decoder decoder = audio.computeIfAbsent(frame.speaker, frame.factory::create);
                            bytes = decoder.decode(bytes, frame.whisper, frame.distance);
                        } catch (RuntimeException | LinkageError ex) {
                            LoggerFactory.getLogger("take").error("Disabling audio for {}", player, ex);
                            audioFailed = true;
                            continue;
                        }
                    }
                    if (frame.type == Segments.ROTATE) {
                        archive.rotate(frame.seed, audioFailed);
                        requested = false;
                        continue;
                    }
                    archive.action(frame.type, frame.key, bytes);
                    if (!committed && frame.type == Archive.TICK) committed = true;
                    if (archive.overloaded()) {
                        stop("terrain updates outpaced refresh");
                        fault = "terrain updates outpaced refresh";
                        break;
                    }
                    if (frame.type == Archive.TICK && !requested && archive.due()) {
                        requested = true;
                        rotationRequested = true;
                    }
                }
                if (fault != null) LoggerFactory.getLogger("take").error("Partial replay {}: {}", player, fault);
                archive.publish(fault != null || audioFailed);
            }
        } finally {
            stop(null);
            queue.clear();
            audio.values().forEach(Decoder::close);
        }
    }
}
