package dev.take;

import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/** Immutable packet copies shared by writer queues. Never retain Netty's outbound buffer. */
final class ChunkCache {
    private static final int SLOTS = 256, MAX_BYTES = 131072;
    private record Entry(byte[] bytes, ByteBuffer view) {
        Entry(byte[] bytes) { this(bytes, ByteBuffer.wrap(bytes)); }
    }
    private final AtomicReferenceArray<Entry> entries = new AtomicReferenceArray<>(SLOTS);
    final LongAdder hits = new LongAdder();
    final LongAdder saved = new LongAdder();

    byte[] share(ByteBuf packet) {
        int size = packet.readableBytes(), offset = packet.readerIndex();
        if (size < 1024 || size > MAX_BYTES || packet.nioBufferCount() != 1) return copy(packet);
        // The packet ID is followed by chunk X and Z. A collision only evicts a slot.
        int hash = 31 * packet.getInt(offset + 1) + packet.getInt(offset + 5);
        int slot = (hash * 0x9E3779B9) >>> 24;
        Entry old = entries.get(slot);
        if (old != null && old.bytes.length == size &&
                matches(packet, offset, old)) {
            hits.increment();
            saved.add(size);
            return old.bytes;
        }
        byte[] data = copy(packet);
        entries.set(slot, new Entry(data));
        return data;
    }

    private static boolean matches(ByteBuf packet, int offset, Entry old) {
        if (packet.hasArray()) {
            int start = packet.arrayOffset() + offset;
            return Arrays.equals(packet.array(), start, start + old.bytes.length, old.bytes, 0, old.bytes.length);
        }
        return old.view.mismatch(packet.nioBuffer(offset, old.bytes.length)) == -1;
    }

    static byte[] copy(ByteBuf packet) {
        byte[] data = new byte[packet.readableBytes()];
        packet.getBytes(packet.readerIndex(), data);
        return data;
    }

    void clear() {
        for (int i = 0; i < entries.length(); i++) entries.set(i, null);
    }
}
