package dev.take;

import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** One Flashback 1.21.1 segment. Only the writer thread touches the ZIP. */
final class Archive implements AutoCloseable {
    static final int CONFIG = 0, GAME = 1, LOCAL = 2, MOVE = 3, TICK = 4, SOUND = 5;
    private static final String[] ACTIONS = {"configuration_packet", "game_packet",
            "create_local_player", "move_entities", "next_tick", "simple_voice_chat_sound_optional"};
    static final int CHUNK = 6, CAMERA = 7;
    static final String INITIAL_TERRAIN = "take/initial-terrain";
    private final ByteArrayOutputStream initial = new ByteArrayOutputStream();
    private final DataOutputStream initialOut = new DataOutputStream(initial);
    record Item(int type, byte[] data) {}
    private final ChunkPack pack;
    private final UUID id;
    private final FileChannel file;
    private final CRC32C checksum = new CRC32C();
    private final Checkpoints checkpoints;
    private final long checkpointIntervalNanos;
    private long lastSync;
    private final Path temporary;
    private final ReplayZip zip;
    private final DataOutputStream out;
    private int ticks;

    Archive(Path root, UUID player) throws IOException {
        this(root, player, null, 0, 2);
    }

    Archive(Path root, UUID player, ChunkPack pack, int number) throws IOException {
        this(root, player, pack, number, 2);
    }

    Archive(Path root, UUID player, ChunkPack pack, int number, int checkpointSeconds) throws IOException {
        this.pack = pack;
        this.checkpointIntervalNanos = Math.max(1, checkpointSeconds) * 1_000_000_000L;
        Files.createDirectories(root);
        id = UUID.randomUUID();
        temporary = root.resolve(pack == null ? player + "-" + System.currentTimeMillis() + "-" + id + ".part"
                : String.format(Locale.ROOT, "%08d-%s.take.part", number, id));
        checkpoints = new Checkpoints(temporary);
        file = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        if (pack != null) pack.checkpoints.started();
        zip = new ReplayZip(file);
        // Coalesce action headers and small packets before crossing into zlib.
        out = new DataOutputStream(new BufferedOutputStream(new CheckedOutputStream(zip, checksum), 32768));
    }

    static final class ReplayZip extends ZipOutputStream {
        ReplayZip(FileChannel file) {
            super(new BufferedOutputStream(Channels.newOutputStream(file), 65536));
            setLevel(Deflater.BEST_SPEED);
            buf = new byte[32768];
        }

        // Leave the first ZIP entry open but make all bytes to this tick decodable.
        void sync() throws IOException {
            int n;
            do {
                n = def.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
                out.write(buf, 0, n);
            } while (n == buf.length);
            flush();
        }
    }

    void checkpoint() throws IOException {
        long start = Costs.start();
        out.flush();
        zip.sync();
        file.force(true);
        if (pack == null) checkpoints.commit(ticks, out.size(), (int) checksum.getValue());
        else pack.checkpoints.commit(id, ticks, out.size(), (int) checksum.getValue());
        lastSync = System.nanoTime();
        Costs.CHECKPOINT.end(start, 0);
    }
    void start(List<byte[]> config, byte[] login, byte[] local) throws IOException {
        start(config, login, local, List.of());
    }

    void start(List<byte[]> config, byte[] login, byte[] local, List<Item> state) throws IOException {
        zip.putNextEntry(new ZipEntry("c0.flashback"));
        header(out, pack != null);
        int size = 10 + login.length + local.length;
        for (byte[] packet : config) size = Math.addExact(size, 5 + packet.length);
        for (Item item : state) size = Math.addExact(size, 5 + item.data.length);
        out.writeInt(size);
        for (byte[] packet : config) action(CONFIG, packet);
        action(GAME, login);
        action(LOCAL, local);
        for (Item item : state) action(item.type, item.data);
    }

    static void header(DataOutputStream out, boolean cached) throws IOException {
        header(out, cached, cached);
    }

    static void header(DataOutputStream out, boolean cached, boolean camera) throws IOException {
        out.writeInt(0xD780E884);
        out.writeByte(ACTIONS.length + (cached ? 1 : 0) + (camera ? 1 : 0));
        for (String action : ACTIONS) {
            byte[] name = ("flashback:action/" + action).getBytes(StandardCharsets.US_ASCII);
            out.writeByte(name.length);
            out.write(name);
        }
        if (cached) {
            byte[] name = "flashback:action/level_chunk_cached".getBytes(StandardCharsets.US_ASCII);
            out.writeByte(name.length);
            out.write(name);
        }
        if (camera) {
            byte[] name = "flashback:action/accurate_player_position_optional".getBytes(StandardCharsets.US_ASCII);
            out.writeByte(name.length);
            out.write(name);
        }
    }

    int size() { return out.size(); }
    int ticks() { return ticks; }

    // Keep the normal action too so a checkpoint can be recovered without the final index.
    void initialChunk(byte[] ref) throws IOException {
        initialOut.writeInt(out.size());
        initial.write(ref);
        action(CHUNK, ref);
    }

    void action(int type, byte[] bytes) throws IOException {
        out.writeByte(type);
        out.writeInt(bytes.length);
        out.write(bytes);
        if (type == TICK) {
            ticks++;
            if (ticks == 1 || System.nanoTime() - lastSync >= checkpointIntervalNanos) checkpoint();
        }
    }

    void publish(boolean partial) throws IOException {
        if (ticks == 0) throw new IOException("No complete tick");
        out.flush();
        if (pack != null) pack.sync();
        if (initial.size() > 0) {
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(INITIAL_TERRAIN));
            initial.writeTo(zip);
        }
        finish(zip, file, id, ticks, partial);
        close();
        String name = pack == null ? temporary.getFileName().toString().replace(".part", partial ? ".partial.zip" : ".zip")
                : temporary.getFileName().toString().replace(".take.part", partial ? ".partial.take" : ".take");
        long stored = Files.size(temporary);
        Policy.moveReplace(temporary, temporary.resolveSibling(name));
        if (pack == null) checkpoints.remove();
        else pack.checkpoints.published();
        org.slf4j.LoggerFactory.getLogger("take").info("Saved {} ({} ticks, {} bytes, {} before ZIP)",
                name, ticks, stored, out.size());
    }

    static void finish(ZipOutputStream zip, FileChannel file, UUID id, int ticks, boolean partial) throws IOException {
        zip.closeEntry();
        zip.putNextEntry(new ZipEntry("metadata.json"));
        String meta = String.format(Locale.ROOT, """
                {"uuid":"%s","name":"Take %s%s","version_string":"1.21.1","data_version":3955,
                "protocol_version":767,"total_ticks":%d,"chunks":{"c0.flashback":{"duration":%d}}}
                """, id, id, partial ? " (partial)" : "", ticks, ticks);
        zip.write(meta.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
        zip.finish();
        zip.flush();
        file.force(true);
    }

    @Override public void close() throws IOException {
        try (file; checkpoints; zip) { out.close(); }
    }
}
