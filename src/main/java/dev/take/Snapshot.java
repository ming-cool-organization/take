package dev.take;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.entity.Entity;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.network.state.PlayStateFactories;
import net.minecraft.server.network.EntityTrackerEntry;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.GameRules;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.s2c.common.SynchronizeTagsS2CPacket;
import net.minecraft.network.packet.s2c.config.*;
import net.minecraft.network.state.ConfigurationStates;
import net.minecraft.registry.SerializableRegistries;
import net.minecraft.registry.tag.TagPacketSerializer;
import net.minecraft.resource.featuretoggle.FeatureFlags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

final class Snapshot {
    static byte[] bytes(Consumer<PacketByteBuf> encode) {
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        try {
            encode.accept(buf);
            byte[] data = new byte[buf.readableBytes()];
            buf.readBytes(data);
            return data;
        } finally {
            buf.release();
        }
    }

    static List<byte[]> config(MinecraftServer server) {
        var registry = server.getRegistryManager();
        var codec = ConfigurationStates.S2C.codec();
        var packets = new ArrayList<byte[]>();
        packets.add(bytes(b -> codec.encode(b, new FeaturesS2CPacket(
                FeatureFlags.FEATURE_MANAGER.toId(server.getOverworld().getEnabledFeatures())))));
        SerializableRegistries.forEachSyncedRegistry(registry.getOps(NbtOps.INSTANCE), registry,
                Set.of(), (key, values) -> packets.add(bytes(b ->
                        codec.encode(b, new DynamicRegistriesS2CPacket(key, values)))));
        packets.add(bytes(b -> codec.encode(b, new SynchronizeTagsS2CPacket(
                TagPacketSerializer.serializeTags(server.getCombinedDynamicRegistries())))));
        return List.copyOf(packets);
    }

    static byte[] local(ServerPlayerEntity player) {
        return bytes(b -> {
            b.writeUuid(player.getUuid());
            b.writeVec3d(player.getPos());
            b.writeFloat(player.getPitch());
            b.writeFloat(player.getYaw());
            b.writeFloat(player.getHeadYaw());
            b.writeVec3d(player.getVelocity());
            PacketCodecs.GAME_PROFILE.encode(b, player.getGameProfile());
            b.writeVarInt(player.interactionManager.getGameMode().getId());
        });
    }

    private static volatile net.minecraft.registry.DynamicRegistryManager cachedRegistries;
    private static volatile net.minecraft.network.NetworkState<ClientPlayPacketListener> cachedState;

    private static net.minecraft.network.NetworkState<ClientPlayPacketListener> playState(
            net.minecraft.registry.DynamicRegistryManager registries) {
        if (cachedRegistries == registries && cachedState != null) return cachedState;
        var state = PlayStateFactories.S2C.bind(RegistryByteBuf.makeFactory(registries));
        cachedRegistries = registries;
        cachedState = state;
        return state;
    }

    static byte[] encode(ServerPlayerEntity player, Packet<? super ClientPlayPacketListener> packet) {
        var state = playState(player.getRegistryManager());
        return bytes(b -> state.codec().encode(b, packet));
    }

    static void refresh(ServerPlayerEntity player, Recording rec, long key, int type) {
        var manager = player.getServerWorld().getChunkManager();
        var chunk = manager.getWorldChunk(ChunkPos.getPackedX(key), ChunkPos.getPackedZ(key));
        if (chunk != null) {
            var packet = new ChunkDataS2CPacket(chunk, manager.getLightingProvider(), null, null);
            byte[] data = encode(player, packet);
            rec.completeRefresh(type, key, data, player.getWorld().getRegistryKey());
        } else if (type == Archive.CHUNK) {
            rec.initialChunks.remove(key);
        }
    }

    // Flashback's LOCAL action creates the entity but carries no equipment or tracked data.
    static void appearance(ServerPlayerEntity player, Consumer<Packet<ClientPlayPacketListener>> send) {
        var tracker = new EntityTrackerEntry(player.getServerWorld(), player, 1, true, ignored -> {});
        tracker.sendPackets(player, packet -> {
            if (packet instanceof EntityTrackerUpdateS2CPacket || packet instanceof EntityEquipmentUpdateS2CPacket
                    || packet instanceof EntityAttributesS2CPacket) send.accept(packet);
        });
    }

    static void refreshPlayer(ServerPlayerEntity player, Recording recording) {
        appearance(player, packet -> recording.packet(encode(player, packet), false));
    }

    static Segments.Seed seed(ServerPlayerEntity player, Recording rec) {
        var world = player.getServerWorld();
        var server = world.getServer();
        var manager = server.getPlayerManager();
        var rules = world.getGameRules();
        var login = new GameJoinS2CPacket(player.getId(), server.isHardcore(), server.getWorldRegistryKeys(),
                manager.getMaxPlayerCount(), manager.getViewDistance(), manager.getSimulationDistance(),
                rules.getBoolean(GameRules.REDUCED_DEBUG_INFO), !rules.getBoolean(GameRules.DO_IMMEDIATE_RESPAWN),
                rules.getBoolean(GameRules.DO_LIMITED_CRAFTING), player.createCommonPlayerSpawnInfo(world),
                server.shouldEnforceSecureProfile());
        var state = playState(player.getRegistryManager());
        var packets = new ArrayList<Archive.Item>();
        Consumer<Packet<ClientPlayPacketListener>> send = p -> {
            if (Take.allowed(p)) packets.add(new Archive.Item(Archive.GAME, bytes(b -> state.codec().encode(b, p))));
        };
        var visible = new ArrayList<Entity>();
        var profiles = new ArrayList<ServerPlayerEntity>();
        profiles.add(player);
        for (int id : rec.tracked) {
            Entity entity = world.getEntityById(id);
            if (entity == null || entity == player || entity.isRemoved()) continue;
            visible.add(entity);
            if (entity instanceof ServerPlayerEntity other) profiles.add(other);
        }
        send.accept(PlayerListS2CPacket.entryFromPlayer(profiles));
        appearance(player, send);
        send.accept(new WorldTimeUpdateS2CPacket(world.getTime(), world.getTimeOfDay(),
                rules.getBoolean(GameRules.DO_DAYLIGHT_CYCLE)));
        send.accept(new WorldBorderInitializeS2CPacket(world.getWorldBorder()));
        for (Entity e : visible) new EntityTrackerEntry(world, e, 1, true, ignored -> {}).sendPackets(player, send);
        return new Segments.Seed(encode(player, login), local(player), packets);
    }

    // Server thread only. Reuse the last pose while the player stands still.
    static final class Motion {
        private final ArrayList<Entity> changedEntities = new ArrayList<>();
        private double x, y, z;
        private float yaw, pitch, head;
        private boolean ground;
        private Object dimension;
        private int id;

        boolean changed(Entity e) {
            var world = e.getWorld();
            if (dimension == world.getRegistryKey() && id == e.getId()
                    && x == e.getX() && y == e.getY() && z == e.getZ()
                    && yaw == e.getYaw() && pitch == e.getPitch() && head == e.getHeadYaw()
                    && ground == e.isOnGround()) return false;
            dimension = world.getRegistryKey();
            id = e.getId();
            x = e.getX();
            y = e.getY();
            z = e.getZ();
            yaw = e.getYaw();
            pitch = e.getPitch();
            head = e.getHeadYaw();
            ground = e.isOnGround();
            return true;
        }
    }

    static byte[] move(ServerPlayerEntity player, IntSet dirty, Motion motion) {
        boolean own = motion.changed(player);
        if (!own && dirty.isEmpty()) return null;
        var world = player.getServerWorld();
        var changed = motion.changedEntities;
        changed.clear();
        if (own) changed.add(player);
        for (var ids = dirty.iterator(); ids.hasNext();) {
            int id = ids.nextInt();
            Entity entity = world.getEntityById(id);
            if (entity != null && entity != player) changed.add(entity);
        }
        byte[] result = bytes(b -> {
            b.writeVarInt(1);
            b.writeRegistryKey(world.getRegistryKey());
            b.writeVarInt(changed.size());
            for (Entity entity : changed) {
                b.writeVarInt(entity.getId());
                b.writeVec3d(entity.getPos());
                b.writeFloat(entity.getYaw());
                b.writeFloat(entity.getPitch());
                b.writeFloat(entity.getHeadYaw());
                b.writeBoolean(entity.isOnGround());
            }
        });
        changed.clear();
        return result;
    }
}
