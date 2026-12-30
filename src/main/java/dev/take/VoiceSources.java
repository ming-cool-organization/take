package dev.take;

import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Follow Take clips through Flashback's buffer cache to their OpenAL source. */
public final class VoiceSources {
    private static final class IdentityKey extends WeakReference<Object> {
        final int hash;
        IdentityKey(Object target) {
            super(target);
            this.hash = System.identityHashCode(target);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof IdentityKey other)) return false;
            Object a = get(), b = other.get();
            return a != null && a == b;
        }
    }

    private static final Set<IdentityKey> buffers = Collections.synchronizedSet(new HashSet<>());
    private static final Set<Integer> sources = ConcurrentHashMap.newKeySet();
    private static volatile boolean anyMarked;

    public static void mark(Object buffer) {
        if (buffer == null) return;
        synchronized (buffers) {
            if (buffers.size() > 256) buffers.removeIf(ref -> ref.get() == null);
            buffers.add(new IdentityKey(buffer));
        }
        anyMarked = true;
    }

    public static boolean marked(Object buffer) {
        if (!anyMarked || buffer == null) return false;
        return buffers.contains(new IdentityKey(buffer));
    }

    public static boolean bind(int source, Object buffer) {
        if (!anyMarked) {
            if (!sources.isEmpty()) sources.remove(source);
            return false;
        }
        if (buffer != null && marked(buffer)) {
            sources.add(source);
            return true;
        }
        sources.remove(source);
        return false;
    }

    public static boolean voice(int source) { return anyMarked && sources.contains(source); }

    public static void clear() { sources.clear(); }
}
