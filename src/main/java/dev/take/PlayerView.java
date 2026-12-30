package dev.take;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.util.math.ChunkPos;

/** Only IDs and coordinates already delivered to this player, for starting mid-session. */
final class PlayerView {
    static final AttributeKey<PlayerView> KEY = AttributeKey.valueOf("take:view");
    final Channel channel;
    private final IntOpenHashSet entities = new IntOpenHashSet();
    private final LongOpenHashSet chunks = new LongOpenHashSet();
    private Object dimension;

    PlayerView(Channel channel) { this.channel = channel; }

    synchronized void observe(Packet<?> packet) {
        if (packet instanceof EntitySpawnS2CPacket p) entities.add(p.getEntityId());
        else if (packet instanceof ExperienceOrbSpawnS2CPacket p) entities.add(p.getEntityId());
        else if (packet instanceof EntitiesDestroyS2CPacket p) p.getEntityIds().forEach((int id) -> entities.remove(id));
        else if (packet instanceof ChunkDataS2CPacket p) chunks.add(ChunkPos.toLong(p.getChunkX(), p.getChunkZ()));
        else if (packet instanceof UnloadChunkS2CPacket p) chunks.remove(p.pos().toLong());
        else if (packet instanceof GameJoinS2CPacket p) dimension = p.commonPlayerSpawnInfo().dimension();
        else if (packet instanceof PlayerRespawnS2CPacket p) {
            // Minecraft 1.21.1 always recreates ClientWorld on respawn, even in the same dimension.
            dimension = p.commonPlayerSpawnInfo().dimension();
            chunks.clear();
            entities.clear();
        }
    }

    synchronized void resume(Recording rec) {
        rec.tracked.addAll(entities);
        rec.dimension = dimension;
        rec.initialChunks.addAll(chunks);
    }
}
