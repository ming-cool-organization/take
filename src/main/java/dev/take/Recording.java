package dev.take;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

final class Recording {
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final Frame END = new Frame(-1, new byte[0]);
    private static final Frame NEXT_TICK = new Frame(Archive.TICK, new byte[0]);
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(8193);
    private final Map<UUID, Decoder> audio = new HashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean closing;
    private volatile String fault;
    final UUID player;
    Policy policy;
    Timeline timeline;
    boolean smart;
    volatile boolean buffering;
    volatile boolean partial;
    volatile int submitted;
    private int lastAnchor;

    private static final class Event extends Frame {
        final Timeline.Event value;
        Event(Timeline.Event value) { super(-2, NEXT_TICK.data); this.value = value; }
    }

    synchronized void event(Timeline.Event e) {
        if (!closing && timeline != null && login) offer(new Event(e));
    }

    synchronized void finish(String kind, String label) {
        event(new Timeline.Event(kind, label, "", 0, 0));
        stop(null);
    }

    int queued() { return pending.get(); }
    boolean expired() {
        if (policy == null) return false;
        if (smart)
            return timeline.until >= 0 && submitted >= timeline.until;
        return policy.maxSeconds() > 0 && submitted >= policy.maxSeconds() * 20;
    }
    final ConcurrentLinkedQueue<Long> refresh = new ConcurrentLinkedQueue<>();
    final Set<Integer> tracked = ConcurrentHashMap.newKeySet();
    volatile Object dimension;
    final java.util.concurrent.atomic.AtomicBoolean refreshPlayer = new java.util.concurrent.atomic.AtomicBoolean(true);
    Object sampleWorld;
    volatile boolean rotationRequested;
    private ChunkPack pack;
    final Set<Long> initialChunks = ConcurrentHashMap.newKeySet();
    private final LongOpenHashSet atStart = new LongOpenHashSet();
    private List<Archive.Item> initialState = List.of();
    volatile boolean committed;
    boolean announced;
    private final List<byte[]> config;
    private final byte[] local;
    private volatile boolean login;
    final FirstPerson view = new FirstPerson();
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
        byte[] decode(byte[] opus, boolean group, boolean whisper, float distance);
        default void reset() {}
        void close();
    }
    interface Factory { Decoder create(UUID speaker); }
    private static class Frame {
        final int type;
        final byte[] data;

        Frame(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }

        int weight() { return data.length; }
    }

    private static final class Terrain extends Frame {
        final long key;

        Terrain(int type, byte[] data, long key) {
            super(type, data);
            this.key = key;
        }
    }

    private static final class Rotation extends Frame {
        final Segments.Seed seed;

        Rotation(Segments.Seed seed) {
            super(Segments.ROTATE, NEXT_TICK.data);
            this.seed = seed;
        }

        @Override int weight() { return seed.weight(); }
    }

    private static final class Voice extends Frame {
        final UUID speaker;
        final boolean group, whisper;
        final float distance;
        final Factory factory;

        Voice(byte[] data, UUID speaker, boolean group, boolean whisper, float distance, Factory factory) {
            super(Archive.SOUND, data);
            this.speaker = speaker;
            this.group = group;
            this.whisper = whisper;
            this.distance = distance;
            this.factory = factory;
        }
    }

    Recording(UUID player, List<byte[]> config, byte[] local) {
        this.player = player;
        this.config = config;
        this.local = local;
    }

    private boolean resuming;
    void resume(Segments.Seed seed) {
        resuming = true;
        atStart.addAll(initialChunks);
        refreshPlayer.set(false);
        initialState = seed.entities();
        packet(seed.login(), true);
    }

    String fault() { return fault; }

    synchronized void packet(byte[] data, boolean first) {
        // A second login resets Flashback's world after CREATE_LOCAL_PLAYER.
        if (first && login) return;
        boolean joining = first;
        if (joining) login = true;
        if (login) offer(new Frame(Archive.GAME, data));
        if (joining && timeline != null && !resuming)
            event(new Timeline.Event("join", timeline.name, "", 0, 0));
    }

    boolean canBackfill() { return pending.get() < LIMIT / 4; }

    // Netty can unload a chunk or replace it while the server thread encodes the snapshot.
    synchronized void completeRefresh(int type, long key, byte[] data, Object world) {
        if (dimension != world || (type == Archive.CHUNK && !initialChunks.contains(key))) return;
        terrain(type, key, data);
    }

    synchronized void terrain(int type, long key, byte[] data) {
        if (!login || closing) return;
        if (type == Segments.RESET) {
            initialChunks.clear();
            atStart.clear();
        }
        if (type == Segments.FORGET) {
            initialChunks.remove(key);
            atStart.remove(key);
        }
        if (type == Archive.CHUNK) {
            // Local connections can send the entire view in one burst. Rebuild pending
            // terrain from loaded chunks on the server thread when the writer catches up.
            if (pending.get() > LIMIT / 2) {
                initialChunks.add(key);
                return;
            }
            initialChunks.remove(key);
            if (atStart.remove(key)) type = Segments.INITIAL;
        }
        offer(new Terrain(type, data, key));
    }

    synchronized void rotate(Segments.Seed seed) {
        if (login) offer(new Rotation(seed));
        lastAnchor = submitted;
        rotationRequested = false;
    }

    synchronized void tick(byte[] position) { tick(position, null); }

    synchronized void tick(byte[] position, byte[] camera) {
        if (!login) return;
        if (position != null) offer(new Frame(Archive.MOVE, position));
        if (camera != null) offer(new Frame(Archive.CAMERA, camera));
        offer(NEXT_TICK);
        submitted++;
        if (buffering && submitted - lastAnchor >= 100) rotationRequested = true;
    }

    synchronized void voice(UUID speaker, byte[] data, boolean group, boolean whisper, float distance, Factory factory) {
        if (login && !closing && data != null && data.length <= 4096)
            offer(new Voice(data.length == 0 ? data : data.clone(), speaker, group, whisper, distance, factory));
    }

    synchronized void voiceEncoded(byte[] encoded) {
        if (login && !closing && encoded != null && encoded.length > 0)
            offer(new Frame(Archive.SOUND, encoded));
    }

    private void offer(Frame frame) {
        if (closing) return;
        int bytes = frame.weight();
        if (bytes > LIMIT - pending.get() || queue.remainingCapacity() <= 1) {
            Costs.DROPPED.add(bytes);
            stop("queue full");
            return;
        }
        pending.addAndGet(bytes);
        long start = Costs.start();
        queue.add(frame);
        Costs.QUEUE.end(start, bytes);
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
        if (bytes > 0) pending.addAndGet(-bytes);
        return frame;
    }

    Path write(ChunkPack storage) throws Exception {
        pack = storage;
        Path session = pack.directory.resolve("session-" + player + "-" + System.currentTimeMillis() + "-" + UUID.randomUUID());
        write(session);
        return buffering ? null : session;
    }

    void write(Path root) throws Exception {
        try {
            Frame first = next();
            if (first == null) throw new IOException("Missing login");
            int cpSeconds = policy != null ? policy.checkpointSeconds() : 2;
            long rollingBudget = policy != null && policy.bufferMiB() > 0 ? (long) policy.bufferMiB() << 20
                    : Math.clamp(Runtime.getRuntime().maxMemory() / 64, 8L << 20, 32L << 20);
            try (Segments archive = new Segments(root, pack, player, config,
                    new Segments.Seed(first.data, local, initialState), refresh, cpSeconds)) {
                Rolling ring = buffering ? new Rolling(archive, timeline, policy.previous(), rollingBudget) : null;
                if (ring == null) archive.begin();
                initialState = List.of();
                boolean requested = false;
                boolean audioFailed = false;
                var retryAfter = new HashMap<UUID, Integer>();
                int audioTick = 0;
                Frame frame;
                while ((frame = next()) != null) {
                    if (frame instanceof Event event) {
                        timeline.event(event.value, policy);
                        if (ring != null && timeline.until >= 0) {
                            ring.flush();
                            ring = null;
                            buffering = false;
                            rotationRequested = false;
                        }
                        continue;
                    }
                    byte[] bytes = frame.data;
                    if (frame.type == Archive.TICK) audioTick++;
                    if (frame instanceof Voice voice) {
                        if (bytes.length == 0) {
                            Decoder existing = audio.get(voice.speaker);
                            if (existing != null) try { existing.reset(); } catch (RuntimeException | LinkageError ignored) {}
                            continue;
                        }
                        if (audioTick < retryAfter.getOrDefault(voice.speaker, 0)) continue;
                        if (audio.size() >= 64 && !audio.containsKey(voice.speaker)) {
                            audioFailed = true;
                            continue;
                        }
                        try {
                            Decoder decoder = audio.computeIfAbsent(voice.speaker, voice.factory::create);
                            long start = Costs.start();
                            bytes = decoder.decode(bytes, voice.group, voice.whisper, voice.distance);
                            if (bytes == null || bytes.length == 0) continue;
                            Costs.AUDIO.end(start, bytes.length);
                        } catch (RuntimeException | LinkageError ex) {
                            if (!audioFailed) LoggerFactory.getLogger("take").warn(
                                    "Voice decoder failed for {} in replay of {}", voice.speaker, player, ex);
                            audioFailed = true;
                            retryAfter.put(voice.speaker, audioTick + 20);
                            closeDecoder(audio.remove(voice.speaker));
                            continue;
                        }
                    }
                    if (frame instanceof Rotation rotation) {
                        if (ring != null) ring.seed(rotation.seed);
                        else archive.rotate(rotation.seed, audioFailed);
                        requested = false;
                        continue;
                    }
                    long key = frame instanceof Terrain terrain ? terrain.key : 0;
                    if (timeline != null && frame.type == Archive.TICK) timeline.ticks++;
                    if (ring != null) {
                        ring.action(frame.type, key, bytes);
                        continue;
                    }
                    long start = frame.type == Archive.SOUND ? Costs.start() : 0;
                    archive.action(frame.type, key, bytes);
                    if (frame.type == Archive.SOUND) Costs.AUDIO_WRITE.end(start, bytes.length);
                    if (!committed && frame.type == Archive.TICK) committed = true;
                    if (archive.overloaded()) {
                        stop("terrain updates outpaced refresh");
                        break;
                    }
                    if (frame.type == Archive.TICK && !requested && archive.due()) {
                        requested = true;
                        rotationRequested = true;
                    }
                }
                if (fault != null) LoggerFactory.getLogger("take").error("Partial replay {}: {}", player, fault);
                if (ring != null) return;
                partial = fault != null || audioFailed;
                if (partial) Costs.PARTIAL.add(1);
                archive.publish(partial);
            }
        } finally {
            stop(null);
            queue.clear();
            audio.values().forEach(Recording::closeDecoder);
        }
    }

    private static void closeDecoder(Decoder decoder) {
        if (decoder == null) return;
        try { decoder.close(); }
        catch (RuntimeException | LinkageError ex) {
            LoggerFactory.getLogger("take").warn("Cannot release voice decoder", ex);
        }
    }
}
