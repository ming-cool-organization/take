package dev.take;

import io.netty.buffer.*;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import jdk.jfr.consumer.RecordingFile;

/** Accelerated load, independent of game tick rate. Optional corpus: first Flashback cache page. */
public final class PipelineBench {
    private static final com.sun.management.ThreadMXBean MEMORY =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean CPU =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final int TICKS = 360, CHUNKS = 96;
    private static final byte[] GAME = new byte[128], MOVE = new byte[60];
    private static final Random RANDOM = new Random(776091);
    private static final Map<Integer, String> signatures = new HashMap<>();
    private static final List<ByteBuf> packets = new ArrayList<>();

    private static void corpus(String source) throws Exception {
        RANDOM.nextBytes(GAME);
        RANDOM.nextBytes(MOVE);
        if (!source.isEmpty()) {
            try (var zip = new ZipFile(source);
                 var in = new DataInputStream(zip.getInputStream(zip.getEntry("level_chunk_caches/0")))) {
                for (int i = 0; i < CHUNKS; i++) {
                    int size = in.readInt();
                    if (size < 9 || size > 1048576) throw new IOException("Invalid corpus");
                    byte[] chunk = new byte[size];
                    in.readFully(chunk);
                    packets.add(Unpooled.directBuffer(size).writeBytes(chunk));
                }
            }
        } else {
            for (int i = 0; i < CHUNKS; i++) {
                byte[] prefix = new byte[4096];
                RANDOM.nextBytes(prefix);
                packets.add(Unpooled.directBuffer(32768).writeBytes(prefix).writeZero(28672));
            }
        }
    }

    private static String verify(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var zip = new ZipFile(file.toFile())) {
            for (String entry : List.of("c0.flashback", "level_chunk_caches/0")) {
                try (var stream = zip.getInputStream(zip.getEntry(entry))) {
                    stream.transferTo(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest));
                }
            }
            String metadata = new String(zip.getInputStream(zip.getEntry("metadata.json")).readAllBytes());
            if (!metadata.contains("\"total_ticks\":" + TICKS + ",")) throw new AssertionError(metadata);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void bench(int n, int round, int exports) throws Exception {
        Path root = Files.createTempDirectory("take-bench-");
        try (var pack = new ChunkPack(root, !Boolean.getBoolean("take.deflate"));
             var writers = Executors.newVirtualThreadPerTaskExecutor();
             var pool = Executors.newFixedThreadPool(exports)) {
            var cache = new ChunkCache();
            var recs = new ArrayList<Recording>();
            var results = new ArrayList<Future<Path>>();
            for (int i = 0; i < n; i++) {
                var rec = new Recording(new UUID(0, i), List.of(GAME), MOVE);
                recs.add(rec);
                results.add(writers.submit(() -> rec.write(pack)));
            }
            long allocation = MEMORY.getTotalThreadAllocatedBytes();
            long cpu = CPU.getProcessCpuTime(), start = System.nanoTime();
            try {
                for (var r : recs) r.packet(GAME, true);
                for (int t = 0; t < TICKS; t++) {
                    for (int i = 0; i < n; i++) {
                        var r = recs.get(i);
                        if (t < CHUNKS) {
                            var buf = packets.get(t);
                            // One quarter of terrain varies across players.
                            int value = buf.getInt(5);
                            if (t % 4 == 0) buf.setInt(5, value + i * 8192);
                            r.terrain(Archive.CHUNK, t, n > 1 ? cache.share(buf) : ChunkCache.copy(buf));
                            buf.setInt(5, value);
                        }
                        for (int j = 0; j < 8; j++) r.packet(GAME.clone(), false);
                        r.tick(MOVE.clone());
                    }
                }
            } finally { recs.forEach(r -> r.stop(null)); }
            long captured = System.nanoTime();
            var sessions = new ArrayList<Path>();
            for (var result : results) sessions.add(result.get(30, TimeUnit.SECONDS));
            for (var r : recs) if (r.fault() != null || !r.initialChunks.isEmpty())
                throw new AssertionError("Incomplete capture");
            long written = System.nanoTime();
            long allocatedWrite = MEMORY.getTotalThreadAllocatedBytes();
            long cpuWrite = CPU.getProcessCpuTime();
            var finished = new ArrayList<Future<Path>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                finished.add(pool.submit(() -> {
                    Path dest = root.resolve(index + ".zip");
                    new Export().write(sessions.get(index), dest);
                    return dest;
                }));
            }
            for (var f : finished) f.get(60, TimeUnit.SECONDS);
            long end = System.nanoTime(), cpuEnd = CPU.getProcessCpuTime();
            long allocatedEnd = MEMORY.getTotalThreadAllocatedBytes();
            var hash = MessageDigest.getInstance("SHA-256");
            long stored = Files.size(root.resolve(ChunkPack.NAME)), zipBytes = 0;
            for (var f : finished) {
                hash.update(verify(f.get()).getBytes());
                zipBytes += Files.size(f.get());
            }
            try (var files = Files.walk(root)) {
                for (var f : files.filter(p -> p.toString().endsWith(".take")).toList()) stored += Files.size(f);
            }
            String signature = HexFormat.of().formatHex(hash.digest());
            if (!signature.equals(signatures.computeIfAbsent(n, ignored -> signature)))
                throw new AssertionError("Non-deterministic replay content for " + n + " players");
            System.out.printf(Locale.ROOT, "BENCH %d %d %.3f %.3f %.3f %.3f %.3f %.3f %.3f %d %d %s%n",
                    round, n, (captured-start)/1e6, (written-start)/1e6, (end-written)/1e6,
                    (cpuWrite-cpu)/1e6, (cpuEnd-cpuWrite)/1e6,
                    (allocatedWrite-allocation)/1048576., (allocatedEnd-allocatedWrite)/1048576.,
                    stored, zipBytes, signature);
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }

    // Run separately from timing comparisons. Durations overlap across writers.
    private static void profileIO(int exports) throws Exception {
        try (var recording = new jdk.jfr.Recording()) {
            for (String event : List.of("jdk.FileWrite", "jdk.FileForce"))
                recording.enable(event).withoutThreshold().withoutStackTrace();
            recording.start();
            bench(16, -3, exports);
            recording.stop();
            Path dump = Path.of("pipeline.jfr");
            recording.dump(dump);
            var sums = new TreeMap<String, LongSummaryStatistics>();
            try (var events = new RecordingFile(dump)) {
                while (events.hasMoreEvents()) {
                    var event = events.readEvent();
                    String kind = event.getEventType().getName();
                    if (!kind.equals("jdk.FileWrite") && !kind.equals("jdk.FileForce")) continue;
                    String path = event.getString("path");
                    if (path == null || !path.contains("take-bench-")) continue;
                    String key = kind + " " + path.substring(path.lastIndexOf('.') + 1);
                    sums.computeIfAbsent(key, ignored -> new LongSummaryStatistics())
                            .accept(event.getDuration().toNanos());
                }
            }
            sums.forEach((key, stats) -> System.out.printf(Locale.ROOT,
                    "IO %s calls=%d summedMs=%.3f%n", key, stats.getCount(), stats.getSum() / 1e6));
        }
    }

    public static void main(String[] args) throws Exception {
        corpus(args[0]);
        System.out.println("BENCH round players captureMs recordMs exportMs recordCpuMs exportCpuMs recordMiB exportMiB storedBytes zipBytes sha256");
        try {
            int exports = Integer.parseInt(args[1]);
            if (exports < 1 || exports > 16) throw new IllegalArgumentException("exports must be 1..16");
            boolean profile = Boolean.getBoolean("take.profileIO");
            for (int round = -2; round < (profile ? 0 : 5); round++) {
                for (int players : new int[]{1, 5, 10, 16}) bench(players, round, exports);
            }
            if (profile) profileIO(exports);
            if (Costs.enabled) System.out.print(Costs.report());
        } finally { packets.forEach(ByteBuf::release); }
    }
}
