package dev.take;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.Perspective;
import net.minecraft.entity.Entity;

/** Keep the selected camera with its export, including jobs queued for later. */
public final class FlashbackExport {
    private static final List<WeakReference<Object>> firstPersonJobs = new ArrayList<>();
    private static boolean selected;
    private static Method checkbox, text;
    private static boolean unavailable;
    private static Integer subjectId;

    public static void options() {
        if (unavailable) return;
        try {
            if (checkbox == null) {
                var gui = Class.forName("imgui.moulberry90.ImGui");
                checkbox = gui.getMethod("checkbox", String.class, boolean.class);
                text = gui.getMethod("textUnformatted", String.class);
            }
            if ((boolean) checkbox.invoke(null, "Primeira pessoa do jogador gravado", selected)) selected = !selected;
            if (!FlashbackAudio.status.isEmpty()) text.invoke(null, FlashbackAudio.status);
        } catch (ReflectiveOperationException | LinkageError ex) {
            unavailable = true;
            Take.LOG.warn("Flashback export options unavailable", ex);
        }
    }

    public static CompletableFuture<?> remember(CompletableFuture<?> future) {
        if (!selected || future == null) return future;
        return future.thenApply(settings -> {
            if (settings != null) synchronized (firstPersonJobs) {
                firstPersonJobs.removeIf(ref -> ref.get() == null);
                firstPersonJobs.add(new WeakReference<>(settings));
            }
            return settings;
        });
    }

    public static void run(Object job, Runnable export) {
        try {
            Object settings = job.getClass().getMethod("getSettings").invoke(job);
            boolean enabled;
            synchronized (firstPersonJobs) {
                enabled = firstPersonJobs.removeIf(ref -> ref.get() == settings);
            }
            if (enabled) {
                Object replay = FlashbackBridge.server();
                subjectId = (int) replay.getClass().getMethod("getLocalPlayerId").invoke(replay);
            }
        } catch (ReflectiveOperationException | RuntimeException ex) {
            Take.LOG.warn("Cannot select first person camera", ex);
        }
        if (subjectId == null) {
            export.run();
            return;
        }
        var client = MinecraftClient.getInstance();
        var previous = client.getCameraEntity();
        var perspective = client.options.getPerspective();
        try {
            client.options.setPerspective(Perspective.FIRST_PERSON);
            export.run();
        } finally {
            subjectId = null;
            client.options.setPerspective(perspective);
            if (client.world != null) client.setCameraEntity(previous != null && !previous.isRemoved()
                    && previous.getWorld() == client.world ? previous : client.player);
        }
    }

    public static void beforeRender(float partialTick) {
        var game = MinecraftClient.getInstance();
        if (game.player != null && game.getServer() != null && !game.isPaused())
            Take.sampleView(game.player.getUuid(), game.player.getLerpedPos(partialTick),
                    game.player.getYaw(), game.player.getPitch());
        if (subjectId == null) return;
        var client = MinecraftClient.getInstance();
        if (client.world == null) return;
        Entity subject = client.world.getEntityById(subjectId);
        if (subject instanceof net.minecraft.entity.player.PlayerEntity && client.getCameraEntity() != subject)
            client.setCameraEntity(subject);
    }
}
