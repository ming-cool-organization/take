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
        if (args.length != 2) throw new IllegalArgumentException("java -jar take.jar <session-directory> <output.zip>");
        new Export().write(Path.of(args[0]).toAbsolutePath(), Path.of(args[1]).toAbsolutePath());
    }

    private int index(byte[] ref) throws IOException {
        long offset = ByteBuffer.wrap(ref).getLong();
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
        pageBytes = Math.addExact(pageBytes, ByteBuffer.wrap(ref).getInt(12));
        chunks.put(offset, new Chunk(id, ref));
        return id;
    }

    private int action(int type, DataInputStream in, DataOutputStream out) throws IOException {
        int size = in.readInt();
        if (type < 0 || type > Archive.CAMERA || size < 0 || size > 64 << 20 ||
                (type == Archive.TICK && size != 0)) throw new IOException("Invalid replay action");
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

    private int segment(Path source, DataOutputStream out) throws IOException {
        try (var zip = new ZipFile(source.toFile())) {
            ZipEntry first = zip.getEntry("c0.flashback");
            if (first == null) throw new IOException("Bad segment");
            CRC32 crc = new CRC32();
            var checked = new CheckedInputStream(zip.getInputStream(first), crc);
            var data = new DataInputStream(new BufferedInputStream(checked, 65536));
            // Older recordings lack the optional camera action. Keep offsets relative to their own header.
            byte[] prefix = data.readNBytes(5);
            if (prefix.length != 5) throw new EOFException();
            byte[] header = prefix[4] == legacyHeader[4] ? legacyHeader : this.header;
            if (!Arrays.equals(prefix, Arrays.copyOf(header, 5)) ||
                    !Arrays.equals(Arrays.copyOfRange(header, 5, header.length), data.readNBytes(header.length - 5))) throw new IOException("Unknown segment version");
            out.write(header);
            int left = data.readInt();
            if (left <= 0 || left > 128 << 20) throw new IOException("Invalid snapshot");
            int position = header.length + 4 + left;
            var snapshot = new ByteArrayOutputStream();
            var state = new DataOutputStream(snapshot);
            while (left > 0) left -= action(data.readUnsignedByte(), data, state);
            if (left != 0) throw new IOException("Misaligned snapshot");
            var terrain = initialTerrain(zip, state);
            out.writeInt(snapshot.size());
            snapshot.writeTo(out);
            int ticks = 0;
            for (int type; (type = data.read()) != -1;) {
                if (!terrain.isEmpty() && terrain.getFirst().offset == position) {
                    var expected = terrain.removeFirst();
                    if (type != Archive.CHUNK || data.readInt() != ChunkPack.REF_SIZE ||
                            !Arrays.equals(expected.ref, data.readNBytes(ChunkPack.REF_SIZE)))
                        throw new IOException("Initial terrain does not match the segment");
                    position += 5 + ChunkPack.REF_SIZE;
                } else {
                    position += action(type, data, out);
                }
                if (type == Archive.TICK) ticks++;
            }
            if (!terrain.isEmpty()) throw new IOException("Missing initial terrain");
            if (crc.getValue() != first.getCrc()) throw new IOException("Segment checksum mismatch");
            if (ticks == 0) throw new IOException("No ticks");
            return ticks;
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

    synchronized int write(Path session, Path output) throws IOException {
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
        int total = 0;
        Path temp = Files.createTempFile(output.toAbsolutePath().getParent(), "export-", ".tmp");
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
                    partial |= name.contains(".partial.") || name.contains(".recovered.");
                    String entry = "c" + i + ".flashback";
                    var segmentEntry = new ZipEntry(entry);
                    zip.putNextEntry(segmentEntry);
                    hasVoice = false;
                    int ticks = segment(source, out);
                    if (!hasVoice) segmentEntry.setComment("take:silent:" + ticks);
                    out.flush();
                    zip.closeEntry();
                    total = Math.addExact(total, ticks);
                    durations.add("\"" + entry + "\":{\"duration\":" + ticks + "}");
                }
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
                String meta = """
                    {"uuid":"%s","name":"Take %s%s","version_string":"1.21.1","data_version":3955,
                    "protocol_version":767,"total_ticks":%d,"chunks":{%s},"markers":%s}
                    """.formatted(UUID.fromString(index.getProperty("id", UUID.randomUUID().toString())), output.getFileName().toString().replaceFirst("(?i)\\.zip$", "")
                                .replaceFirst("^Take-", "").replaceAll("[^a-zA-Z0-9_-]", ""),
                        partial ? " (partial)" : "", total, durations, Timeline.markers(index, total));
                zip.write(meta.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.finish();
                zip.flush();
                file.force(true);
            }
            Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE);
            Costs.EXPORT.end(start, Costs.enabled ? Files.size(output) : 0);
            return total;
        } finally { Files.deleteIfExists(temp); }
    }
}
