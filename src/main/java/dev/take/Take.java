package dev.take;

import io.netty.buffer.ByteBuf;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.nio.file.*;
import java.util.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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
    private static final Path GAME = FabricLoader.getInstance().getGameDir();
    static final Path ROOT = GAME.resolve("replays-private");
    static final Path EXPORTS = GAME.resolve("flashback/replays");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final Semaphore EXPORT_SLOT = new Semaphore(
            Runtime.getRuntime().availableProcessors() >= 6 ? 2 : 1, true);
    private static final ConcurrentMap<UUID, PlayerView> VIEWS = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Runnable> notices = new ConcurrentLinkedQueue<>();
    private static ChunkPack pack;
    static final Path SETTINGS = FabricLoader.getInstance().getConfigDir().resolve("take.properties");
    static volatile Policy policy = Policy.parse(Policy.DEFAULTS);
    private static volatile boolean configured;
    private static final Set<UUID> rearm = new HashSet<>();
    private static final Set<UUID> paused = ConcurrentHashMap.newKeySet();
    private static volatile String health = "OK";
    private static Boolean manual;
    private static final ChunkCache CHUNKS = new ChunkCache();
    private static Thread recovery;
    private static List<byte[]> config;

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
        try {
            if (Files.notExists(SETTINGS)) {
                boolean dedicated = FabricLoader.getInstance().getEnvironmentType() == net.fabricmc.api.EnvType.SERVER;
                Policy.save(SETTINGS, dedicated ? Policy.smp(Policy.DEFAULTS) : Policy.DEFAULTS);
            }
            reload();
        } catch (Exception ex) {
            LOG.error("Recording disabled. Check {}", SETTINGS, ex);
        }
        recoverInterrupted();
    }

    static void reload() throws java.io.IOException {
        applyPolicy(null, Policy.parse(Policy.read(SETTINGS)));
    }

    static void applyPolicy(MinecraftServer server, Policy next) {
        Policy previous = policy;
        policy = next;
        Costs.enabled = policy.profile();
        try { Diagnostics.sampling(Costs.enabled); }
        catch (LinkageError | RuntimeException ex) { LOG.warn("JFR unavailable", ex); }
        configured = true;
        if (server != null && (previous.groups() != policy.groups() || previous.voiceAll() != policy.voiceAll() ||
                !previous.voice().equals(policy.voice()))) {
            for (var player : server.getPlayerManager().getPlayerList()) {
                String notice = voiceNotice(player.getUuid());
                player.sendMessage(Text.literal("[Take] " + (notice.isEmpty() ? "Gravação da sua voz desativada" :
                        "Política de gravação" + notice)).formatted(Formatting.GOLD), false);
            }
        }
    }

    static boolean hasActiveRecordings() { return !LIVE.isEmpty(); }

    public static void onChat(ServerPlayerEntity player, String message) {
        if (!configured || player == null || message == null || message.isEmpty()) return;
        var keywords = policy.chatKeywords();
        if (keywords.isEmpty() || !policy.triggers().contains("chat")) return;
        String lower = message.toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (lower.contains(kw)) {
                TakeAPI.event(player, "chat", kw);
                return;
            }
        }
    }

    static String dashboard() {
        return String.join(" • ", dashboardRows());
    }

    static String[] dashboardRows() {
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        return new String[]{"Câmeras " + LIVE.size() + " • Fila " + LIVE.values().stream().mapToInt(Recording::queued).sum()/1024
                + " KiB", "JVM " + used/1048576 + " MiB • Erros " + Costs.ERRORS.count(),
                "Parciais " + Costs.PARTIAL.count() + " • " + health};
    }

    static void history(String message) {
        try {
            Files.createDirectories(ROOT);
            Files.writeString(ROOT.resolve("recovery.log"), LocalDateTime.now() + " " + message + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException ex) { LOG.error("Recovery log", ex); }
    }

    // Enumerate before accepting connections. Only old files are eligible for repair.
    private static void recoverInterrupted() {
        if (!Files.isDirectory(ROOT)) return;
        List<Path> pending;
        try (var files = Files.walk(ROOT, 3)) {
            pending = files.filter(path -> path.toString().endsWith(".part"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(Checkpoints::available).toList();
        } catch (Exception ex) {
            LOG.error("Cannot list interrupted replays", ex);
            return;
        }

        recovery = Thread.ofVirtual().name("take-recovery").start(() -> {
            for (Path part : pending) {
                try {
                    String file = part.getFileName().toString();
                    if (file.endsWith(".take.part") && Files.isRegularFile(part.getParent().resolve(Timeline.INDEX))
                            && Files.exists(part.resolveSibling(file.replace(".take.part", ".recovered.take")))) continue;
                    Path restored = Checkpoints.recover(part);
                    if (restored.toString().endsWith(".take")) Catalog.indexRecovery(part.getParent());
                    health = "Recuperado";
                    history("OK " + restored);
                }
                catch (Exception ex) {
                    health = "Falha de recuperação";
                    Costs.ERRORS.add(1);
                    history("ERROR " + part + " " + ex);
                    LOG.error("Keeping interrupted replay {}", part, ex);
                }
            }
            try { if (configured) Catalog.prune(ROOT, EXPORTS, policy, System.currentTimeMillis()); }
            catch (Exception ex) { LOG.error("Retention failed", ex); Costs.ERRORS.add(1); }
        });
    }

    static Recording recording(UUID id) { return LIVE.get(id); }

    static boolean beginPlayer(ServerPlayerEntity player) {
        PlayerView view = VIEWS.get(player.getUuid());
        if (view == null || !begin(view, player, true)) return false;
        var rec = LIVE.get(player.getUuid());
        if (rec != null && rec.smart) {
            rec.smart = false;
            signal(rec, "manual", "Start");
        }
        return rec != null;
    }

    static void signal(Recording rec, String kind, String label) {
        if (rec != null) rec.event(new Timeline.Event(kind, label.length() > 256 ? label.substring(0,256) : label, "", 0, 0));
    }

    static Recording audio(UUID listener, UUID speaker, boolean group) {
        return configured && policy.allowsAudio(listener, speaker, group) ? LIVE.get(listener) : null;
    }

    private static String voiceNotice(UUID id) {
        Policy p = policy;
        if (!configured || !p.allowsAudio(id, id, false)) return "";
        return p.groups() ? " • Voz gravada, inclusive grupos privados" : " • Voz de proximidade gravada";
    }

    static void updateSettings(MinecraftServer server, Properties options) throws java.io.IOException {
        Policy.save(SETTINGS, options);
        applyPolicy(server, Policy.parse(options));
    }

    private static int smp(ServerCommandSource source) {
        try {
            updateSettings(source.getServer(), Policy.smp(Policy.read(SETTINGS)));
            start(source);
            source.sendMessage(Text.translatableWithFallback("take.cmd.smp_saved",
                    "[Take] Perfil SMP salvo. Todos os jogadores, voz e grupos privados."));
            return 1;
        } catch (Exception ex) {
            LOG.error("SMP settings", ex);
            source.sendError(Text.translatableWithFallback("take.cmd.smp_error",
                    "Não foi possível salvar take.properties"));
            return 0;
        }
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(literal("take")
                .then(literal("smp").requires(Take::controls).executes(ctx -> smp(ctx.getSource())))
                .then(literal("config").requires(Take::controls).executes(ctx ->
                        AdminPayload.open(ctx.getSource().getPlayer())))
                .then(literal("start").requires(Take::controls)
                        .executes(ctx -> start(ctx.getSource()))
                        .then(argument("player", EntityArgumentType.player())
                                .executes(ctx -> startPlayer(ctx.getSource(), EntityArgumentType.getPlayer(ctx, "player")))))
                .then(literal("stop").requires(Take::controls)
                        .executes(ctx -> stop(ctx.getSource()))
                        .then(argument("player", EntityArgumentType.player())
                                .executes(ctx -> stopPlayer(ctx.getSource(), EntityArgumentType.getPlayer(ctx, "player")))))
                .then(literal("pause").requires(Take::controls)
                        .executes(ctx -> pauseAll(ctx.getSource()))
                        .then(argument("player", EntityArgumentType.player())
                                .executes(ctx -> pausePlayer(ctx.getSource(), EntityArgumentType.getPlayer(ctx, "player")))))
                .then(literal("resume").requires(Take::controls)
                        .executes(ctx -> resumeAll(ctx.getSource()))
                        .then(argument("player", EntityArgumentType.player())
                                .executes(ctx -> resumePlayer(ctx.getSource(), EntityArgumentType.getPlayer(ctx, "player")))))
                .then(literal("export").requires(Take::controls)
                        .then(argument("session", StringArgumentType.word())
                                .executes(ctx -> exportCommand(ctx.getSource(), StringArgumentType.getString(ctx, "session"), 0, Integer.MAX_VALUE))
                                .then(argument("startTick", IntegerArgumentType.integer(0))
                                        .then(argument("endTick", IntegerArgumentType.integer(1))
                                                .executes(ctx -> exportCommand(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "session"),
                                                        IntegerArgumentType.getInteger(ctx, "startTick"),
                                                        IntegerArgumentType.getInteger(ctx, "endTick")))))))
                .then(literal("mark").requires(Take::controls)
                        .then(argument("label", StringArgumentType.greedyString()).executes(ctx -> {
                            String label = ctx.getArgument("label", String.class);
                            LIVE.values().forEach(r -> signal(r, "manual", label));
                            ctx.getSource().sendMessage(Text.literal("[Take] " + label + " • " + LIVE.size()));
                            return LIVE.size();
                        })))
                .then(literal("clip").requires(Take::controls).executes(ctx -> {
                    LIVE.values().forEach(r -> signal(r, "manual", "Instant replay"));
                    ctx.getSource().sendMessage(Text.translatableWithFallback("take.cmd.clip",
                            "[Take] Marcado em %s câmeras.", LIVE.size()));
                    return LIVE.size();
                }))
                .then(literal("diagnostics").requires(Take::controls).executes(ctx -> {
                    ctx.getSource().sendMessage(Text.literal(dashboard() + " • replays-private/costs.csv"));
                    Thread.startVirtualThread(Take::writeCosts);
                    return 1;
                }))
                .then(literal("status").executes(ctx -> status(ctx.getSource()))));
    }

    static void writeCosts() {
        try {
            Files.createDirectories(ROOT);
            Path tmp = Files.createTempFile(ROOT, "costs-", ".tmp");
            try {
                Files.writeString(tmp, Costs.report());
                Policy.moveReplace(tmp, ROOT.resolve("costs.csv"));
            } finally { Files.deleteIfExists(tmp); }
        } catch (Exception ex) { LOG.error("Diagnostics", ex); }
    }

    static boolean controls(ServerCommandSource source) {
        var server = source.getServer();
        var player = source.getPlayer();
        if (server == null) return false;
        if (player == null) return source.getEntity() == null && source.hasPermissionLevel(4);
        return operator(player);
    }

    static boolean operator(ServerPlayerEntity player) {
        var server = player.getServerWorld().getServer();
        return (!server.isDedicated() && server.isHost(player.getGameProfile())) ||
                player.hasPermissionLevel(3);
    }

    private static int startPlayer(ServerCommandSource source, ServerPlayerEntity player) {
        paused.remove(player.getUuid());
        String name = player.getGameProfile().getName();
        if (beginPlayer(player)) {
            source.sendMessage(Text.translatableWithFallback("take.cmd.start_player",
                    "[Take] Gravação iniciada para %s.", name));
            return 1;
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.start_player_fail",
                "[Take] %s já está gravando ou indisponível.", name));
        return 0;
    }

    private static int stopPlayer(ServerCommandSource source, ServerPlayerEntity player) {
        UUID id = player.getUuid();
        String name = player.getGameProfile().getName();
        rearm.remove(id);
        Recording rec = LIVE.remove(id);
        if (rec == null) {
            source.sendMessage(Text.translatableWithFallback("take.cmd.stop_player_fail",
                    "[Take] %s não está gravando.", name));
            return 0;
        }
        rec.stop(null);
        if (LIVE.isEmpty()) CHUNKS.clear();
        player.sendMessage(Text.translatableWithFallback("take.cmd.stopped_player",
                "[Take] Gravação encerrada. Salvando…"), false);
        source.sendMessage(Text.translatableWithFallback("take.cmd.stop_player",
                "[Take] Gravação encerrada para %s.", name));
        return 1;
    }

    private static int pauseAll(ServerCommandSource source) {
        int count = 0;
        for (var player : source.getServer().getPlayerManager().getPlayerList()) {
            paused.add(player.getUuid());
            Recording rec = LIVE.remove(player.getUuid());
            if (rec != null) {
                rec.stop(null);
                count++;
            }
        }
        if (LIVE.isEmpty()) CHUNKS.clear();
        source.sendMessage(Text.translatableWithFallback("take.cmd.pause_all",
                "[Take] Pausadas %s câmeras. Use /take resume para continuar.", count));
        return count;
    }

    private static int pausePlayer(ServerCommandSource source, ServerPlayerEntity player) {
        paused.add(player.getUuid());
        String name = player.getGameProfile().getName();
        Recording rec = LIVE.remove(player.getUuid());
        if (rec != null) {
            rec.stop(null);
            if (LIVE.isEmpty()) CHUNKS.clear();
            source.sendMessage(Text.translatableWithFallback("take.cmd.pause_player",
                    "[Take] Gravação pausada para %s.", name));
            return 1;
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.pause_player_marked",
                "[Take] %s marcado como pausado.", name));
        return 0;
    }

    private static int resumeAll(ServerCommandSource source) {
        paused.clear();
        int count = 0;
        for (var player : source.getServer().getPlayerManager().getPlayerList()) {
            if (beginPlayer(player)) count++;
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.resume_all",
                "[Take] Retomadas %s câmeras.", count));
        return count;
    }

    private static int resumePlayer(ServerCommandSource source, ServerPlayerEntity player) {
        paused.remove(player.getUuid());
        String name = player.getGameProfile().getName();
        if (beginPlayer(player)) {
            source.sendMessage(Text.translatableWithFallback("take.cmd.resume_player",
                    "[Take] Gravação retomada para %s.", name));
            return 1;
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.resume_player_fail",
                "[Take] Não foi possível retomar %s.", name));
        return 0;
    }

    private static int exportCommand(ServerCommandSource source, String query, int startTick, int endTick) {
        if (endTick <= startTick) {
            source.sendError(Text.translatableWithFallback("take.cmd.export_bad_range",
                    "[Take] endTick deve ser maior que startTick."));
            return 0;
        }
        var server = source.getServer();
        source.sendMessage(Text.translatableWithFallback("take.cmd.export_searching",
                "[Take] Buscando sessão \"%s\" para exportar…", query));
        Thread.startVirtualThread(() -> {
            try {
                var entries = Catalog.read(ROOT);
                var match = entries.stream()
                        .filter(e -> e.id().toString().startsWith(query)
                                || e.session().getFileName().toString().contains(query)
                                || e.name().equalsIgnoreCase(query))
                        .findFirst().orElse(null);
                if (match == null) {
                    server.execute(() -> source.sendError(Text.translatableWithFallback("take.cmd.export_not_found",
                            "[Take] Sessão não encontrada: %s", query)));
                    return;
                }
                EXPORT_SLOT.acquireUninterruptibly();
                try {
                    Files.createDirectories(EXPORTS);
                    String suffix = (startTick > 0 || endTick < Integer.MAX_VALUE)
                            ? "_trim_" + startTick + "-" + endTick : "";
                    String safe = match.name().replaceAll("[^A-Za-z0-9_-]", "_");
                    Path out = EXPORTS.resolve("Take-" + STAMP.format(LocalDateTime.now()) + "_" + safe + suffix + ".zip");
                    int ticks = new Export().write(match.session(), out, startTick, endTick);
                    server.execute(() -> source.sendMessage(Text.translatableWithFallback("take.cmd.export_done",
                            "[Take] Exportado (%s ticks): %s", ticks, out.getFileName().toString())));
                } finally { EXPORT_SLOT.release(); }
            } catch (Exception ex) {
                LOG.error("Export command failed", ex);
                server.execute(() -> source.sendError(Text.translatableWithFallback("take.cmd.export_fail",
                        "[Take] Falha ao exportar: %s", ex.getMessage())));
            }
        });
        return 1;
    }

    private static int start(ServerCommandSource source) {
        manual = true;
        paused.clear();
        int count = 0;
        for (var player : source.getServer().getPlayerManager().getPlayerList()) {
            PlayerView view = VIEWS.get(player.getUuid());
            Recording rec = LIVE.get(player.getUuid());
            if (rec != null && rec.smart && rec.active()) {
                rec.smart = false;
                signal(rec, "manual", "Start");
                count++;
            }
            else if (view != null && begin(view, player, true)) count++;
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.started",
                "[Take] Novas gravações: %s. Quem entrar também será gravado.", count));
        return count;
    }

    private static int stop(ServerCommandSource source) {
        manual = false;
        rearm.clear();
        paused.clear();
        int count = LIVE.size();
        LIVE.forEach((id, rec) -> {
            LIVE.remove(id, rec);
            rec.stop(null);
        });
        if (LIVE.isEmpty()) CHUNKS.clear();
        if (count > 0) {
            for (var player : source.getServer().getPlayerManager().getPlayerList())
                player.sendMessage(Text.translatableWithFallback("take.cmd.stopped_player",
                        "[Take] Gravação encerrada. Salvando…"), false);
        }
        source.sendMessage(Text.translatableWithFallback("take.cmd.stopped",
                "[Take] Gravação automática pausada até /take start ou reinício do mundo."));
        return count;
    }

    private static int status(ServerCommandSource source) {
        var player = source.getPlayer();
        Recording rec = player == null ? null : LIVE.get(player.getUuid());
        String own = player == null ? "" : rec == null || !rec.active() ? "Sua câmera está desligada. "
                : rec.buffering ? "Buffer inteligente ativo. " : rec.committed ? "Sua câmera está gravando. " : "Preparando sua gravação. ";
        String destination = !source.getServer().isDedicated() ? " ZIPs em flashback/replays." : " Dados em replays-private.";
        source.sendMessage(Text.literal("[Take] " + own + "Câmeras ativas: " + LIVE.size() + "."
                + (Boolean.FALSE.equals(manual) ? " Início automático pausado." : "")
                + (controls(source) ? destination : "")));
        return LIVE.size();
    }

    static void sampleView(UUID id, net.minecraft.util.math.Vec3d pos, float yaw, float pitch) {
        Recording rec = LIVE.get(id);
        if (rec != null && rec.ready()) rec.view.look(System.nanoTime(), pos, yaw, pitch);
    }

    public static void join(Channel channel, ServerPlayerEntity player, boolean local) {
        if (channel == null || player == null) return;
        UUID id = player.getUuid();
        var server = player.getServer();
        // Flashback also starts an integrated server when the user opens a replay.
        if (server == null || server.getClass().getName().startsWith("com.moulberry.flashback.")) return;
        PlayerView view = new PlayerView(channel);
        if (local && channel.pipeline().get("take-local") == null)
            channel.pipeline().addLast("take-local", new LocalCapture(player.getRegistryManager()));
        channel.attr(PlayerView.KEY).set(view);
        VIEWS.put(id, view);
        channel.closeFuture().addListener(done -> {
            VIEWS.remove(id, view);
            paused.remove(id);
            Recording rec = channel.attr(KEY).getAndSet(null);
            if (rec != null) {
                LIVE.remove(id, rec);
                if (LIVE.isEmpty()) CHUNKS.clear();
                rec.finish("leave", rec.timeline.name);
            }
        });
        boolean automatic = configured && policy.accepts(id, server.isDedicated()) && !paused.contains(id);
        if (manual != null ? manual : automatic) begin(view, player, false);
        if (!LIVE.containsKey(id) && !voiceNotice(id).isEmpty())
            notify(server, id, "Outras perspectivas podem incluir sua voz" + voiceNotice(id));
    }

    private static boolean begin(PlayerView view, ServerPlayerEntity player, boolean resume) {
        UUID id = player.getUuid();
        Channel channel = view.channel;
        MinecraftServer server = player.getServer();
        Recording existing = LIVE.get(id);
        if (existing != null && existing.active() && channel.attr(KEY).get() == existing) return false;
        int limit = policy.maxSessions();
        if (!channel.isOpen() || WRITERS.size() >= limit) {
            LOG.warn("Cannot record {}, offline or capacity reached ({})", id, limit);
            notify(server, id, "Câmera indisponível. Verifique o limite de " + limit + " sessões.");
            return false;
        }
        try {
            if (pack == null) pack = new ChunkPack(ROOT.resolve("run-" + UUID.randomUUID()), policy.zstd(), policy.zstdLevel());
            ChunkPack storage = pack;
            if (config == null) config = Snapshot.config(server);
            Recording rec = new Recording(id, config, Snapshot.local(player));
            rec.timeline = new Timeline(player.getGameProfile().getName(), server.getTicks() - (resume ? 1 : 0));
            rec.policy = policy;
            rec.smart = rec.buffering = policy.mode() == Policy.Mode.SMART && !Boolean.TRUE.equals(manual);
            if (resume) {
                view.resume(rec);
                rec.resume(Snapshot.seed(player, rec));
                rec.tick(null);
            }
            Recording old = LIVE.put(id, rec);
            if (old != null) old.stop(null);
            channel.attr(KEY).set(rec);
            if (!channel.isOpen()) {
                LIVE.remove(id, rec);
                rec.stop(null);
                return false;
            }
            String name = player.getGameProfile().getName().replaceAll("[^A-Za-z0-9_-]", "_");
            String title = STAMP.format(LocalDateTime.now()) + "_" + name + "_" + UUID.randomUUID().toString().substring(0, 8);
            boolean export = !server.isDedicated();
            boolean host = export && server.isHost(player.getGameProfile());
            Thread writer = Thread.ofVirtual().name("take-" + id).unstarted(() -> {
                try {
                    Path session = rec.write(storage);
                    if (session == null) {
                        if (rec.fault() != null) {
                            Costs.ERRORS.add(1);
                            notify(server, id, "Falha no buffer inteligente. Consulte o log.");
                        }
                        return;
                    }
                    if (rec.timeline.shortened) notify(server, id, "Histórico reduzido pelo limite de memória.");
                    rec.timeline.save(session, id, export ? "Take-" + title + ".zip" : "", rec.partial);
                    if (rec.fault() != null) notify(server, id, "Gravação parcial. Consulte o log.");
                    if (export) {
                        EXPORT_SLOT.acquireUninterruptibly();
                        try {
                            Files.createDirectories(EXPORTS);
                            Path result = EXPORTS.resolve("Take-" + title + ".zip");
                            new Export().write(session, result);
                            LOG.info("Flashback replay saved to {}", result);
                            notify(server, id, host ? "Salvo em flashback/replays/" + result.getFileName()
                                    : "Sua gravação foi salva no computador do anfitrião.");
                        } finally { EXPORT_SLOT.release(); }
                    } else notify(server, id, "Gravação salva em replays-private.");
                } catch (Exception | LinkageError ex) {
                    Costs.ERRORS.add(1);
                    health = "Erro de gravação";
                    history("ERROR " + id + " " + ex);
                    LOG.error("Recording or export failed for {}. Check replays-private", id, ex);
                    notify(server, id, "Falha ao gravar ou exportar. Verifique replays-private e o log.");
                } finally {
                    channel.attr(KEY).compareAndSet(rec, null);
                    LIVE.remove(id, rec);
                    WRITERS.remove(Thread.currentThread());
                }
            });
            WRITERS.add(writer);
            writer.start();
            return true;
        } catch (RuntimeException ex) {
            LOG.error("Cannot start recording for {}", id, ex);
            notify(server, id, "Não foi possível iniciar a gravação. Consulte o log.");
            return false;
        }
    }

    private static void notify(MinecraftServer server, UUID id, String message) {
        notices.add(() -> {
            var player = server.getPlayerManager().getPlayer(id);
            if (player != null) player.sendMessage(Text.literal("[Take] " + message), false);
        });
    }

    static boolean allowed(Packet<?> packet) {
        var id = packet.getPacketId().id();
        return id.getNamespace().equals("minecraft") && WORLD.contains(id.getPath());
    }

    static void observe(Channel channel, Packet<?> packet) {
        if (!(packet instanceof EntitySpawnS2CPacket || packet instanceof ExperienceOrbSpawnS2CPacket ||
                packet instanceof EntitiesDestroyS2CPacket || packet instanceof ChunkDataS2CPacket ||
                packet instanceof UnloadChunkS2CPacket || packet instanceof GameJoinS2CPacket ||
                packet instanceof PlayerRespawnS2CPacket)) return;
        if (channel.hasAttr(PlayerView.KEY)) {
            var view = channel.attr(PlayerView.KEY).get();
            if (view != null) view.observe(packet);
        }
    }

    public static void encoded(Channel channel, Packet<?> packet, ByteBuf bytes) {
        if (!channel.hasAttr(PlayerView.KEY) && !channel.hasAttr(KEY)) return;
        // Some modpacks also run the vanilla encoder on the integrated host channel.
        if (channel.pipeline().get(LocalCapture.class) == null) captured(channel, packet, bytes);
    }

    static void captured(Channel channel, Packet<?> packet, ByteBuf bytes) {
        long start = Costs.start();
        try { capture(channel, packet, bytes); }
        finally { Costs.PACKET.end(start, bytes == null ? 0 : bytes.readableBytes()); }
    }

    private static void capture(Channel channel, Packet<?> packet, ByteBuf bytes) {
        observe(channel, packet);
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
                long start = Costs.start();
                byte[] data = LIVE.size() > 1 ? CHUNKS.share(bytes) : ChunkCache.copy(bytes);
                Costs.CHUNK_COPY.end(start, data.length);
                rec.terrain(Archive.CHUNK, ChunkPos.toLong(p.getChunkX(), p.getChunkZ()), data);
                return;
            }
            long start = Costs.start();
            byte[] data = ChunkCache.copy(bytes);
            if (packet instanceof EntitySpawnS2CPacket p) rec.tracked.add(p.getEntityId());
            if (packet instanceof ExperienceOrbSpawnS2CPacket p) rec.tracked.add(p.getEntityId());
            if (packet instanceof EntitiesDestroyS2CPacket p) p.getEntityIds().forEach((int n) -> rec.tracked.remove(n));
            if (packet instanceof GameJoinS2CPacket p) rec.dimension = p.commonPlayerSpawnInfo().dimension();
            if (packet instanceof PlayerRespawnS2CPacket p) {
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
            if (packet instanceof PlayerRespawnS2CPacket) rec.refreshPlayer.set(true);
            if (packet instanceof LightUpdateS2CPacket) Costs.LIGHT.end(start, data.length);
            else if (packet instanceof BlockUpdateS2CPacket || packet instanceof BlockEntityUpdateS2CPacket ||
                    packet instanceof SectionAccess) Costs.BLOCK.end(start, data.length);
        } catch (RuntimeException ex) {
            rec.stop("packet error");
            LOG.error("Packet capture failed", ex);
        }
    }

    private static final byte[] EMPTY = new byte[0];

    private static final List<Recording> active = new ArrayList<>(16);
    private static int cursor;

    public static void tick(MinecraftServer server) {
        for (Runnable notice; (notice = notices.poll()) != null;) notice.run();
        if (!rearm.isEmpty()) {
            int maxWriters = policy.maxSessions();
            for (var it = rearm.iterator(); it.hasNext() && WRITERS.size() < maxWriters;) {
                UUID id = it.next();
                it.remove();
                var player = server.getPlayerManager().getPlayer(id);
                if (player != null && !LIVE.containsKey(id) && !paused.contains(id) && manual == null &&
                        policy.accepts(id, server.isDedicated())) {
                    PlayerView view = VIEWS.get(id);
                    if (view != null) begin(view, player, true);
                }
            }
        }
        if (LIVE.isEmpty()) return;
        boolean seeded = false;
        int refreshBudget = 2;
        int terrainBudget = 8;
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
                if (rec.expired()) {
                    LIVE.remove(id, rec);
                    rec.stop(null);
                    if (rec.smart && manual == null) rearm.add(id);
                    continue;
                }
                if (rec.submitted % 20 == 0 || rec.sampleWorld != player.getWorld().getRegistryKey()) {
                    rec.sampleWorld = player.getWorld().getRegistryKey();
                    rec.event(new Timeline.Event("sample", "", player.getWorld().getRegistryKey().getValue().toString(),
                            player.getX(), player.getZ()));
                }
                if ((rec.committed || rec.buffering) && !rec.announced) {
                    rec.announced = true;
                    Text text = Text.literal((rec.buffering ? "● Take — buffer inteligente ativo" :
                            "● Take — gravando sua perspectiva") + voiceNotice(id)).formatted(Formatting.RED);
                    player.sendMessage(text, true);
                    player.sendMessage(text, false);
                }
                if (rec.dimension == player.getWorld().getRegistryKey()) {
                    if (terrainBudget > 0 && !rec.initialChunks.isEmpty() && rec.canBackfill()) {
                        // Fill the player's surroundings first, within the shared tick budget.
                        var center = player.getChunkPos();
                        if (rec.initialChunks.contains(center.toLong())) {
                            Snapshot.refresh(player, rec, center.toLong(), Archive.CHUNK);
                            terrainBudget--;
                        }
                        for (int dx = -1; dx <= 1 && terrainBudget > 0; dx++) {
                            for (int dz = -1; dz <= 1 && terrainBudget > 0; dz++) {
                                if (dx == 0 && dz == 0) continue;
                                long key = ChunkPos.toLong(center.x + dx, center.z + dz);
                                if (rec.initialChunks.contains(key)) {
                                    Snapshot.refresh(player, rec, key, Archive.CHUNK);
                                    terrainBudget--;
                                }
                            }
                        }
                        var initial = rec.initialChunks.iterator();
                        while (terrainBudget > 0 && initial.hasNext()) {
                            long chunk = initial.next();
                            if (!rec.initialChunks.contains(chunk)) continue;
                            Snapshot.refresh(player, rec, chunk, Archive.CHUNK);
                            terrainBudget--;
                        }
                    }
                    Long key = refreshBudget > 0 ? rec.refresh.poll() : null;
                    if (key != null) {
                        refreshBudget--;
                        Snapshot.refresh(player, rec, key, Segments.REFRESH);
                    }
                }
                if (rec.dimension == player.getWorld().getRegistryKey() && rec.refreshPlayer.getAndSet(false))
                    Snapshot.refreshPlayer(player, rec);
                byte[] camera = rec.view.capture(player, rec);
                long motionStart = Costs.start();
                var position = Snapshot.move(player, rec.takeMoved(), rec.motion);
                Costs.ENTITY.end(motionStart, position == null ? 0 : position.length);
                Segments.Seed seed = null;
                if (!seeded && rec.rotationRequested && rec.dimension == player.getWorld().getRegistryKey()) {
                    long start = Costs.start();
                    seed = Snapshot.seed(player, rec);
                    Costs.SNAPSHOT.end(start, seed.weight());
                    seeded = true;
                }
                synchronized (rec) {
                    rec.tick(position, camera);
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
        LIVE.values().forEach(rec -> rec.finish("leave", rec.timeline.name));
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
        if (pack != null) {
            try {
                pack.close();
                if (Files.isDirectory(pack.directory) && WRITERS.isEmpty())
                    Files.writeString(pack.directory.resolve("closed"), "Take", StandardOpenOption.CREATE_NEW);
            }
            catch (java.io.IOException ex) { LOG.error("Closing chunk pack", ex); }
            LOG.info("Deduplicated {} raw chunk bytes on disk", pack.reusedBytes());
            pack = null;
        }
        if (Costs.enabled) writeCosts();
        manual = null;
        rearm.clear();
        paused.clear();
        LIVE.clear();
        VIEWS.clear();
        notices.clear();
        CHUNKS.clear();
        config = null;
    }
}
