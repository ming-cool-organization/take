package dev.take;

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
    private static boolean checkedCamera;
    private static final boolean HAS_FLASHBACK = FabricLoader.getInstance().isModLoaded("flashback");

    private static Class<?> api() throws ClassNotFoundException {
        return Class.forName("com.moulberry.flashback.Flashback");
    }

    static Object server() throws ReflectiveOperationException {
        return api().getMethod("getReplayServer").invoke(null);
    }

    private static UUID id(Object server) throws ReflectiveOperationException {
        Object meta = server.getClass().getMethod("getMetadata").invoke(server);
        return (UUID) meta.getClass().getField("replayIdentifier").get(meta);
    }

    static Cursor current() {
        if (!HAS_FLASHBACK) return null;
        try {
            Object server = server();
            return server == null ? null : new Cursor(id(server),
                    (int)server.getClass().getMethod("getReplayTick").invoke(server));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            Take.LOG.warn("Flashback integration unavailable", ex);
            return null;
        }
    }

    static void open(Catalog.Entry entry, int tick) throws ReflectiveOperationException {
        Path zip = entry.zip(Take.EXPORTS);
        if (zip == null || !Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("ZIP indisponível");
        if (MinecraftClient.getInstance().world != null && current() == null)
            throw new IllegalArgumentException("Saia do mundo para abrir o replay");
        api().getMethod("openReplayWorld", Path.class).invoke(null, zip);
        if (tick >= 0) {
            pending = new Cursor(entry.id(), tick);
            deadline = System.nanoTime() + 90_000_000_000L;
        } else pending = null;
    }

    public static void tick(MinecraftClient client) {
        if (!HAS_FLASHBACK) return;
        if (client.world == null || client.player == null) {
            FlashbackAudio.reset();
            checkedCamera = false;
        } else if (!checkedCamera && client.player.age >= 5) {
            try {
                checkedCamera = framePlayer(client) || client.player.age >= 80;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                checkedCamera = true;
                Take.LOG.warn("Cannot frame Take replay", ex);
            }
        }
        if (pending == null) return;
        try {
            if (System.nanoTime() > deadline) throw new IllegalStateException("Flashback timeout");
            if (client.world == null || client.player == null) return;
            Object server = server();
            if (server == null || !pending.id.equals(id(server))) return;
            server.getClass().getField("replayPaused").setBoolean(server, true);
            server.getClass().getMethod("goToReplayTick", int.class).invoke(server, pending.tick);
            pending = null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            pending = null;
            Take.LOG.error("Cannot synchronize Flashback replay", ex);
            if (client.player != null) client.player.sendMessage(Text.literal("Take • Falha ao sincronizar"), false);
        }
    }

    // Flashback can place its free camera exactly inside the recorded player's head.
    private static boolean framePlayer(MinecraftClient client) throws ReflectiveOperationException {
        Object replay = server();
        if (replay == null || (boolean) api().getMethod("isExporting").invoke(null)) return true;
        Object meta = replay.getClass().getMethod("getMetadata").invoke(replay);
        String title = (String) meta.getClass().getField("name").get(meta);
        if (title == null || !title.startsWith("Take ")) return true;
        FlashbackAudio.load(client, replay, id(replay));
        int id = (int) replay.getClass().getMethod("getLocalPlayerId").invoke(replay);
        var subject = client.world.getEntityById(id);
        if (subject == null) return false;
        var viewer = client.player;
        if (client.getCameraEntity() != viewer || !viewer.isSpectator() || viewer.squaredDistanceTo(subject) > 0.09)
            return true;
        Vec3d eye = subject.getEyePos();
        Vec3d back = Vec3d.fromPolar(12, subject.getYaw()).multiply(-3.5);
        for (int i = 0; i < 4; i++) {
            Vec3d offset = back.rotateY(i * (float) Math.PI / 2);
            var hit = client.world.raycast(new RaycastContext(eye, eye.add(offset),
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, viewer));
            double distance = eye.distanceTo(hit.getPos()) - 0.25;
            if (distance < 1.2) continue;
            Vec3d camera = eye.add(offset.normalize().multiply(distance));
            viewer.setPosition(camera.subtract(0, viewer.getStandingEyeHeight(), 0));
            viewer.setYaw(subject.getYaw() - i * 90);
            viewer.setPitch(12);
            break;
        }
        return true;
    }
}
