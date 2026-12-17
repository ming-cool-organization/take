package dev.take;

import java.nio.file.*;
import java.util.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/** Optional client integration. All editor mutations run on the render thread. */
public final class FlashbackAudio {
    private static Thread worker;
    private static Object active;
    private static volatile boolean imported;
    static String status = "";

    public static boolean replacesVoice() { return imported; }

    private static final Path VOICES = Take.EXPORTS.getParent().resolve("take-voices").toAbsolutePath().normalize();

    public static boolean isVoice(Path path) {
        return path.toAbsolutePath().normalize().startsWith(VOICES);
    }

    public static Object voiceBuffer(Path path) {
        if (!isVoice(path)) return null;
        try {
            var pcm = VoiceTracks.stereo(path);
            if (pcm == null) return null;
            return Class.forName("com.moulberry.flashback.sound.FFmpegAudioReader$RawAudioData")
                    .getConstructor(java.nio.ByteBuffer.class, javax.sound.sampled.AudioFormat.class)
                    .newInstance(pcm, new javax.sound.sampled.AudioFormat(48000, 16, 2, true, false));
        } catch (java.io.IOException | ReflectiveOperationException | LinkageError ex) {
            Take.LOG.warn("Falling back to Flashback audio reader for {}", path, ex);
            return null;
        }
    }

    static void reset() {
        if (active == null) return;
        if (worker != null) worker.interrupt();
        worker = null;
        active = null;
        imported = false;
        status = "";
    }

    static void load(MinecraftClient client, Object replay, UUID id) {
        if (active == replay) return;
        reset();
        active = replay;
        status = "Preparando faixas de voz...";
        worker = Thread.startVirtualThread(() -> {
            try {
                var field = replay.getClass().getDeclaredField("playbackFileSystem");
                field.setAccessible(true);
                var fs = (FileSystem) field.get(replay);
                Path source = Path.of(fs.toString());
                var clips = VoiceTracks.read(source, id, VOICES);
                client.execute(() -> {
                    if (active != replay || client.world == null) return;
                    worker = null;
                    try {
                        if (FlashbackBridge.server() != replay) return;
                        if (clips.isEmpty()) {
                            status = "Este replay não contém voz gravada.";
                        } else {
                            int count = install(client, clips);
                            imported = true;
                            status = "Faixas de voz: " + count + " • Ative a gravação de áudio para exportar.";
                        }
                        if (client.player != null) client.player.sendMessage(Text.literal("Take • " + status), true);
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                        failed(ex);
                    }
                });
            } catch (Exception ex) {
                client.execute(() -> { if (active == replay) failed(ex); });
            }
        });
    }

    private static void failed(Throwable ex) {
        status = "Falha ao importar as vozes. Consulte o log.";
        Take.LOG.warn("Cannot import Flashback audio", ex);
    }

    @SuppressWarnings("unchecked")
    private static int install(MinecraftClient client, List<VoiceTracks.Clip> clips)
            throws ReflectiveOperationException {
        var state = Class.forName("com.moulberry.flashback.state.EditorStateManager").getMethod("getCurrent").invoke(null);
        var trackClass = Class.forName("com.moulberry.flashback.state.KeyframeTrack");
        var type = Class.forName("com.moulberry.flashback.keyframe.types.AudioKeyframeType").getField("INSTANCE").get(null);
        var trackConstructor = trackClass.getConstructor(Class.forName("com.moulberry.flashback.keyframe.KeyframeType"));
        var frameClass = Class.forName("com.moulberry.flashback.keyframe.impl.AudioKeyframe");
        var frameConstructor = frameClass.getConstructor(Path.class);
        var frames = trackClass.getField("keyframesByTick");
        var name = trackClass.getField("customName");
        var additions = new LinkedHashMap<UUID,Object>();
        var muted = (Set<UUID>) state.getClass().getField("muteVoice").get(state);
        for (var clip : clips) {
            var track = additions.get(clip.speaker());
            if (track == null) {
                track = trackConstructor.newInstance(type);
                var entry = client.getNetworkHandler().getPlayerListEntry(clip.speaker());
                String speaker = entry == null ? clip.speaker().toString().substring(28) : entry.getProfile().getName();
                name.set(track, "Voz - " + speaker);
                trackClass.getField("enabled").setBoolean(track, !muted.contains(clip.speaker()));
                additions.put(clip.speaker(), track);
            }
            ((Map<Integer,Object>)frames.get(track)).put(clip.tick(), frameConstructor.newInstance(clip.path()));
        }

        var release = state.getClass().getMethod("release", long.class);
        long stamp = (long)state.getClass().getMethod("acquireWrite").invoke(state);
        try {
            var scene = state.getClass().getMethod("getCurrentScene", long.class).invoke(state, stamp);
            var tracks = (List<Object>)scene.getClass().getField("keyframeTracks").get(scene);
            var path = frameClass.getField("path");
            Path directory = clips.getFirst().path().getParent();
            for (var track : tracks) {
                for (var frame : ((Map<?,?>)frames.get(track)).values()) {
                    if (frameClass.isInstance(frame) && path.get(frame) instanceof Path existing
                            && directory.equals(existing.toAbsolutePath().getParent())) {
                        // Respect edits, including deleted or moved clips, on reopening.
                        return additions.size();
                    }
                }
            }
            tracks.addAll(additions.values());
            state.getClass().getMethod("markDirty").invoke(state);
            return additions.size();
        } finally {
            release.invoke(state, stamp);
        }
    }
}
