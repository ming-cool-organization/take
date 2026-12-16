package dev.take;

import java.util.concurrent.atomic.LongAdder;

/** Wall times overlap across threads and nested operations. No dependencies in the offline exporter. */
enum Costs {
    PACKET, SERIALIZE, QUEUE, ENTITY, CHUNK_COPY, HASH, COMPRESS, DECOMPRESS, BLOCK, LIGHT,
    AUDIO, AUDIO_WRITE, SNAPSHOT, WRITE, CHECKPOINT, EXPORT, REUSED, IDENTITY, DROPPED, ERRORS, PARTIAL, JFR_SAMPLES, JFR_TOTAL;
    static volatile boolean enabled = Boolean.getBoolean("take.profile");
    private final LongAdder nanos = new LongAdder(), calls = new LongAdder(), bytes = new LongAdder();

    static long start() { return enabled ? System.nanoTime() : 0; }
    void end(long start, long size) {
        if (start != 0) {
            nanos.add(System.nanoTime() - start);
            add(size);
        }
    }
    void add(long size) { calls.increment(); bytes.add(size); }
    void sample(long count) { calls.add(count); }
    long total() { return bytes.sum(); }
    long count() { return calls.sum(); }

    static String report() {
        var text = new StringBuilder("category,calls,bytes,elapsed_ns\n");
        for (Costs c : values()) text.append(c).append(',').append(c.calls.sum()).append(',')
                .append(c.bytes.sum()).append(',').append(c.nanos.sum()).append('\n');
        return text.toString();
    }
}
