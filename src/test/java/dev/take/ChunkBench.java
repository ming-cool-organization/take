package dev.take;

import io.netty.buffer.*;
import java.lang.management.ManagementFactory;
import java.util.Arrays;

/** Local microbenchmark for the copy path only, not a TPS benchmark. */
public class ChunkBench {
    private static volatile byte[] sink;
    private static final int COUNT = 8192;
    private static final com.sun.management.ThreadMXBean VM =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long run(ByteBuf buffer, ChunkCache cache, int copies) {
        long start = System.nanoTime();
        for (int i = 0; i < COUNT; i++) {
            buffer.setInt(5, i / copies);
            sink = cache == null ? ChunkCache.copy(buffer) : cache.share(buffer);
        }
        return System.nanoTime() - start;
    }

    public static void main(String[] args) {
        ByteBuf buffer = Unpooled.directBuffer(32768).writeZero(32768);
        try {
            for (int copies : new int[]{16, 1}) {
                var cache = new ChunkCache();
                long[][] times = new long[2][7];
                long[] allocated = new long[2];
                for (int i = -3; i < 7; i++) {
                    for (int n = 0; n < 2; n++) {
                        int mode = (i + n) & 1;
                        long before = VM.getCurrentThreadAllocatedBytes();
                        long time = run(buffer, mode == 0 ? null : cache, copies);
                        if (i >= 0) {
                            times[mode][i] = time;
                            allocated[mode] += VM.getCurrentThreadAllocatedBytes() - before;
                        }
                    }
                }
                for (int mode = 0; mode < 2; mode++) {
                    Arrays.sort(times[mode]);
                    System.out.printf("copies=%d %s median=%d ns/packet allocated=%d B/packet%n",
                            copies, mode == 0 ? "plain" : "shared", times[mode][3] / COUNT,
                            allocated[mode] / (7L * COUNT));
                }
            }
        } finally { buffer.release(); }
    }
}
