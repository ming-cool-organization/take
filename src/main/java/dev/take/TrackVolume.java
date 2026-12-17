package dev.take;

import java.lang.reflect.*;
import java.nio.*;
import javax.sound.sampled.AudioFormat;

/** Optional Flashback integration. One cached mix per track, never mutate shared PCM. */
public final class TrackVolume {
    public interface Control {
        int take$volume();
        void take$volume(int value);
    }

    private Object source, mixed;
    private int lastPercent;
    private static boolean uiFailed;
    private static Control dragging;
    private static float draft;
    private boolean failed;

    public static int percent(Integer value) { return value == null ? 100 : Math.clamp(value, 0, 200); }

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
            if (source != buffer || lastPercent != percent) {
                AudioFormat format = (AudioFormat)Audio.FORMAT.get(buffer);
                ByteBuffer data = scale((ByteBuffer)Audio.PCM.get(buffer), format, percent);
                mixed = Audio.NEW_CLIP.newInstance((int)format.getSampleRate(), Audio.WAVE.get(buffer), data, format);
                if (VoiceSources.marked(buffer)) VoiceSources.mark(mixed);
                source = buffer;
                lastPercent = percent;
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
            while (in.hasRemaining()) out.putShort((short)Math.clamp(Math.round(in.getShort() * gain), -32768, 32767));
        } else if (format.getSampleSizeInBits() == 8) {
            // OpenAL 8-bit buffers use unsigned samples with midpoint 128.
            while (in.hasRemaining()) out.put((byte)Math.clamp(128 + Math.round(((in.get() & 255) - 128) * gain), 0, 255));
        } else throw new IllegalArgumentException("Unsupported PCM format");
        return out.flip();
    }

    private static class Ui {
        static final Field TYPE;
        static final Method X, SET_X, HEIGHT, SAME, BUTTON, HOVER, TIP, OPEN, BEGIN, END, WIDTH, SLIDER, ACTIVE, CURRENT, DIRTY;
        static {
            try {
                Class<?> gui = Class.forName("imgui.moulberry90.ImGui");
                TYPE = Class.forName("com.moulberry.flashback.state.KeyframeTrack").getField("keyframeType");
                X = gui.getMethod("getCursorPosX");
                SET_X = gui.getMethod("setCursorPosX", float.class);
                HEIGHT = gui.getMethod("getTextLineHeight");
                SAME = gui.getMethod("sameLine");
                BUTTON = gui.getMethod("smallButton", String.class);
                HOVER = gui.getMethod("isItemHovered");
                TIP = gui.getMethod("setTooltip", String.class);
                OPEN = gui.getMethod("openPopup", String.class);
                BEGIN = gui.getMethod("beginPopup", String.class);
                END = gui.getMethod("endPopup");
                WIDTH = gui.getMethod("setNextItemWidth", float.class);
                SLIDER = gui.getMethod("sliderFloat", String.class, float[].class, float.class, float.class, String.class);
                ACTIVE = gui.getMethod("isItemActive");
                CURRENT = Class.forName("com.moulberry.flashback.state.EditorStateManager").getMethod("getCurrent");
                DIRTY = Class.forName("com.moulberry.flashback.state.EditorState").getMethod("markDirty");
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    public static void button(Control track) {
        if (uiFailed) return;
        try {
            if (!Ui.TYPE.get(track).getClass().getName().equals("com.moulberry.flashback.keyframe.types.AudioKeyframeType")) return;
            float x = (float)Ui.X.invoke(null);
            float unit = (float)Ui.HEIGHT.invoke(null);
            Ui.SET_X.invoke(null, x - unit * 2.5f);
            boolean open = (boolean)Ui.BUTTON.invoke(null, "Vol##take");
            if ((boolean)Ui.HOVER.invoke(null)) Ui.TIP.invoke(null, "Volume: " + track.take$volume() + "%");
            Ui.SAME.invoke(null);
            Ui.SET_X.invoke(null, x);
            if (open) {
                dragging = null;
                Ui.OPEN.invoke(null, "##takeVolume");
            }
            if (!(boolean)Ui.BEGIN.invoke(null, "##takeVolume")) return;
            try {
                float[] value = {dragging == track ? draft : track.take$volume()};
                Ui.WIDTH.invoke(null, unit * 12);
                Ui.SLIDER.invoke(null, "Volume", value, 0f, 200f, "%.0f%%");
                // Commit on release: a drag should not allocate one full PCM buffer per frame.
                boolean active = (boolean)Ui.ACTIVE.invoke(null);
                if (active) {
                    dragging = track;
                    draft = value[0];
                } else dragging = null;
                if ((boolean)Ui.BUTTON.invoke(null, "-5%")) value[0] -= 5;
                Ui.SAME.invoke(null);
                if ((boolean)Ui.BUTTON.invoke(null, "100%")) value[0] = 100;
                Ui.SAME.invoke(null);
                if ((boolean)Ui.BUTTON.invoke(null, "+5%")) value[0] += 5;
                int next = percent(Math.round(value[0]));
                if (!active && next != track.take$volume()) {
                    track.take$volume(next);
                    Ui.DIRTY.invoke(Ui.CURRENT.invoke(null));
                }
            } finally { Ui.END.invoke(null); }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            uiFailed = true;
            Take.LOG.warn("Cannot show Flashback track volume", e);
        }
    }
}
