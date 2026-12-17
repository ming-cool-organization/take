package dev.take;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Follow Take clips through Flashback's buffer cache to their OpenAL source. */
public final class VoiceSources {
    private static final Set<Object> buffers = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Integer> sources = ConcurrentHashMap.newKeySet();

    public static void mark(Object buffer) {
        if (buffer != null) buffers.add(buffer);
    }

    public static boolean marked(Object buffer) { return buffers.contains(buffer); }

    public static boolean bind(int source, Object buffer) {
        if (buffer != null && marked(buffer)) {
            sources.add(source);
            return true;
        }
        sources.remove(source);
        return false;
    }

    public static boolean voice(int source) { return sources.contains(source); }
}
