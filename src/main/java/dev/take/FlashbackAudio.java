package dev.take;

import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.sound.sampled.AudioFormat;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/** Optional client integration. All editor mutations run on the render thread. */
public final class FlashbackAudio {
    private static final AudioFormat STEREO_48K = new AudioFormat(48000, 16, 2, true, false);
    private static final Path VOICES = Take.EXPORTS.getParent().resolve("take-voices").toAbsolutePath().normalize();
    private static final Map<UUID, Object> unnamedTracks = new ConcurrentHashMap<>();
    private static Thread worker;
    private static Object active;
    private static volatile boolean imported;
    static volatile String status = "";

    private static class Api {
        static final Constructor<?> RAW_AUDIO;
        static final Method GET_CURRENT, ACQUIRE_WRITE, RELEASE, GET_SCENE, MARK_DIRTY;
        static final Constructor<?> NEW_TRACK, NEW_FRAME;
        static final Object AUDIO_TYPE;
        static final Class<?> FRAME_CLASS;
        static final Field FRAMES, NAME, ENABLED, MUTE_VOICE, TRACKS, PATH;
        static {
            try {
                RAW_AUDIO = Class.forName("com.moulberry.flashback.sound.FFmpegAudioReader$RawAudioData")
                        .getConstructor(ByteBuffer.class, AudioFormat.class);
                Class<?> mgr = Class.forName("com.moulberry.flashback.state.EditorStateManager");
                Class<?> state = Class.forName("com.moulberry.flashback.state.EditorState");
                Class<?> track = Class.forName("com.moulberry.flashback.state.KeyframeTrack");
                Class<?> scene = Class.forName("com.moulberry.flashback.state.Scene");
                FRAME_CLASS = Class.forName("com.moulberry.flashback.keyframe.impl.AudioKeyframe");
                AUDIO_TYPE = Class.forName("com.moulberry.flashback.keyframe.types.AudioKeyframeType")
                        .getField("INSTANCE").get(null);
                GET_CURRENT = mgr.getMethod("getCurrent");
                ACQUIRE_WRITE = state.getMethod("acquireWrite");
                RELEASE = state.getMethod("release", long.class);
                GET_SCENE = state.getMethod("getCurrentScene", long.class);
                MARK_DIRTY = state.getMethod("markDirty");
                NEW_TRACK = track.getConstructor(Class.forName("com.moulberry.flashback.keyframe.KeyframeType"));
                NEW_FRAME = FRAME_CLASS.getConstructor(Path.class);
                FRAMES = track.getField("keyframesByTick");
                NAME = track.getField("customName");
                ENABLED = track.getField("enabled");
                MUTE_VOICE = state.getField("muteVoice");
                TRACKS = scene.getField("keyframeTracks");
                PATH = FRAME_CLASS.getField("path");
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    public static boolean replacesVoice() { return imported; }

    public static boolean isVoice(Path path) {
        return path != null && path.toAbsolutePath().normalize().startsWith(VOICES);
    }

    public static Object voiceBuffer(Path path) {
        if (!isVoice(path)) return null;
        try {
            var pcm = VoiceTracks.stereo(path);
            if (pcm == null) return null;
            return Api.RAW_AUDIO.newInstance(pcm, STEREO_48K);
        } catch (java.io.IOException | ReflectiveOperationException | LinkageError ex) {
            Take.LOG.warn("Falling back to Flashback audio reader for {}", path, ex);
            return null;
        }
    }

    static void reset() {
        if (active == null && !imported && unnamedTracks.isEmpty()) return;
        if (worker != null) worker.interrupt();
        worker = null;
        active = null;
        imported = false;
        status = "";
        unnamedTracks.clear();
        TrackVolume.clearSolo();
    }

    static void refreshSpeakerNames(MinecraftClient client) {
        if (unnamedTracks.isEmpty() || client == null) return;
        var net = client.getNetworkHandler();
        if (net == null) return;
        for (var it = unnamedTracks.entrySet().iterator(); it.hasNext();) {
            var e = it.next();
            var entry = net.getPlayerListEntry(e.getKey());
            if (entry != null) {
                try {
                    Api.NAME.set(e.getValue(), "Voz - " + entry.getProfile().getName());
                    it.remove();
                } catch (ReflectiveOperationException | LinkageError ignored) { it.remove(); }
            }
        }
    }

    static void load(MinecraftClient client, Object replay, UUID id) {
        if (replay == null || active == replay) return;
        reset();
        active = replay;
        status = Text.translatable("take.audio.preparing").getString();
        worker = Thread.startVirtualThread(() -> {
            try {
                var field = replay.getClass().getDeclaredField("playbackFileSystem");
                field.setAccessible(true);
                var fs = (FileSystem) field.get(replay);
                if (fs == null) return;
                Path source = Path.of(fs.toString());
                if (!Files.isRegularFile(source)) return;
                var clips = VoiceTracks.read(source, id, VOICES);
                Path keepDir = clips.isEmpty() ? null : clips.getFirst().path().getParent();
                VoiceTracks.pruneCache(VOICES, keepDir, 512L << 20, 30L * 86400_000L);
                client.execute(() -> {
                    if (active != replay || client.world == null) return;
                    worker = null;
                    try {
                        if (FlashbackBridge.server() != replay) return;
                        if (clips.isEmpty()) {
                            status = Text.translatable("take.audio.none").getString();
                        } else {
                            int count = install(client, clips);
                            imported = true;
                            status = Text.translatable("take.audio.ready", count).getString();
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
        status = Text.translatable("take.audio.failed").getString();
        Take.LOG.warn("Cannot import Flashback audio", ex);
    }

    @SuppressWarnings("unchecked")
    private static int install(MinecraftClient client, List<VoiceTracks.Clip> clips)
            throws ReflectiveOperationException {
        var state = Api.GET_CURRENT.invoke(null);
        if (state == null) return 0;
        var net = client.getNetworkHandler();
        var additions = new LinkedHashMap<UUID, Object>();
        var muted = (Set<UUID>) Api.MUTE_VOICE.get(state);
        for (var clip : clips) {
            var track = additions.get(clip.speaker());
            if (track == null) {
                track = Api.NEW_TRACK.newInstance(Api.AUDIO_TYPE);
                var entry = net == null ? null : net.getPlayerListEntry(clip.speaker());
                String speaker = entry == null ? clip.speaker().toString().substring(28) : entry.getProfile().getName();
                Api.NAME.set(track, "Voz - " + speaker);
                Api.ENABLED.setBoolean(track, muted == null || !muted.contains(clip.speaker()));
                if (entry == null) unnamedTracks.put(clip.speaker(), track);
                additions.put(clip.speaker(), track);
            }
            ((Map<Integer, Object>) Api.FRAMES.get(track)).put(clip.tick(), Api.NEW_FRAME.newInstance(clip.path()));
        }

        long stamp = (long) Api.ACQUIRE_WRITE.invoke(state);
        try {
            var scene = Api.GET_SCENE.invoke(state, stamp);
            var tracks = (List<Object>) Api.TRACKS.get(scene);
            Path directory = clips.getFirst().path().toAbsolutePath().normalize().getParent();
            for (var track : tracks) {
                for (var frame : ((Map<?, ?>) Api.FRAMES.get(track)).values()) {
                    if (Api.FRAME_CLASS.isInstance(frame) && Api.PATH.get(frame) instanceof Path existing
                            && directory.equals(existing.toAbsolutePath().normalize().getParent())) {
                        // Respect edits, including deleted or moved clips, on reopening.
                        return additions.size();
                    }
                }
            }
            tracks.addAll(additions.values());
            Api.MARK_DIRTY.invoke(state);
            return additions.size();
        } finally {
            Api.RELEASE.invoke(state, stamp);
        }
    }
}
