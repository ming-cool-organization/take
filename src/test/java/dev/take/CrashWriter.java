package dev.take;

import java.nio.file.Path;
import java.util.*;

public class CrashWriter {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        ChunkPack pack = args.length == 2 ? new ChunkPack(root.getParent()) : null;
        Archive archive = new Archive(root, UUID.randomUUID(), pack, 0);
        archive.start(List.of(new byte[]{1}), new byte[]{2}, new byte[]{3});
        if (pack != null) archive.action(Archive.CHUNK, pack.put(new byte[]{9, 8, 7}));
        archive.action(Archive.TICK, new byte[0]);
        byte[] data = new byte[128 * 1024];
        new Random(2026).nextBytes(data);
        archive.action(Archive.GAME, data);
        archive.action(Archive.TICK, new byte[0]);
        archive.checkpoint();
        archive.action(Archive.GAME, data);
        Runtime.getRuntime().halt(73);
    }
}
