package dev.take;

import java.nio.file.*;
import java.io.*;
import java.util.*;

/** Server ticks are the common clock. Never use wall time for perspective switching. */
final class Timeline {
    static final String INDEX = "take.properties";
    private static final java.util.regex.Pattern CNTRL = java.util.regex.Pattern.compile("[\\p{Cntrl}]");
    final UUID id = UUID.randomUUID();
    final String name;
    final long created = System.currentTimeMillis();
    final int origin;
    private final NavigableMap<Integer, String> marks = new TreeMap<>();
    private final Set<String> dimensions = new TreeSet<>();
    private final Set<String> regions = new TreeSet<>();
    private int firstCombat = -1000, lastCombat = -1000, lastMark = -1000;
    private boolean inside;
    private String world;
    private double x, z;
    int skipped, ticks;
    boolean shortened;
    volatile int until = -1;

    Timeline(String name, int origin) { this.name = name; this.origin = origin; }

    record Event(String kind, String label, String dimension, double x, double z) {}

    void event(Event e, Policy p) {
        if (e.kind.equals("sample")) {
            String dim = e.dimension == null ? "" : e.dimension;
            boolean same = dim.equals(world);
            if (world != null && !same) mark("dimension", dim, p);
            if (same && p.distance() > 0 && Math.hypot(e.x-x, e.z-z) >= p.distance())
                mark("travel", "Deslocamento", p);
            boolean near = p.radius() > 0 && p.dimension().equals(dim)
                    && Math.hypot(e.x-p.x(), e.z-p.z()) <= p.radius();
            if (near && !inside) mark("region", dim, p);
            inside = near;
            x = e.x;
            z = e.z;
            world = dim;
            dimensions.add(world);
            if (regions.size() < 4096) regions.add(((int)Math.floor(x) >> 9) + "/" + ((int)Math.floor(z) >> 9));
            return;
        }
        if (e.kind.equals("combat")) {
            if (ticks - lastCombat > 60) firstCombat = ticks;
            lastCombat = ticks;
            if (ticks - firstCombat < p.combatSeconds() * 20 || ticks - lastMark < 20) return;
            lastMark = ticks;
        }
        mark(e.kind, e.label, p);
    }

    private void mark(String kind, String label, Policy p) {
        String safe = label == null ? "" : CNTRL.matcher(label).replaceAll(" ");
        String value = kind + " " + safe;
        if (value.length() > 120) value = value.substring(0, 120);
        marks.merge(ticks, value, (a,b) -> a.length() > 320 ? a : a + " · " + b);
        if (kind.equals("manual") || p.triggers().contains(kind))
            until = Math.max(until, ticks + Math.max(1, 20 * p.after()));
    }

    void trim(int tick) {
        skipped = tick;
        marks.headMap(tick, false).clear();
    }

    void save(Path session, UUID player, String zip, boolean partial) throws IOException {
        var p = new Properties();
        p.setProperty("id", id.toString());
        p.setProperty("player", player.toString());
        p.setProperty("name", name);
        p.setProperty("zip", zip);
        p.setProperty("created", Long.toString(created));
        p.setProperty("start", Integer.toString(origin + skipped));
        p.setProperty("ticks", Integer.toString(ticks - skipped));
        p.setProperty("dimensions", String.join(",", dimensions));
        p.setProperty("regions", String.join(",", regions));
        p.setProperty("partial", Boolean.toString(partial));
        for (var e : marks.entrySet()) {
            int tick = Math.min(e.getKey(), ticks - 1) - skipped;
            if (tick >= 0) p.merge("mark." + tick, e.getValue(),
                    (a, b) -> a.toString().length() > 320 ? a : a + " · " + b);
        }
        Path tmp = Files.createTempFile(session, "index-", ".tmp");
        try {
            try (var out = Files.newOutputStream(tmp)) { p.store(out, "Take"); }
            Policy.moveReplace(tmp, session.resolve(INDEX));
        } finally { Files.deleteIfExists(tmp); }
    }

    static Properties load(Path dir) throws IOException {
        var p = new Properties();
        Path path = dir.resolve(INDEX);
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            try (var in = Files.newInputStream(path)) { p.load(in); }
        }
        return p;
    }

    static String markers(Properties p, int total) {
        return markers(p, 0, total);
    }

    static String markers(Properties p, int offset, int total) {
        var json = new StringJoiner(",", "{", "}");
        for (String key : p.stringPropertyNames()) {
            if (!key.startsWith("mark.")) continue;
            int tick;
            try { tick = Integer.parseInt(key.substring(5)) - offset; }
            catch (NumberFormatException ignored) { continue; }
            if (tick < 0 || tick >= total) continue;
            String label = CNTRL.matcher(p.getProperty(key, "")).replaceAll(" ")
                    .replace("\\", "\\\\").replace("\"", "\\\"");
            json.add("\"" + tick + "\":{\"colour\":16756736,\"description\":\"" + label + "\"}");
        }
        return json.toString();
    }
}
