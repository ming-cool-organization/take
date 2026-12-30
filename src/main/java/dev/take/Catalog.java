package dev.take;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.ZipFile;

final class Catalog {
    record Entry(Path session, UUID id, String player, String name, String file, long created,
                 int start, int ticks, String tags, boolean partial) {
        String date() { return Instant.ofEpochMilli(created).atZone(ZoneId.systemDefault()).toLocalDate().toString(); }
        boolean matches(String query) {
            String text = (name + " " + player + " " + date() + " " + tags).toLowerCase(Locale.ROOT);
            for (String term : query.toLowerCase(Locale.ROOT).trim().split("\\s+")) {
                try {
                    if (term.startsWith("min=")) {
                        if (ticks / 20 < Integer.parseInt(term.substring(4))) return false;
                    } else if (term.startsWith("max=")) {
                        if (ticks / 20 > Integer.parseInt(term.substring(4))) return false;
                    } else if (!text.contains(term)) return false;
                } catch (NumberFormatException bad) { return false; }
            }
            return true;
        }
        int at(Entry other, int tick) {
            if (partial || other.partial || tick < 0 || tick >= other.ticks
                    || !session.getParent().equals(other.session.getParent())) return -1;
            int local = other.start + tick - start;
            return local >= 0 && local < ticks ? local : -1;
        }
        Path zip(Path folder) {
            if (file.isEmpty()) return folder.resolve("Take-" + id + ".zip");
            return file.matches("Take-[a-zA-Z0-9_-]+\\.zip") ? folder.resolve(file) : null;
        }
    }

    static List<Entry> read(Path root) throws IOException {
        var entries = new ArrayList<Entry>();
        if (!Files.isDirectory(root)) return entries;
        try (var paths = Files.walk(root, 3)) {
            for (Path index : paths.filter(p -> p.endsWith(Timeline.INDEX)).toList()) {
                Path dir = index.getParent();
                Path run = dir == null ? null : dir.getParent();
                if (run == null || run.getFileName() == null || !dir.getFileName().toString().startsWith("session-") ||
                        !run.getFileName().toString().startsWith("run-")) continue;
                try {
                    Properties p = Timeline.load(dir);
                    String tags = p.getProperty("dimensions", "") + " " + p.getProperty("regions", "");
                    StringJoiner marks = new StringJoiner(" ");
                    for (String key : p.stringPropertyNames())
                        if (key.startsWith("mark.")) marks.add(p.getProperty(key));
                    entries.add(new Entry(dir, UUID.fromString(p.getProperty("id")),
                            UUID.fromString(p.getProperty("player")).toString(), p.getProperty("name", ""),
                            p.getProperty("zip", ""), Long.parseLong(p.getProperty("created")),
                            Integer.parseInt(p.getProperty("start")), Integer.parseInt(p.getProperty("ticks")),
                            tags + " " + marks, !"false".equals(p.getProperty("partial"))));
                } catch (IOException | RuntimeException invalid) { Costs.ERRORS.add(1); }
            }
        }
        entries.sort(Comparator.comparingLong(Entry::created).reversed());
        return entries;
    }

    static long size(Path root) throws IOException {
        if (!Files.isDirectory(root)) return 0;
        try (var files = Files.walk(root, 3)) {
            long bytes = 0;
            for (var f : files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList())
                bytes += Files.size(f);
            return bytes;
        }
    }

    // Only opt-in, indexed, closed runs. Never prune a partial, unknown file or interrupted run.
    static void prune(Path root, Path exports, Policy policy, long now) throws IOException {
        if (policy.days() == 0 && policy.perPlayer() == 0 && policy.gib() == 0) return;
        var counts = new HashMap<String,Integer>();
        var expired = new HashSet<Entry>();
        var countedZips = new HashSet<Path>();
        var entries = read(root);
        long bytes = size(root);
        for (var e : entries) {
            Path zip = e.zip(exports);
            if (zip != null && countedZips.add(zip.toAbsolutePath().normalize())
                    && Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) bytes += Files.size(zip);
            if (e.partial) continue;
            int n = counts.merge(e.player, 1, Integer::sum);
            if ((policy.days() > 0 && now - e.created > policy.days() * 86400000L) ||
                    (policy.perPlayer() > 0 && n > policy.perPlayer())) expired.add(e);
        }
        for (Entry e : entries.reversed()) {
            if (!expired.contains(e) && (policy.gib() == 0 || bytes <= ((long) policy.gib() << 30))) continue;
            Path run = e.session.getParent(), seal = run.resolve("closed");
            if (e.partial || !Files.isRegularFile(seal, LinkOption.NOFOLLOW_LINKS) ||
                    Files.exists(run.resolve(Checkpoints.SHARED))) continue;
            List<Path> files;
            try (var stream = Files.list(e.session)) { files = stream.toList(); }
            if (files.stream().anyMatch(f -> !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ||
                    !(f.endsWith(Timeline.INDEX) || f.getFileName().toString().matches("[0-9]{8}-[a-f0-9-]{36}\\.take")))) continue;
            Path zip = e.zip(exports);
            boolean deleteZip = false;
            if (zip != null && Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) {
                try (var z = new ZipFile(zip.toFile())) {
                    var meta = z.getEntry("metadata.json");
                    if (meta == null || !new String(z.getInputStream(meta).readNBytes(65536),
                            java.nio.charset.StandardCharsets.UTF_8).contains("\"uuid\":\"" + e.id + "\"")) continue;
                    deleteZip = true;
                } catch (IOException damaged) { continue; }
            }
            try {
                for (var file : files) {
                    long fsize = Files.size(file);
                    Files.delete(file);
                    bytes -= fsize;
                }
                Files.delete(e.session);
                if (deleteZip && Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) {
                    long zsize = Files.size(zip);
                    Files.delete(zip);
                    bytes -= zsize;
                }
            } catch (IOException locked) { continue; }
            Path pack = run.resolve(ChunkPack.NAME);
            try (var children = Files.list(run)) {
                if (children.anyMatch(f -> !f.equals(seal) && !f.equals(pack))) continue;
            }
            if (Files.isRegularFile(pack, LinkOption.NOFOLLOW_LINKS)) {
                bytes -= Files.size(pack);
                Files.delete(pack);
            }
            Files.delete(seal);
            Files.delete(run);
        }
    }

    static void indexRecovery(Path session) throws IOException {
        String name = session.getFileName().toString();
        if (!name.startsWith("session-") || name.length() < 44 ||
                Files.exists(session.resolve(Timeline.INDEX))) return;
        UUID player = UUID.fromString(name.substring(8, 44));
        int ticks = verify(session);
        var timeline = new Timeline("Recuperado-" + player.toString().substring(0, 8), 0);
        timeline.ticks = ticks;
        timeline.save(session, player, "", true);
    }

    static int verify(Path session) throws IOException {
        Path dir = Files.createTempDirectory("take-check-");
        Path output = dir.resolve("verify.zip");
        try { return new Export().write(session, output); }
        finally {
            try (var list = Files.list(dir)) {
                for (Path f : list.toList()) Files.deleteIfExists(f);
            } catch (IOException ignored) {}
            try { Files.deleteIfExists(dir); } catch (IOException ignored) {}
        }
    }
}
