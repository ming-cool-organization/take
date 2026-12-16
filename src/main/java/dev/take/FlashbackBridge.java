package dev.take;

import java.nio.file.*;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/** Optional Flashback 0.39 bridge. Only loaded on the client. */
public final class FlashbackBridge {
    record Cursor(UUID id, int tick) {}
    private static Cursor pending;
    private static long deadline;

    private static Class<?> api() throws ClassNotFoundException {
        return Class.forName("com.moulberry.flashback.Flashback");
    }

    private static Object server() throws ReflectiveOperationException {
        return api().getMethod("getReplayServer").invoke(null);
    }

    private static UUID id(Object server) throws ReflectiveOperationException {
        Object meta = server.getClass().getMethod("getMetadata").invoke(server);
        return (UUID) meta.getClass().getField("replayIdentifier").get(meta);
    }

    static Cursor current() {
        if (!FabricLoader.getInstance().isModLoaded("flashback")) return null;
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
}
