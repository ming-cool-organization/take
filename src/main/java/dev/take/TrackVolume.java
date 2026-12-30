package dev.take;

import java.lang.invoke.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.nio.*;
import java.util.*;
import javax.sound.sampled.AudioFormat;

/** Optional Flashback integration. Bounded LRU mix cache per track with Mute/Solo, never mutate shared PCM. */
public final class TrackVolume {
    public interface Control {
        int take$volume();
        void take$volume(int value);
        default boolean take$muted() { return false; }
        default void take$muted(boolean value) {}
    }

    private record MixKey(Object buffer, int percent) {
        @Override public boolean equals(Object o) {
            return o instanceof MixKey other && other.buffer == buffer && other.percent == percent;
        }
        @Override public int hashCode() { return 31 * System.identityHashCode(buffer) + percent; }
    }

    private final Map<MixKey, Object> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<MixKey, Object> eldest) {
            return size() > 12;
        }
    };
    private static volatile WeakReference<Control> soloTrack = new WeakReference<>(null);
    private static volatile boolean uiFailed;
    private static Control dragging;
    private static float draft;
    private boolean failed;

    public static int percent(Integer value) { return value == null ? 100 : Math.clamp(value, 0, 200); }

    public static boolean isSolo(Control track) {
        return track != null && soloTrack.get() == track;
    }

    public static void toggleSolo(Control track) {
        soloTrack = isSolo(track) ? new WeakReference<>(null) : new WeakReference<>(track);
    }

    public static void clearSolo() { soloTrack = new WeakReference<>(null); }

    public static int effectiveVolume(Control track) {
        if (track == null) return 100;
        if (track.take$muted()) return 0;
        Control solo = soloTrack.get();
        if (solo != null && solo != track) return 0;
        return track.take$volume();
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static class Audio {
        static final Class<?> CHANGE, BUFFER;
        static final Field CLIP, TICK, SECONDS, PCM, FORMAT, WAVE;
        static final Constructor<?> NEW_CLIP, NEW_CHANGE;
        static {
            try {
                CHANGE = Class.forName("com.moulberry.flashback.keyframe.change.KeyframeChangePlayAudio");
                BUFFER = Class.forName("com.moulberry.flashback.sound.FlashbackAudioBuffer");
                CLIP = field(CHANGE, "audioBuffer");
                TICK = field(CHANGE, "startTick");
                SECONDS = field(CHANGE, "seconds");
                PCM = field(BUFFER, "rawAudioData");
                FORMAT = field(BUFFER, "format");
                WAVE = field(BUFFER, "waveform");
                NEW_CLIP = BUFFER.getConstructor(int.class, byte[].class, ByteBuffer.class, AudioFormat.class);
                NEW_CHANGE = CHANGE.getConstructor(BUFFER, int.class, float.class);
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    public synchronized Object adjust(Object change, int percent) {
        if (failed || percent == 100) return change;
        try {
            if (!Audio.CHANGE.isInstance(change)) return change;
            Object buffer = Audio.CLIP.get(change);
            if (buffer == null) return change;
            MixKey key = new MixKey(buffer, percent);
            Object mixed = cache.get(key);
            if (mixed == null) {
                AudioFormat format = (AudioFormat) Audio.FORMAT.get(buffer);
                if (format == null || (format.getSampleSizeInBits() != 16 && format.getSampleSizeInBits() != 8))
                    return change;
                ByteBuffer data = scale((ByteBuffer) Audio.PCM.get(buffer), format, percent);
                mixed = Audio.NEW_CLIP.newInstance((int) format.getSampleRate(), Audio.WAVE.get(buffer), data, format);
                if (VoiceSources.marked(buffer)) VoiceSources.mark(mixed);
                cache.put(key, mixed);
            }
            return Audio.NEW_CHANGE.newInstance(mixed, Audio.TICK.getInt(change), Audio.SECONDS.getFloat(change));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            failed = true;
            Take.LOG.warn("Cannot adjust Flashback track volume", e);
            return change;
        }
    }

    static ByteBuffer scale(ByteBuffer source, AudioFormat format, int percent) {
        var order = format.isBigEndian() ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
        var in = source.duplicate().order(order);
        in.rewind();
        var out = ByteBuffer.allocateDirect(in.remaining()).order(order);
        float gain = percent(percent) / 100f;
        if (format.getSampleSizeInBits() == 16) {
            while (in.remaining() >= 2)
                out.putShort((short) Math.clamp(Math.round(in.getShort() * gain), -32768, 32767));
            if (in.hasRemaining()) out.put(in.get());
        } else if (format.getSampleSizeInBits() == 8) {
            // OpenAL 8-bit buffers use unsigned samples with midpoint 128.
            while (in.hasRemaining())
                out.put((byte) Math.clamp(128 + Math.round(((in.get() & 255) - 128) * gain), 0, 255));
        } else throw new IllegalArgumentException("Unsupported PCM format: " + format.getSampleSizeInBits() + "-bit");
        return out.flip();
    }

    private static class Ui {
        static final MethodHandle TYPE, X, SET_X, HEIGHT, SAME, BUTTON, HOVER, TIP, OPEN, BEGIN, END, WIDTH, SLIDER, ACTIVE, CURRENT, DIRTY;
        static final Object AUDIO_TYPE;
        static {
            try {
                var lookup = MethodHandles.publicLookup();
                Class<?> gui = Class.forName("imgui.moulberry90.ImGui");
                Class<?> trackCls = Class.forName("com.moulberry.flashback.state.KeyframeTrack");
                AUDIO_TYPE = Class.forName("com.moulberry.flashback.keyframe.types.AudioKeyframeType").getField("INSTANCE").get(null);
                TYPE = lookup.unreflectGetter(trackCls.getField("keyframeType"))
                        .asType(MethodType.methodType(Object.class, Object.class));
                X = lookup.unreflect(gui.getMethod("getCursorPosX"));
                SET_X = lookup.unreflect(gui.getMethod("setCursorPosX", float.class));
                HEIGHT = lookup.unreflect(gui.getMethod("getTextLineHeight"));
                SAME = lookup.unreflect(gui.getMethod("sameLine"));
                BUTTON = lookup.unreflect(gui.getMethod("smallButton", String.class));
                HOVER = lookup.unreflect(gui.getMethod("isItemHovered"));
                TIP = lookup.unreflect(gui.getMethod("setTooltip", String.class));
                OPEN = lookup.unreflect(gui.getMethod("openPopup", String.class));
                BEGIN = lookup.unreflect(gui.getMethod("beginPopup", String.class));
                END = lookup.unreflect(gui.getMethod("endPopup"));
                WIDTH = lookup.unreflect(gui.getMethod("setNextItemWidth", float.class));
                SLIDER = lookup.unreflect(gui.getMethod("sliderFloat", String.class, float[].class, float.class, float.class, String.class));
                ACTIVE = lookup.unreflect(gui.getMethod("isItemActive"));
                CURRENT = lookup.unreflect(Class.forName("com.moulberry.flashback.state.EditorStateManager").getMethod("getCurrent"))
                        .asType(MethodType.methodType(Object.class));
                DIRTY = lookup.unreflect(Class.forName("com.moulberry.flashback.state.EditorState").getMethod("markDirty"))
                        .asType(MethodType.methodType(void.class, Object.class));
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    private static void markDirty() throws Throwable {
        Object state = Ui.CURRENT.invokeExact();
        if (state != null) Ui.DIRTY.invokeExact(state);
    }

    public static void button(Control track) {
        if (uiFailed || track == null) return;
        try {
            if (Ui.TYPE.invokeExact((Object) track) != Ui.AUDIO_TYPE) return;
            float x = (float) Ui.X.invokeExact();
            float unit = (float) Ui.HEIGHT.invokeExact();
            Ui.SET_X.invokeExact(x - unit * 5.2f);
            boolean muted = track.take$muted();
            if ((boolean) Ui.BUTTON.invokeExact((muted ? "[M]" : "M") + "##takeMute")) {
                track.take$muted(!muted);
                markDirty();
            }
            if ((boolean) Ui.HOVER.invokeExact()) Ui.TIP.invokeExact(
                    net.minecraft.text.Text.translatable(muted ? "take.track.unmute" : "take.track.mute").getString());
            Ui.SAME.invokeExact();
            boolean solo = isSolo(track);
            if ((boolean) Ui.BUTTON.invokeExact((solo ? "[S]" : "S") + "##takeSolo")) {
                toggleSolo(track);
            }
            if ((boolean) Ui.HOVER.invokeExact()) Ui.TIP.invokeExact(
                    net.minecraft.text.Text.translatable(solo ? "take.track.unsolo" : "take.track.solo").getString());
            Ui.SAME.invokeExact();
            boolean open = (boolean) Ui.BUTTON.invokeExact("Vol##take");
            if ((boolean) Ui.HOVER.invokeExact()) Ui.TIP.invokeExact(
                    net.minecraft.text.Text.translatable("take.track.volume", track.take$volume()).getString());
            Ui.SAME.invokeExact();
            Ui.SET_X.invokeExact(x);
            if (open) {
                dragging = null;
                Ui.OPEN.invokeExact("##takeVolume");
            }
            if (!(boolean) Ui.BEGIN.invokeExact("##takeVolume")) {
                if (dragging == track) dragging = null;
                return;
            }
            try {
                float[] value = {dragging == track ? draft : track.take$volume()};
                Ui.WIDTH.invokeExact(unit * 12);
                Ui.SLIDER.invokeExact("Volume", value, 0f, 200f, "%.0f%%");
                // Commit on release: a drag should not allocate one full PCM buffer per frame.
                boolean active = (boolean) Ui.ACTIVE.invokeExact();
                if (active) {
                    dragging = track;
                    draft = value[0];
                } else dragging = null;
                if ((boolean) Ui.BUTTON.invokeExact("-5%")) value[0] -= 5;
                Ui.SAME.invokeExact();
                if ((boolean) Ui.BUTTON.invokeExact("100%")) value[0] = 100;
                Ui.SAME.invokeExact();
                if ((boolean) Ui.BUTTON.invokeExact("+5%")) value[0] += 5;
                int next = percent(Math.round(value[0]));
                if (!active && next != track.take$volume()) {
                    track.take$volume(next);
                    markDirty();
                }
            } finally { Ui.END.invokeExact(); }
        } catch (Throwable e) {
            if (e instanceof Error err && !(err instanceof LinkageError)) throw err;
            uiFailed = true;
            Take.LOG.warn("Cannot show Flashback track volume", e);
        }
    }
}
