package dev.take;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;

/** Detect the exact LOGIN, CREATE_LOCAL_PLAYER, LOGIN sequence in older host recordings. */
public final class ReplayLogin {
    private byte[] login;
    private boolean spawned;

    public void reset() {
        login = null;
        spawned = false;
    }

    public void spawned() { spawned = login != null; }

    public boolean packet(ByteBuf packet) {
        int size = packet.readableBytes();
        int start = packet.readerIndex();
        byte[] previous = login;
        boolean check = spawned;
        reset();
        // Minecraft 1.21.1 clientbound play login, followed by the four-byte entity ID.
        if (size < 5 || size > 65536 || packet.getUnsignedByte(start) != 0x2b) return false;
        if (check && previous.length == size) {
            for (int i = 0; i < size; i++) if (previous[i] != packet.getByte(start + i)) return remember(packet);
            packet.skipBytes(size); // Flashback requires each action slice to be fully consumed.
            return true;
        }
        return remember(packet);
    }

    private boolean remember(ByteBuf packet) {
        login = ByteBufUtil.getBytes(packet);
        return false;
    }
}
