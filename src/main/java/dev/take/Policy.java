package dev.take;

import java.io.*;
import java.nio.file.*;
import java.util.*;

record Policy(boolean integrated, boolean all, Set<UUID> selected, Set<UUID> voice, boolean voiceAll, boolean groups,
              Mode mode, int previous, int after, int maxSeconds, Set<String> triggers,
              int combatSeconds, int distance, int radius, int x, int z, String dimension,
              int days, int gib, int perPlayer, boolean zstd, boolean profile,
              int checkpointSeconds, int maxSessions, int bufferMiB, int zstdLevel, Set<String> chatKeywords) {
    enum Mode { ALWAYS, SMART, OFF }
    static final List<String> EVENTS = List.of("death", "kill", "combat", "dimension", "join", "leave",
            "travel", "region", "rare", "advancement", "low_hp", "totem", "chat", "loud", "manual");
    static final Properties DEFAULTS = new Properties();
    static {
        try {
            DEFAULTS.load(new StringReader("""
                    integrated=true
                    players=
                    voice=
                    voiceAll=true
                    groups=true
                    all=false
                    mode=ALWAYS
                    previous=60
                    after=30
                    maxSeconds=0
                    triggers=death,kill,combat,manual
                    combatSeconds=5
                    distance=80
                    radius=0
                    x=0
                    z=0
                    dimension=minecraft:overworld
                    days=0
                    gib=0
                    perPlayer=0
                    zstd=true
                    profile=false
                    checkpointSeconds=2
                    maxSessions=16
                    bufferMiB=0
                    zstdLevel=1
                    chatKeywords=
                    """));
        } catch (IOException e) { throw new AssertionError(e); }
    }

    static Properties smp(Properties existing) {
        var p = (Properties) existing.clone();
        p.setProperty("all", "true");
        p.setProperty("voiceAll", "true");
        p.setProperty("groups", "true");
        p.setProperty("mode", "ALWAYS");
        p.setProperty("maxSeconds", "0");
        return p;
    }

    boolean allowsAudio(UUID listener, UUID speaker, boolean group) {
        return (!group || groups) && (voiceAll || (voice.contains(listener) && voice.contains(speaker)));
    }

    static Properties read(Path path) throws IOException {
        var p = (Properties) DEFAULTS.clone();
        if (Files.exists(path)) try (var reader = Files.newBufferedReader(path)) {
            var saved = new Properties();
            saved.load(reader);
            // An older nonempty allowlist must not silently expand to everyone.
            if (!saved.getProperty("voice", "").isBlank()) {
                saved.putIfAbsent("voiceAll", "false");
                saved.putIfAbsent("groups", "false");
            }
            p.putAll(saved);
        }
        return p;
    }

    static void moveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void save(Path path, Properties p) throws IOException {
        parse(p);
        Files.createDirectories(path.getParent());
        Path tmp = Files.createTempFile(path.getParent(), "take-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(tmp)) { p.store(writer, "Take"); }
            moveReplace(tmp, path);
        } finally { Files.deleteIfExists(tmp); }
    }

    static Set<String> list(String value) {
        var items = new LinkedHashSet<String>();
        if (value == null) return items;
        for (String token : value.split(",")) if (!token.isBlank()) items.add(token.trim());
        return items;
    }

    private static Set<UUID> ids(String value) {
        Set<UUID> result = new HashSet<>();
        for (String token : list(value)) {
            UUID id = UUID.fromString(token);
            if (!id.toString().equalsIgnoreCase(token)) throw new IllegalArgumentException("UUID");
            result.add(id);
        }
        return Set.copyOf(result);
    }

    private static int number(Properties p, String key, int min, int max) {
        try {
            String raw = p.getProperty(key);
            if (raw != null) {
                int n = Integer.parseInt(raw.trim());
                if (n >= min && n <= max) return n;
            }
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException(key + " (" + min + "–" + max + ")");
    }

    private static boolean flag(Properties p, String key) {
        String raw = p.getProperty(key);
        if (raw == null) throw new IllegalArgumentException(key);
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key);
        };
    }

    private static String dimension(Properties p) {
        String dim = p.getProperty("dimension", "").trim();
        if (dim.length() > 128 || (!dim.isEmpty() && !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")))
            throw new IllegalArgumentException("dimension");
        return dim;
    }

    private static Set<String> keywords(Properties p) {
        String raw = p.getProperty("chatKeywords", "");
        if (raw.length() > 512) throw new IllegalArgumentException("chatKeywords");
        var out = new LinkedHashSet<String>();
        for (String kw : list(raw)) out.add(kw.toLowerCase(Locale.ROOT));
        return Set.copyOf(out);
    }

    static Policy parse(Properties raw) {
        var p = (Properties) DEFAULTS.clone();
        p.putAll(raw);
        var events = list(p.getProperty("triggers"));
        if (!EVENTS.containsAll(events)) throw new IllegalArgumentException("triggers");
        int previous = number(p, "previous", 30, 120);
        if (previous != 30 && previous != 60 && previous != 120) throw new IllegalArgumentException("previous");
        return new Policy(flag(p, "integrated"), flag(p, "all"), ids(p.getProperty("players")),
                ids(p.getProperty("voice")), flag(p,"voiceAll"), flag(p,"groups"),
                Mode.valueOf(p.getProperty("mode").trim()), previous,
                number(p,"after",0,3600), number(p,"maxSeconds",0,86400), Set.copyOf(events),
                number(p,"combatSeconds",0,60), number(p,"distance",0,30000000),
                number(p,"radius",0,30000000), number(p,"x",-30000000,30000000),
                number(p,"z",-30000000,30000000), dimension(p),
                number(p,"days",0,36500), number(p,"gib",0,1000000),
                number(p,"perPlayer",0,100000), flag(p,"zstd"), flag(p,"profile"),
                number(p,"checkpointSeconds",1,60), number(p,"maxSessions",1,64),
                number(p,"bufferMiB",0,256), number(p,"zstdLevel",1,9), keywords(p));
    }

    boolean accepts(UUID id, boolean dedicated) {
        return mode != Mode.OFF && (all || selected.contains(id) || (!dedicated && integrated));
    }
}
