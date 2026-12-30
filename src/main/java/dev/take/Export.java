package dev.take;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Offline exporter. Runs from the same JAR with only Java 21, no Minecraft classes. */
public final class Export {
    private record Chunk(int id, byte[] ref) {}
    private final LinkedHashMap<Long, Chunk> chunks = new LinkedHashMap<>();
    private final byte[] buffer = new byte[65536];
    private final byte[] header, legacyHeader;
    private int page, count, pageBytes;
    private boolean hasVoice;

    Export() throws IOException {
        var bytes = new ByteArrayOutputStream();
        Archive.header(new DataOutputStream(bytes), true);
        header = bytes.toByteArray();
        bytes.reset();
        Archive.header(new DataOutputStream(bytes), true, false);
        legacyHeader = bytes.toByteArray();
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2 && args.length != 4)
            throw new IllegalArgumentException("java -jar take.jar <session-directory> <output.zip> [startTick endTick]");
        int startTick = args.length == 4 ? Integer.parseInt(args[2]) : 0;
        int endTick = args.length == 4 ? Integer.parseInt(args[3]) : Integer.MAX_VALUE;
        new Export().write(Path.of(args[0]).toAbsolutePath(), Path.of(args[1]).toAbsolutePath(), startTick, endTick);
    }

    private int index(byte[] ref) throws IOException {
        ByteBuffer view = ByteBuffer.wrap(ref);
        long offset = view.getLong();
        Chunk existing = chunks.get(offset);
        if (existing != null) {
            if (!Arrays.equals(existing.ref, ref)) throw new IOException("Conflicting chunk references");
            return existing.id;
        }
        // Flashback locates cache files by index / 10000. Sparse pages limit decode bursts.
        if (count >= 512 || pageBytes >= 16 << 20) {
            page++;
            pageBytes = count = 0;
        }
        int id = Math.addExact(Math.multiplyExact(page, 10000), count++);
        pageBytes = Math.addExact(pageBytes, view.getInt(12));
        chunks.put(offset, new Chunk(id, ref));
        return id;
    }

    private int action(int type, int maxType, DataInputStream in, DataOutputStream out, boolean emit) throws IOException {
        int size = in.readInt();
        if (type < 0 || type > maxType || size < 0 || size > 64 << 20 ||
                (type == Archive.TICK && size != 0)) throw new IOException("Invalid replay action");
        if (!emit) {
            in.skipNBytes(size);
            return 5 + size;
        }
        if (type == Archive.SOUND) hasVoice = true;
        if (type == Archive.CHUNK) {
            if (size != ChunkPack.REF_SIZE) throw new IOException("Invalid reference");
            byte[] ref = new byte[size];
            in.readFully(ref);
            writeChunk(out, ref);
        } else {
            out.writeByte(type);
            out.writeInt(size);
            for (int left = size; left > 0;) {
                int n = Math.min(left, buffer.length);
                in.readFully(buffer, 0, n);
                out.write(buffer, 0, n);
                left -= n;
            }
        }
        return 5 + size;
    }

    private void writeChunk(DataOutputStream out, byte[] ref) throws IOException {
        int id = index(ref);
        out.writeByte(Archive.CHUNK);
        out.writeInt(Math.max(1, (38 - Integer.numberOfLeadingZeros(id)) / 7));
        while (id >= 128) {
            out.writeByte(id | 128);
            id >>>= 7;
        }
        out.writeByte(id);
    }

    private record SegmentResult(int sourceTicks, int emittedTicks) {}

    private SegmentResult segment(Path source, DataOutputStream out, int skipTicks, int maxTicks) throws IOException {
        try (var zip = new ZipFile(source.toFile())) {
            ZipEntry first = zip.getEntry("c0.flashback");
            if (first == null) throw new IOException("Bad segment");
            CRC32 crc = new CRC32();
            try (var checked = new CheckedInputStream(zip.getInputStream(first), crc);
                 var data = new DataInputStream(new BufferedInputStream(checked, 65536))) {
                // Older recordings lack the optional camera action. Keep offsets relative to their own header.
                byte[] prefix = data.readNBytes(5);
                if (prefix.length != 5) throw new EOFException();
                boolean legacy = prefix[4] == legacyHeader[4];
                byte[] hdr = legacy ? legacyHeader : this.header;
                int maxType = legacy ? Archive.CHUNK : Archive.CAMERA;
                if (!Arrays.equals(prefix, Arrays.copyOf(hdr, 5)) ||
                        !Arrays.equals(Arrays.copyOfRange(hdr, 5, hdr.length), data.readNBytes(hdr.length - 5)))
                    throw new IOException("Unknown segment version");
                int left = data.readInt();
                if (left <= 0 || left > 128 << 20) throw new IOException("Invalid snapshot");
                int position = hdr.length + 4 + left;
                var snapshot = new ByteArrayOutputStream();
                var state = new DataOutputStream(snapshot);
                while (left > 0) left -= action(data.readUnsignedByte(), maxType, data, state, true);
                if (left != 0) throw new IOException("Misaligned snapshot");
                var terrain = initialTerrain(zip, state);
                boolean trimming = skipTicks > 0 || maxTicks < Integer.MAX_VALUE;
                int sourceTicks = 0, emittedTicks = 0;
                if (!trimming) {
                    out.write(hdr);
                    out.writeInt(snapshot.size());
                    snapshot.writeTo(out);
                }
                var body = trimming ? new ByteArrayOutputStream() : null;
                var bodyOut = trimming ? new DataOutputStream(body) : out;
                for (int type; (type = data.read()) != -1;) {
                    boolean inWindow = sourceTicks >= skipTicks && emittedTicks < maxTicks;
                    if (!terrain.isEmpty() && terrain.getFirst().offset == position) {
                        var expected = terrain.removeFirst();
                        if (type != Archive.CHUNK || data.readInt() != ChunkPack.REF_SIZE ||
                                !Arrays.equals(expected.ref, data.readNBytes(ChunkPack.REF_SIZE)))
                            throw new IOException("Initial terrain does not match the segment");
                        position += 5 + ChunkPack.REF_SIZE;
                    } else if (trimming && sourceTicks < skipTicks) {
                        // Fold pre-window world mutations into the snapshot (excluding tick/sound/camera).
                        boolean fold = type != Archive.TICK && type != Archive.SOUND && type != Archive.CAMERA;
                        position += action(type, maxType, data, state, fold);
                    } else {
                        position += action(type, maxType, data, bodyOut, inWindow);
                    }
                    if (type == Archive.TICK) {
                        if (inWindow) emittedTicks++;
                        sourceTicks++;
                    }
                }
                if (!terrain.isEmpty()) throw new IOException("Missing initial terrain");
                if (crc.getValue() != first.getCrc()) throw new IOException("Segment checksum mismatch");
                if (sourceTicks == 0) throw new IOException("No ticks");
                if (trimming && emittedTicks > 0) {
                    out.write(hdr);
                    out.writeInt(snapshot.size());
                    snapshot.writeTo(out);
                    bodyOut.flush();
                    body.writeTo(out);
                }
                return new SegmentResult(sourceTicks, emittedTicks);
            }
        }
    }

    private record Initial(int offset, byte[] ref) {}

    private ArrayDeque<Initial> initialTerrain(ZipFile zip, DataOutputStream snapshot) throws IOException {
        var entries = new ArrayDeque<Initial>();
        var index = zip.getEntry(Archive.INITIAL_TERRAIN);
        if (index == null) return entries;
        int stride = Integer.BYTES + ChunkPack.REF_SIZE;
        if (index.getSize() < 0 || index.getSize() > 65536L * stride || index.getSize() % stride != 0)
            throw new IOException("Invalid initial terrain index");
        try (var in = new DataInputStream(new BufferedInputStream(zip.getInputStream(index)))) {
            for (long remaining = index.getSize(); remaining > 0; remaining -= stride) {
                int offset = in.readInt();
                byte[] ref = new byte[ChunkPack.REF_SIZE];
                in.readFully(ref);
                entries.add(new Initial(offset, ref));
                writeChunk(snapshot, ref);
            }
        }
        return entries;
    }

    private static int segmentTicks(Path source) {
        try (var zip = new ZipFile(source.toFile())) {
            var meta = zip.getEntry("metadata.json");
            if (meta == null) return -1;
            String text = new String(zip.getInputStream(meta).readNBytes(4096), StandardCharsets.UTF_8);
            int idx = text.indexOf("\"total_ticks\":");
            if (idx < 0) return -1;
            int pos = idx + 14;
            int end = pos;
            while (end < text.length() && Character.isDigit(text.charAt(end))) end++;
            return end > pos ? Integer.parseInt(text.substring(pos, end)) : -1;
        } catch (IOException | NumberFormatException ignored) { return -1; }
    }

    synchronized int write(Path session, Path output) throws IOException {
        return write(session, output, 0, Integer.MAX_VALUE);
    }

    synchronized int write(Path session, Path output, int startTick, int endTick) throws IOException {
        if (startTick < 0 || endTick <= startTick) throw new IllegalArgumentException("Invalid tick range");
        // Offsets are local to a run. Never reuse a previous export's chunk IDs.
        chunks.clear();
        page = count = pageBytes = 0;
        long start = Costs.start();
        Properties index = Timeline.load(session);
        if (Files.exists(output)) throw new FileAlreadyExistsException(output.toString());
        List<Path> files;
        try (var stream = Files.list(session)) {
            files = stream.filter(p -> p.toString().endsWith(".take")).sorted().toList();
        }
        if (files.isEmpty()) throw new IOException("No closed segments");
        Path parent = output.toAbsolutePath().getParent();
        if (parent == null) throw new IOException("Output path has no parent directory");
        Files.createDirectories(parent);
        int total = 0, sourceOffset = 0, outIndex = 0;
        boolean trimming = startTick > 0 || endTick < Integer.MAX_VALUE;
        Path temp = Files.createTempFile(parent, "export-", ".tmp");
        try {
            try (var file = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var zip = new Archive.ReplayZip(file)) {
                var out = new DataOutputStream(new BufferedOutputStream(zip, 65536));
                StringJoiner durations = new StringJoiner(",");
                boolean partial = false;
                for (int i = 0; i < files.size(); i++) {
                    Path source = files.get(i);
                    String name = source.getFileName().toString();
                    if (!name.startsWith(String.format(Locale.ROOT, "%08d-", i)))
                        throw new IOException("Missing or duplicate segment " + i);
                    if (trimming && total >= endTick - startTick) break;
                    if (trimming && sourceOffset < startTick) {
                        int segTicks = segmentTicks(source);
                        if (segTicks > 0 && sourceOffset + segTicks <= startTick) {
                            sourceOffset += segTicks;
                            continue;
                        }
                    }
                    partial |= name.contains(".partial.") || name.contains(".recovered.");
                    int skipInSeg = Math.max(0, startTick - sourceOffset);
                    int maxInSeg = trimming ? (endTick - startTick) - total : Integer.MAX_VALUE;
                    String entry = "c" + outIndex + ".flashback";
                    var segmentEntry = new ZipEntry(entry);
                    if (!trimming) zip.putNextEntry(segmentEntry);
                    hasVoice = false;
                    var segBuf = trimming ? new ByteArrayOutputStream() : null;
                    var segOut = trimming ? new DataOutputStream(segBuf) : out;
                    SegmentResult res = segment(source, segOut, skipInSeg, maxInSeg);
                    sourceOffset = Math.addExact(sourceOffset, res.sourceTicks);
                    if (res.emittedTicks == 0) continue;
                    if (trimming) {
                        zip.putNextEntry(segmentEntry);
                        segOut.flush();
                        segBuf.writeTo(out);
                    }
                    if (!hasVoice) segmentEntry.setComment("take:silent:" + res.emittedTicks);
                    out.flush();
                    zip.closeEntry();
                    outIndex++;
                    total = Math.addExact(total, res.emittedTicks);
                    durations.add("\"" + entry + "\":{\"duration\":" + res.emittedTicks + "}");
                }
                if (total == 0) throw new IOException("No ticks in selected range");
                if (!chunks.isEmpty()) {
                    try (FileChannel pack = FileChannel.open(session.getParent().resolve(ChunkPack.NAME));
                         var reader = new ChunkPack.Reader(pack)) {
                        for (var chunk : chunks.values()) {
                            int id = chunk.id;
                            if (id % 10000 == 0) {
                                out.flush();
                                zip.putNextEntry(new ZipEntry("level_chunk_caches/" + id / 10000));
                            }
                            reader.transfer(chunk.ref, out);
                        }
                        out.flush();
                        zip.closeEntry();
                    }
                }
                zip.putNextEntry(new ZipEntry("metadata.json"));
                String meta = String.format(Locale.ROOT, """
                    {"uuid":"%s","name":"Take %s%s","version_string":"1.21.1","data_version":3955,
                    "protocol_version":767,"total_ticks":%d,"chunks":{%s},"markers":%s}
                    """, UUID.fromString(index.getProperty("id", UUID.randomUUID().toString())),
                        output.getFileName().toString().replaceFirst("(?i)\\.zip$", "")
                                .replaceFirst("^Take-", "").replaceAll("[^a-zA-Z0-9_-]", ""),
                        partial ? " (partial)" : "", total, durations, Timeline.markers(index, startTick, total));
                zip.write(meta.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.finish();
                zip.flush();
                file.force(true);
            }
            try {
                Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, output);
            }
            Costs.EXPORT.end(start, Costs.enabled ? Files.size(output) : 0);
            return total;
        } finally { Files.deleteIfExists(temp); }
    }
}
