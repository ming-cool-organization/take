package dev.take;

import io.netty.buffer.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChunkCacheTest {
    @Test void exactMatchOnlyAndNoNettyRetention() {
        var cache = new ChunkCache();
        ByteBuf buf = Unpooled.directBuffer(32769);
        try {
            buf.writeByte(0).writeZero(32768).skipBytes(1);
            byte[] first = cache.share(buf);
            for (int i = 1; i < 16; i++) assertSame(first, cache.share(buf));
            assertEquals(15 * 32768, cache.saved.sum());
            buf.setByte(15000, 3);
            byte[] second = cache.share(buf);
            assertNotSame(first, second);
            assertEquals(0, first[14999]);
            assertEquals(3, second[14999]);
            assertEquals(1, buf.readerIndex());
            assertEquals(1, buf.refCnt());
            cache.clear();
            assertNotSame(second, cache.share(buf));
        } finally { buf.release(); }
    }
}
