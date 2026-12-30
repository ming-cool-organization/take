package dev.take;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;

/** Flashback 0.39 draws its timeline in ImGui, outside Minecraft's GUI atlas. */
public final class MarkerIcons {
    private static final Map<String, int[]> GLYPHS = Map.ofEntries(
            Map.entry("death", new int[]{62,127,127,73,119,62,42}),
            Map.entry("kill", new int[]{3,7,14,92,56,60,98}),
            Map.entry("combat", new int[]{65,99,54,28,119,34,65}),
            Map.entry("dimension", new int[]{62,34,42,42,42,34,62}),
            Map.entry("join", new int[]{4,6,127,127,127,6,4}),
            Map.entry("leave", new int[]{16,48,127,127,127,48,16}),
            Map.entry("travel", new int[]{72,36,18,9,18,36,72}),
            Map.entry("region", new int[]{28,62,54,62,28,8,8}),
            Map.entry("rare", new int[]{8,8,127,62,28,54,34}),
            Map.entry("advancement", new int[]{28,62,127,62,28,8,62}),
            Map.entry("low_hp", new int[]{54,127,127,62,28,8,0}),
            Map.entry("totem", new int[]{28,62,127,28,62,28,28}),
            Map.entry("chat", new int[]{62,65,65,65,62,32,64}),
            Map.entry("loud", new int[]{16,52,114,114,114,52,16}),
            Map.entry("manual", new int[]{126,127,126,64,64,64,64}));
    private static volatile MethodHandle name, description, rect;
    private static volatile boolean unavailable;

    public static boolean draw(Object meta, Object marker, Object list, float x, float y, float radius, int color) {
        if (unavailable || meta == null || marker == null || list == null) return false;
        try {
            MethodHandle rectHandle = rect;
            if (rectHandle == null) {
                var lookup = MethodHandles.publicLookup();
                name = lookup.unreflectGetter(meta.getClass().getField("name"))
                        .asType(MethodType.methodType(String.class, Object.class));
                description = lookup.unreflect(marker.getClass().getMethod("description"))
                        .asType(MethodType.methodType(String.class, Object.class));
                rectHandle = lookup.unreflect(list.getClass().getMethod("addRectFilled",
                                float.class, float.class, float.class, float.class, int.class))
                        .asType(MethodType.methodType(void.class, Object.class,
                                float.class, float.class, float.class, float.class, int.class));
                rect = rectHandle;
            }
            String title = (String) name.invokeExact(meta);
            if (title == null || !title.startsWith("Take ")) return false;
            String label = (String) description.invokeExact(marker);
            if (label == null) return false;
            int[] glyph = glyph(label);
            if (glyph == null) return false;
            float unit = Math.max(1, Math.round(radius / 4));
            float left = Math.round(x - 3.5f * unit);
            float top = Math.round(y - 3.5f * unit);
            rectHandle.invokeExact(list, left - 1, top - 1, left + 7 * unit + 1, top + 7 * unit + 1, 0xee181818);
            for (int row = 0; row < 7; row++) {
                int bits = glyph[row];
                for (int column = 0; column < 7;) {
                    int start = column;
                    while (column < 7 && (bits & (64 >> column)) != 0) column++;
                    if (start == column) {
                        column++;
                        continue;
                    }
                    rectHandle.invokeExact(list, left + start * unit, top + row * unit,
                            left + column * unit, top + (row + 1) * unit, color);
                }
            }
            return true;
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            unavailable = true;
            Take.LOG.warn("Flashback marker icons unavailable", failure);
            return false;
        }
    }

    static int[] glyph(String label) {
        if (label == null || label.isEmpty()) return null;
        if (!label.startsWith("manual ") && label.contains(" · death ")) return GLYPHS.get("death");
        int space = label.indexOf(' ');
        return GLYPHS.get(space < 0 ? label : label.substring(0, space));
    }
}
