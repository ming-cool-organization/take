package dev.take;

import java.io.IOException;
import java.util.ArrayDeque;

/** Only the writer touches this ring. Evict complete spans at a matching entity snapshot.
 * Fold discarded terrain into the next starting state without storing any pre-trigger files. */
final class Rolling {
    private record Item(int type, long key, byte[] data, Segments.Seed seed, int tick) {
        long weight() { return 64L + (seed == null ? data.length : seed.weight()); }
    }
    private final ArrayDeque<Item> items = new ArrayDeque<>();
    private final ArrayDeque<Item> anchors = new ArrayDeque<>();
    private final Segments archive;
    private final Timeline timeline;
    private final int window;
    private final long limit;
    private long bytes;

    Rolling(Segments archive, Timeline timeline, int seconds, long limit) {
        this.archive = archive;
        this.timeline = timeline;
        this.window = seconds * 20;
        this.limit = limit;
    }

    void seed(Segments.Seed seed) throws IOException {
        Item anchor = new Item(Segments.ROTATE, 0, null, seed, timeline.ticks);
        anchors.addLast(anchor);
        append(anchor);
    }

    void action(int type, long key, byte[] data) throws IOException {
        append(new Item(type, key, data, null, timeline.ticks));
    }

    private void append(Item item) throws IOException {
        items.addLast(item);
        bytes += item.weight();
        while (!anchors.isEmpty() && (anchors.getFirst().tick <= timeline.ticks - window ||
                bytes + archive.retained() > limit)) {
            Item end = anchors.removeFirst();
            if (end.tick > timeline.ticks - window) {
                timeline.shortened = true;
                Costs.DROPPED.add(end.tick - timeline.skipped);
            }
            for (;;) {
                Item head = items.removeFirst();
                bytes -= head.weight();
                if (head == end) break;
                archive.fold(head.type, head.key, head.data);
            }
            archive.advance(end.seed);
            timeline.trim(end.tick);
        }
        if (bytes + archive.retained() > limit) throw new IOException("Instant replay buffer exhausted");
    }

    void flush() throws IOException {
        // Warm up from the preceding anchor inside the snapshot, outside the visible timeline.
        int cut = Math.max(timeline.skipped, timeline.ticks - window);
        archive.prepare();
        int tick = timeline.skipped;
        while (tick < cut && !items.isEmpty()) {
            Item item = items.removeFirst();
            if (item.type == Archive.TICK) tick++;
            else if (item.seed == null && item.type != Archive.SOUND && item.type != Archive.CAMERA)
                archive.action(item.type, item.key, item.data);
        }
        timeline.trim(cut);
        archive.begin();
        while (!items.isEmpty()) {
            Item item = items.removeFirst();
            if (item.seed == null) archive.action(item.type, item.key, item.data);
        }
        anchors.clear();
    }
}
