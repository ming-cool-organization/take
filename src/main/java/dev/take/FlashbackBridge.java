package dev.take;

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Optional Flashback 0.39 bridge. Only loaded on the client. */
public final class FlashbackBridge {
    record Cursor(UUID id, int tick) {}
    private static Cursor pending;
    private static long deadline;
    private static Object lastReplay;
    private static boolean checkedCamera;
    private static int nameTick;
    private static final boolean HAS_FLASHBACK = FabricLoader.getInstance().isModLoaded("flashback");

    private static class Api {
        static final Method GET_SERVER, IS_EXPORTING, OPEN_WORLD;
        static final Method GET_META, GET_TICK, GO_TO_TICK, LOCAL_PLAYER_ID;
        static final Field REPLAY_ID, META_NAME, REPLAY_PAUSED;
        static {
            try {
                Class<?> fb = Class.forName("com.moulberry.flashback.Flashback");
                Class<?> srv = Class.forName("com.moulberry.flashback.playback.ReplayServer");
                Class<?> meta = Class.forName("com.moulberry.flashback.record.FlashbackMeta");
                GET_SERVER = fb.getMethod("getReplayServer");
                IS_EXPORTING = fb.getMethod("isExporting");
                OPEN_WORLD = fb.getMethod("openReplayWorld", Path.class);
                GET_META = srv.getMethod("getMetadata");
                GET_TICK = srv.getMethod("getReplayTick");
                GO_TO_TICK = srv.getMethod("goToReplayTick", int.class);
                LOCAL_PLAYER_ID = srv.getMethod("getLocalPlayerId");
                REPLAY_ID = meta.getField("replayIdentifier");
                META_NAME = meta.getField("name");
                REPLAY_PAUSED = srv.getField("replayPaused");
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    static Object server() throws ReflectiveOperationException {
        return Api.GET_SERVER.invoke(null);
    }

    static int localPlayerId(Object replay) throws ReflectiveOperationException {
        return (int) Api.LOCAL_PLAYER_ID.invoke(replay);
    }

    private static UUID id(Object server) throws ReflectiveOperationException {
        Object meta = Api.GET_META.invoke(server);
        return (UUID) Api.REPLAY_ID.get(meta);
    }

    static Cursor current() {
        if (!HAS_FLASHBACK) return null;
        try {
            Object server = server();
            return server == null ? null : new Cursor(id(server), (int) Api.GET_TICK.invoke(server));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            Take.LOG.warn("Flashback integration unavailable", ex);
            return null;
        }
    }

    static void open(Catalog.Entry entry, int tick) throws ReflectiveOperationException {
        Path zip = entry.zip(Take.EXPORTS);
        if (zip == null || !Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException(Text.translatable("take.error.zip_unavailable").getString());
        if (MinecraftClient.getInstance().world != null && current() == null)
            throw new IllegalArgumentException(Text.translatable("take.error.leave_world").getString());
        Api.OPEN_WORLD.invoke(null, zip);
        if (tick >= 0) {
            pending = new Cursor(entry.id(), tick);
            deadline = System.nanoTime() + 90_000_000_000L;
        } else pending = null;
    }

    public static void tick(MinecraftClient client) {
        if (!HAS_FLASHBACK) return;
        Object replay = null;
        try { replay = server(); }
        catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {}

        if (client.world == null || client.player == null || replay == null) {
            if (lastReplay != null) {
                FlashbackAudio.reset();
                FlashbackExport.resetSelection();
                lastReplay = null;
            }
            checkedCamera = false;
        } else {
            // Detect replay switches even without a null-world tick boundary, and load audio
            // independently of camera framing / export state / renamed replay titles.
            if (replay != lastReplay) {
                FlashbackAudio.reset();
                FlashbackExport.resetSelection();
                lastReplay = replay;
                checkedCamera = false;
                try {
                    FlashbackAudio.load(client, replay, id(replay));
                } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                    Take.LOG.warn("Cannot load Take audio for replay", ex);
                }
            }
            if (++nameTick >= 20) {
                nameTick = 0;
                FlashbackAudio.refreshSpeakerNames(client);
            }
            if (!checkedCamera && client.player.age >= 5) {
                try {
                    checkedCamera = framePlayer(client, replay) || client.player.age >= 80;
                } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                    checkedCamera = true;
                    Take.LOG.warn("Cannot frame Take replay", ex);
                }
            }
        }
        if (pending == null) return;
        try {
            if (System.nanoTime() - deadline > 0) throw new IllegalStateException("Flashback timeout");
            if (client.world == null || client.player == null || replay == null) return;
            if (!pending.id.equals(id(replay))) return;
            Api.REPLAY_PAUSED.setBoolean(replay, true);
            Api.GO_TO_TICK.invoke(replay, pending.tick);
            pending = null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            pending = null;
            Take.LOG.error("Cannot synchronize Flashback replay", ex);
            if (client.player != null) client.player.sendMessage(Text.translatable("take.error.sync_failed"), false);
        }
    }

    // Flashback can place its free camera exactly inside the recorded player's head.
    private static boolean framePlayer(MinecraftClient client, Object replay) throws ReflectiveOperationException {
        if (replay == null || (boolean) Api.IS_EXPORTING.invoke(null)) return true;
        Object meta = Api.GET_META.invoke(replay);
        String title = (String) Api.META_NAME.get(meta);
        if (title == null || !title.startsWith("Take ")) return true;
        int id = localPlayerId(replay);
        var subject = client.world.getEntityById(id);
        if (subject == null) return false;
        var viewer = client.player;
        if (client.getCameraEntity() != viewer || !viewer.isSpectator() || viewer.squaredDistanceTo(subject) > 0.09)
            return true;
        Vec3d eye = subject.getEyePos();
        Vec3d back = Vec3d.fromPolar(12, subject.getYaw()).multiply(-3.5);
        double bestDist = 0;
        Vec3d bestOffset = null;
        int bestIdx = 0;
        for (int i = 0; i < 4; i++) {
            Vec3d offset = back.rotateY(i * (float) Math.PI / 2);
            var hit = client.world.raycast(new RaycastContext(eye, eye.add(offset),
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, viewer));
            double distance = eye.distanceTo(hit.getPos()) - 0.25;
            if (distance > bestDist) {
                bestDist = distance;
                bestOffset = offset;
                bestIdx = i;
            }
            if (distance >= 1.2) break;
        }
        if (bestOffset != null && bestDist >= 0.4) {
            Vec3d camera = eye.add(bestOffset.normalize().multiply(bestDist));
            viewer.setPosition(camera.subtract(0, viewer.getStandingEyeHeight(), 0));
            viewer.setYaw(subject.getYaw() - bestIdx * 90);
            viewer.setPitch(12);
        }
        return true;
    }
}
