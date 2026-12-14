package dev.take;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import dev.take.mixin.MovementAccess;
import dev.take.mixin.SectionAccess;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.network.packet.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.slf4j.*;

public final class Take implements ModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("take");
    static final AttributeKey<Recording> KEY = AttributeKey.valueOf("take:recording");
    private static final ConcurrentMap<UUID, Recording> LIVE = new ConcurrentHashMap<>();
    private static final Set<Thread> WRITERS = ConcurrentHashMap.newKeySet();
    private static final Path ROOT = Path.of("replays-private");
    private static final ChunkPack PACK = new ChunkPack(ROOT.resolve("run-" + UUID.randomUUID()));
    private static final ChunkCache CHUNKS = new ChunkCache();
    private static Thread recovery;
    private static List<byte[]> config;
    private static Set<UUID> players = Set.of(), speakers = Set.of();
    private static final Set<String> WORLD = Set.of("""
            login add_entity add_experience_orb animate block_destruction block_entity_data block_event
            block_update change_difficulty chunks_biomes damage_event entity_event explode game_event
            hurt_animation initialize_border level_chunk_with_light level_event level_particles light_update
            player_info_remove player_info_update remove_entities remove_mob_effect respawn rotate_head
            section_blocks_update set_border_center set_border_lerp_size set_border_size set_border_warning_delay
            set_border_warning_distance set_default_spawn_position set_entity_data set_entity_link set_entity_motion
            set_equipment set_passengers set_time sound_entity sound stop_sound take_item_entity teleport_entity
            update_attributes update_mob_effect projectile_power
            """.trim().split("\\s+"));

    @Override public void onInitialize() {
        recoverInterrupted();
        Path file = FabricLoader.getInstance().getConfigDir().resolve("take.properties");
        try {
            if (Files.notExists(file)) Files.writeString(file, "players=\nvoice=\n", StandardOpenOption.CREATE_NEW);
            Properties properties = new Properties();
            try (var reader = Files.newBufferedReader(file)) { properties.load(reader); }
            Set<UUID> selected = ids(properties.getProperty("players", ""));
            speakers = ids(properties.getProperty("voice", ""));
            players = selected;
            LOG.info("Take enabled for {} players, {} voice IDs, {} chunk workers", players.size(), speakers.size(), ChunkPack.WORKERS);
        } catch (Exception ex) {
            LOG.error("Recording disabled. Check {}", file, ex);
        }
    }

    // Enumerate before accepting connections. Only old files are eligible for repair.
    private static void recoverInterrupted() {
        if (!Files.isDirectory(ROOT)) return;
        List<Path> pending;
        try (var files = Files.walk(ROOT, 3)) {
            pending = files.filter(path -> path.toString().endsWith(".part"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Files.isRegularFile(path.resolveSibling(path.getFileName() + ".idx"),
                            LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (Exception ex) {
            LOG.error("Cannot list interrupted replays", ex);
            return;
        }
        if (pending.isEmpty()) return;
        recovery = Thread.ofVirtual().name("take-recovery").start(() -> {
            for (Path part : pending) {
                try { Checkpoints.recover(part); }
                catch (Exception ex) { LOG.error("Keeping interrupted replay {}", part, ex); }
            }
        });
    }

    private static Set<UUID> ids(String list) {
        Set<UUID> result = new HashSet<>();
        if (!list.isBlank()) for (String item : list.split(",", -1)) {
            UUID uuid = UUID.fromString(item.trim());
            if (!uuid.toString().equalsIgnoreCase(item.trim())) throw new IllegalArgumentException(item);
            result.add(uuid);
        }
        return Set.copyOf(result);
    }

    static Recording audio(UUID listener, UUID speaker) {
        return speakers.contains(listener) && speakers.contains(speaker) ? LIVE.get(listener) : null;
    }

    public static void join(Channel channel, ServerPlayerEntity player) {
        UUID id = player.getUuid();
        if (!players.contains(id)) return;
        if (WRITERS.size() >= 16) {
            LOG.warn("Recording capacity reached, skipping {}", id);
            return;
        }
        try {
            if (config == null) config = Snapshot.config(player.getServer());
            Recording rec = new Recording(id, config, Snapshot.local(player));
            Recording old = LIVE.put(id, rec);
            if (old != null) old.stop(null);
            channel.attr(KEY).set(rec);
            channel.closeFuture().addListener(done -> {
                LIVE.remove(id, rec);
                rec.stop(null);
            });
            Thread writer = Thread.ofVirtual().name("take-" + id).unstarted(() -> {
                try {
                    rec.write(PACK);
                } catch (Exception | LinkageError ex) {
                    LOG.error("Recording failed for {}. Check .part files", id, ex);
                } finally {
                    LIVE.remove(id, rec);
                    WRITERS.remove(Thread.currentThread());
                }
            });
            WRITERS.add(writer);
            writer.start();
        } catch (RuntimeException ex) {
            LOG.error("Cannot start recording for {}", id, ex);
        }
    }

    static boolean allowed(Packet<?> packet) {
        var id = packet.getPacketId().id();
        return id.getNamespace().equals("minecraft") && WORLD.contains(id.getPath());
    }

    public static void encoded(Channel channel, Packet<?> packet, ByteBuf bytes) {
        if (!channel.hasAttr(KEY)) return;
        Recording rec = channel.attr(KEY).get();
        if (rec == null || !rec.active()) return;
        try {
            if (packet instanceof MovementAccess movement) {
                rec.moved(movement.take$entityId());
                return;
            }
            if (packet instanceof UnloadChunkS2CPacket p) {
                rec.terrain(Segments.FORGET, p.pos().toLong(), EMPTY);
                return;
            }
            if (!allowed(packet)) return;
            if (packet instanceof ChunkDataS2CPacket p) {
                byte[] data = LIVE.size() > 1 ? CHUNKS.share(bytes) : ChunkCache.copy(bytes);
                rec.terrain(Archive.CHUNK, ChunkPos.toLong(p.getChunkX(), p.getChunkZ()), data);
                return;
            }
            byte[] data = ChunkCache.copy(bytes);
            if (packet instanceof EntitySpawnS2CPacket p) rec.tracked.add(p.getEntityId());
            if (packet instanceof ExperienceOrbSpawnS2CPacket p) rec.tracked.add(p.getEntityId());
            if (packet instanceof EntitiesDestroyS2CPacket p) p.getEntityIds().forEach((int n) -> rec.tracked.remove(n));
            if (packet instanceof GameJoinS2CPacket p) rec.dimension = p.commonPlayerSpawnInfo().dimension();
            if (packet instanceof PlayerRespawnS2CPacket p && rec.dimension != p.commonPlayerSpawnInfo().dimension()) {
                rec.dimension = p.commonPlayerSpawnInfo().dimension();
                rec.tracked.clear();
                rec.terrain(Segments.RESET, 0, data);
            } else if (packet instanceof BlockUpdateS2CPacket p) {
                rec.terrain(Segments.CHANGE, ChunkPos.toLong(p.getPos()), data);
            } else if (packet instanceof BlockEntityUpdateS2CPacket p) {
                rec.terrain(Segments.CHANGE, ChunkPos.toLong(p.getPos()), data);
            } else if (packet instanceof SectionAccess p) {
                rec.terrain(Segments.CHANGE, p.take$section().toChunkPos().toLong(), data);
            } else if (packet instanceof LightUpdateS2CPacket p) {
                rec.terrain(Segments.CHANGE, ChunkPos.toLong(p.getChunkX(), p.getChunkZ()), data);
            } else {
                if (packet instanceof ChunkBiomeDataS2CPacket p) {
                    for (var biome : p.chunkBiomeData()) rec.refresh.offer(biome.pos().toLong());
                }
                rec.packet(data, packet instanceof GameJoinS2CPacket);
            }
        } catch (RuntimeException ex) {
            rec.stop("packet error");
            LOG.error("Packet capture failed", ex);
        }
    }

    private static final byte[] EMPTY = new byte[0];

    private static final List<Recording> active = new ArrayList<>(16);
    private static int cursor;

    public static void tick(MinecraftServer server) {
        if (LIVE.isEmpty()) return;
        boolean seeded = false;
        int refreshBudget = 2;
        // Rotate priority so continuous terrain edits by one player cannot starve others.
        active.clear();
        LIVE.forEach((id, rec) -> active.add(rec));
        cursor = (cursor + 1) % Math.max(1, active.size());
        for (int i = 0; i < active.size(); i++) {
            var rec = active.get((cursor + i) % active.size());
            var id = rec.player;
            if (LIVE.get(id) != rec) continue;
            if (!rec.ready()) continue;
            var player = server.getPlayerManager().getPlayer(id);
            if (player == null) continue;
            try {
                if (rec.dimension == player.getWorld().getRegistryKey() && refreshBudget > 0) {
                    Long key = rec.refresh.poll();
                    if (key != null) {
                        refreshBudget--;
                        Snapshot.refresh(player, rec, key);
                    }
                }
                var position = Snapshot.move(player, rec.takeMoved(), rec.motion);
                Segments.Seed seed = null;
                if (!seeded && rec.rotationRequested && rec.dimension == player.getWorld().getRegistryKey()) {
                    seed = Snapshot.seed(player, rec);
                    seeded = true;
                }
                synchronized (rec) {
                    rec.tick(position);
                    if (seed != null) rec.rotate(seed);
                }
            } catch (RuntimeException ex) {
                rec.stop("position error");
                LOG.error("Cannot record movement for {}", id, ex);
            }
        }
        active.clear();
    }

    public static void shutdown() {
        LIVE.values().forEach(rec -> rec.stop(null));
        var workers = new ArrayList<>(WRITERS);
        if (recovery != null) workers.add(recovery);
        for (Thread writer : workers) {
            try { writer.join(); }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                LOG.error("Shutdown interrupted, inspect unfinished files", ex);
                break;
            }
        }
        LOG.info("Shared {} chunk packets, avoided copying {} bytes", CHUNKS.hits.sum(), CHUNKS.saved.sum());
        try { PACK.close(); }
        catch (java.io.IOException ex) { LOG.error("Closing chunk pack", ex); }
        LOG.info("Deduplicated {} raw chunk bytes on disk", PACK.reusedBytes());
        CHUNKS.clear();
        config = null;
    }
}
