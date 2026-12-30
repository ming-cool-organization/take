package dev.take;

import java.lang.invoke.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.Perspective;
import net.minecraft.entity.Entity;
import net.minecraft.text.Text;

/** Keep the selected camera with its export, including jobs queued for later. */
public final class FlashbackExport {
    private static final List<WeakReference<Object>> firstPersonJobs = new ArrayList<>();
    private static volatile boolean selected;
    private static volatile MethodHandle checkbox, text;
    private static volatile boolean unavailable;
    private static volatile Integer subjectId;

    static void resetSelection() { selected = false; }

    public static void options() {
        if (unavailable) return;
        try {
            if (checkbox == null) {
                var lookup = MethodHandles.publicLookup();
                var gui = Class.forName("imgui.moulberry90.ImGui");
                checkbox = lookup.unreflect(gui.getMethod("checkbox", String.class, boolean.class));
                text = lookup.unreflect(gui.getMethod("textUnformatted", String.class));
            }
            String label = Text.translatable("take.export.first_person").getString();
            if ((boolean) checkbox.invokeExact(label, selected)) selected = !selected;
            String audioStatus = FlashbackAudio.status;
            if (!audioStatus.isEmpty()) text.invokeExact(audioStatus);
        } catch (Throwable ex) {
            if (ex instanceof Error err && !(err instanceof LinkageError)) throw err;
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
        Integer target = null;
        try {
            Object settings = job.getClass().getMethod("getSettings").invoke(job);
            boolean enabled;
            synchronized (firstPersonJobs) {
                enabled = firstPersonJobs.removeIf(ref -> ref.get() == settings);
            }
            if (enabled) {
                Object replay = FlashbackBridge.server();
                if (replay != null) target = FlashbackBridge.localPlayerId(replay);
            }
        } catch (ReflectiveOperationException | RuntimeException ex) {
            Take.LOG.warn("Cannot select first person camera", ex);
        }
        if (target == null) {
            export.run();
            return;
        }
        var client = MinecraftClient.getInstance();
        var previous = client.getCameraEntity();
        var perspective = client.options.getPerspective();
        subjectId = target;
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
        var client = MinecraftClient.getInstance();
        if (Take.hasActiveRecordings() && client.player != null && client.getServer() != null && !client.isPaused())
            Take.sampleView(client.player.getUuid(), client.player.getLerpedPos(partialTick),
                    client.player.getYaw(), client.player.getPitch());
        Integer id = subjectId;
        if (id == null || client.world == null) return;
        Entity subject = client.world.getEntityById(id);
        if (subject == null) {
            // Re-query local player ID across respawns or dimension transitions during long exports.
            try {
                Object replay = FlashbackBridge.server();
                if (replay != null) {
                    int refreshed = FlashbackBridge.localPlayerId(replay);
                    if (refreshed != id) {
                        subjectId = refreshed;
                        subject = client.world.getEntityById(refreshed);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        if (subject instanceof net.minecraft.entity.player.PlayerEntity && client.getCameraEntity() != subject)
            client.setCameraEntity(subject);
    }
}
