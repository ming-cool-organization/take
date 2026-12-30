package dev.take;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Convert the voice actions of ONE perspective to sparse, timeline-aligned PCM clips. */
final class VoiceTracks {
    private static final int RATE = 48000, PER_TICK = RATE / 20;
    private static final int MAX_SAMPLES = 5760;
    private static final int MAX_CLIP_BYTES = 12 << 20;
    private static final byte[] SILENCE = new byte[RATE];
    private final byte[] pcm = new byte[MAX_SAMPLES * 2];
    private final Map<UUID, Speaker> speakers = new LinkedHashMap<>();
    private final Path directory;
    private int tick;

    private VoiceTracks(Path directory) { this.directory = directory; }

    record Clip(UUID speaker, int tick, Path path) {}

    static List<Clip> read(Path source, UUID replay, Path cache) throws IOException {
        try (var zip = new ZipFile(source.toFile())) {
            var metadata = zip.getEntry("metadata.json");
            if (metadata == null) throw new IOException("Missing replay metadata");
            var checksum = new java.util.zip.CRC32();
            var segments = new ArrayList<java.util.zip.ZipEntry>();
            for (int i = 0; ; i++) {
                var entry = zip.getEntry("c" + i + ".flashback");
                if (entry == null) break;
                segments.add(entry);
                checksum.update(ByteBuffer.allocate(8).putLong(entry.getCrc()).array());
            }
            if (segments.isEmpty()) return List.of();
            Path target = cache.resolve(replay + "-" + checksum.getValue());
            if (!Files.exists(target)) {
                Files.createDirectories(cache);
                Path work = Files.createTempDirectory(cache, "import-");
                var reader = new VoiceTracks(work);
                try {
                    IOException primary = null;
                    try {
                        for (var entry : segments) {
                            // New exports index silent segments in the central directory.
                            String comment = entry.getComment();
                            if (comment != null && comment.startsWith("take:silent:")) {
                                int duration;
                                try { duration = Integer.parseInt(comment.substring("take:silent:".length())); }
                                catch (NumberFormatException bad) { throw new IOException("Invalid segment comment", bad); }
                                if (duration < 1) throw new IOException("Invalid segment duration");
                                reader.tick = Math.addExact(reader.tick, duration);
                                continue;
                            }
                            try (var in = new DataInputStream(new BufferedInputStream(zip.getInputStream(entry), 65536))) {
                                reader.segment(in);
                            }
                        }
                    } catch (IOException ex) {
                        primary = ex;
                    } finally {
                        for (var speaker : reader.speakers.values()) {
                            try { speaker.finish(); }
                            catch (IOException ex) {
                                if (primary == null) primary = ex;
                                else primary.addSuppressed(ex);
                            }
                        }
                    }
                    if (primary != null) throw primary;
                    try {
                        Files.move(work, target, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException fallback) {
                        try { Files.move(work, target); }
                        catch (FileAlreadyExistsException | AccessDeniedException race) {
                            if (!Files.isDirectory(target)) throw race;
                        }
                    } catch (FileAlreadyExistsException | AccessDeniedException race) {
                        if (!Files.isDirectory(target)) throw race;
                    }
                } finally {
                    deleteDirQuietly(work);
                }
            }
            var clips = new ArrayList<Clip>();
            try (var files = Files.list(target)) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".wav") || name.length() < 42
                            || name.charAt(36) != '_'
                            || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                    try {
                        UUID speakerId = UUID.fromString(name.substring(0, 36));
                        int clipTick = Integer.parseInt(name.substring(37, name.length() - 4));
                        clips.add(new Clip(speakerId, clipTick, file.toAbsolutePath()));
                    } catch (IllegalArgumentException ignored) {}
                }
            }
            clips.sort(Comparator.comparingInt(Clip::tick).thenComparing(Clip::speaker));
            return clips;
        }
    }

    static void pruneCache(Path cache, Path keep, long maxBytes, long maxAgeMs) {
        if (!Files.isDirectory(cache)) return;
        record Dir(Path path, long modified, long size) {}
        try {
            var dirs = new ArrayList<Dir>();
            long total = 0;
            try (var stream = Files.list(cache)) {
                for (Path p : stream.toList()) {
                    if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (keep != null && p.toAbsolutePath().normalize().equals(keep.toAbsolutePath().normalize())) continue;
                    if (p.getFileName().toString().startsWith("import-")) continue;
                    long size = 0;
                    try (var files = Files.list(p)) {
                        for (Path f : files.toList())
                            if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) size += Files.size(f);
                    }
                    total += size;
                    dirs.add(new Dir(p, Files.getLastModifiedTime(p).toMillis(), size));
                }
            }
            dirs.sort(Comparator.comparingLong(Dir::modified));
            long cutoff = System.currentTimeMillis() - maxAgeMs;
            for (Dir d : dirs) {
                if (total <= maxBytes && d.modified >= cutoff) break;
                deleteDirQuietly(d.path);
                total -= d.size;
            }
        } catch (IOException ignored) {}
    }

    private static void deleteDirQuietly(Path dir) {
        if (!Files.exists(dir)) return;
        try (var files = Files.list(dir)) {
            for (var file : files.toList()) {
                try { Files.deleteIfExists(file); } catch (IOException ignored) {}
            }
        } catch (IOException ignored) {}
        try { Files.deleteIfExists(dir); } catch (IOException ignored) {}
    }

    // Flashback places editor sounds at world zero. OpenAL spatializes mono buffers
    // there. Feed both ears the original PCM, including for cached 1.2.0 edits.
    static ByteBuffer stereo(Path path) throws IOException {
        long size = Files.size(path);
        if (size <= 44 || size > 16 << 20 || (size & 1) != 0) return null;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 65536))) {
            var header = ByteBuffer.wrap(in.readNBytes(44)).order(ByteOrder.LITTLE_ENDIAN);
            if (header.remaining() != 44 || header.getInt() != 0x46464952 || header.getInt() != size - 8
                    || header.getInt() != 0x45564157 || header.getInt() != 0x20746d66 || header.getInt() != 16
                    || header.getShort() != 1 || header.getShort() != 1 || header.getInt() != RATE
                    || header.getInt() != RATE * 2 || header.getShort() != 2 || header.getShort() != 16
                    || header.getInt() != 0x61746164 || header.getInt() != size - 44) return null;
            var result = ByteBuffer.allocateDirect((int)(size - 44) * 2).order(ByteOrder.LITTLE_ENDIAN);
            byte[] block = new byte[8192];
            byte[] expanded = new byte[16384];
            for (int left = (int)size - 44; left > 0;) {
                int count = Math.min(left, block.length);
                in.readFully(block, 0, count);
                for (int i = 0, j = 0; i < count; i += 2, j += 4) {
                    byte lo = block[i], hi = block[i + 1];
                    expanded[j] = lo;
                    expanded[j + 1] = hi;
                    expanded[j + 2] = lo;
                    expanded[j + 3] = hi;
                }
                result.put(expanded, 0, count * 2);
                left -= count;
            }
            return result.flip();
        }
    }

    private void segment(DataInputStream in) throws IOException {
        if (in.readInt() != 0xD780E884) throw new IOException("Invalid Flashback segment");
        int actions = varInt(in), sound = -1, next = -1;
        if (actions > 127) throw new IOException("Too many actions");
        for (int i = 0; i < actions; i++) {
            int size = varInt(in);
            if (size > 512) throw new IOException("Invalid action name");
            String name = new String(in.readNBytes(size), java.nio.charset.StandardCharsets.UTF_8);
            if (name.equals("flashback:action/simple_voice_chat_sound_optional")) sound = i;
            if (name.equals("flashback:action/next_tick")) next = i;
        }
        int snapshot = in.readInt();
        if (snapshot < 0 || next < 0) throw new IOException("Invalid snapshot");
        in.skipNBytes(snapshot);
        for (int type; (type = in.read()) >= 0;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            int size = in.readInt();
            if (size < 0 || type >= actions) throw new IOException("Invalid replay action");
            if (type == next) tick = Math.incrementExact(tick);
            if (type != sound) {
                in.skipNBytes(size);
                continue;
            }
            UUID id = new UUID(in.readLong(), in.readLong());
            int samples = varInt(in);
            int tail = size - 16 - (samples < 128 ? 1 : 2) - samples * 2;
            if (samples > MAX_SAMPLES || tail < 1 || tail > 29) throw new IOException("Invalid voice frame");
            in.readFully(pcm, 0, samples * 2);
            in.skipNBytes(tail);
            if (samples == 0) continue;
            for (int i = 0; i < samples * 2; i += 2) {
                byte high = pcm[i];
                pcm[i] = pcm[i+1];
                pcm[i+1] = high;
            }
            if (speakers.size() >= 64 && !speakers.containsKey(id)) continue;
            speakers.computeIfAbsent(id, Speaker::new).append(samples);
        }
    }

    private static int varInt(DataInputStream in) throws IOException {
        int result = 0;
        for (int shift = 0; shift < 28; shift += 7) {
            int b = in.readUnsignedByte();
            result |= (b & 127) << shift;
            if (b < 128) return result;
        }
        throw new IOException("Invalid VarInt");
    }

    private final class Speaker {
        final UUID id;
        Path path;
        BufferedOutputStream out;
        int start;
        long end;
        long writtenBytes;

        Speaker(UUID id) { this.id = id; }

        void append(int samples) throws IOException {
            long now = (long) tick * PER_TICK;
            // Keep consecutive packets together across tick jitter. Split long pauses,
            // sustained speech, or clips approaching the 16 MiB stereo cap (even under TPS lag).
            if (out != null && (now - end > RATE / 2 || (tick - start >= 600 && now >= end)
                    || writtenBytes >= MAX_CLIP_BYTES)) finish();
            if (out == null) {
                start = tick;
                path = directory.resolve(id + "_" + start + ".wav");
                out = new BufferedOutputStream(Files.newOutputStream(path), 65536);
                out.write(new byte[44]);
                writtenBytes = 0;
                end = now;
            }
            long gap = now - end;
            if (gap > 480) {
                int pad = (int) Math.min(gap, RATE / 2);
                int padBytes = pad * 2;
                out.write(SILENCE, 0, padBytes);
                writtenBytes += padBytes;
                end = now;
            }
            int frameBytes = samples * 2;
            out.write(pcm, 0, frameBytes);
            writtenBytes += frameBytes;
            end += samples;
        }

        void finish() throws IOException {
            if (out == null) return;
            Path target = path;
            long dataBytes = writtenBytes;
            try {
                out.close();
            } finally {
                out = null;
                path = null;
                writtenBytes = 0;
            }
            int bytes = (int) Math.min(dataBytes, Integer.MAX_VALUE - 36L);
            var header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66);
            header.putInt(16).putShort((short)1).putShort((short)1).putInt(RATE).putInt(RATE*2);
            header.putShort((short)2).putShort((short)16).putInt(0x61746164).putInt(bytes);
            header.flip();
            try (FileChannel ch = FileChannel.open(target, StandardOpenOption.WRITE)) {
                ch.position(0);
                while (header.hasRemaining()) ch.write(header);
            }
        }
    }
}
