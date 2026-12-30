package dev.take;

import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import de.maxhenkel.voicechat.api.packets.*;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AuditFixesTest {
    @TempDir Path root;

    @Test void exportTrimsTickRangeAndShiftsMarkers() throws Exception {
        UUID player = UUID.randomUUID();
        Path run = root.resolve("run-trim");
        Path session = run.resolve("session-" + player);
        try (var pack = new ChunkPack(run)) {
            for (int seg = 0; seg < 2; seg++) {
                try (var archive = new Archive(session, player, pack, seg)) {
                    archive.start(List.of(), new byte[]{1}, new byte[]{2});
                    for (int t = 0; t < 20; t++) {
                        archive.action(Archive.GAME, new byte[]{9, (byte) seg, (byte) t});
                        archive.action(Archive.TICK, new byte[0]);
                    }
                    archive.publish(false);
                }
            }
        }
        var timeline = new Timeline("Tester", 0);
        var policy = Policy.parse(Policy.DEFAULTS);
        timeline.ticks = 5;
        timeline.event(new Timeline.Event("manual", "Before", "", 0, 0), policy);
        timeline.ticks = 25;
        timeline.event(new Timeline.Event("manual", "Inside", "", 0, 0), policy);
        timeline.ticks = 35;
        timeline.event(new Timeline.Event("manual", "After", "", 0, 0), policy);
        timeline.ticks = 40;
        timeline.save(session, player, "", false);

        // Overwrite save works cleanly (REPLACE_EXISTING)
        timeline.save(session, player, "", false);

        Path output = root.resolve("nested/dir/trimmed.zip");
        int ticks = new Export().write(session, output, 10, 30);
        assertEquals(20, ticks);
        try (var zip = new ZipFile(output.toFile())) {
            var meta = JsonParser.parseReader(new InputStreamReader(zip.getInputStream(zip.getEntry("metadata.json")))).getAsJsonObject();
            assertEquals(20, meta.get("total_ticks").getAsInt());
            var markers = meta.getAsJsonObject("markers");
            assertFalse(markers.has("5"));
            assertTrue(markers.has("15"));
            assertEquals("manual Inside", markers.getAsJsonObject("15").get("description").getAsString());
            assertFalse(markers.has("25"));
        }
    }

    @Test void pruneDoesNotCountPartialSessionsAgainstPerPlayerQuota() throws Exception {
        UUID player = UUID.randomUUID();
        Path run = Files.createDirectories(root.resolve("run-1"));
        Files.writeString(run.resolve("closed"), "Take");
        long now = System.currentTimeMillis();

        // Create 2 partial sessions and 1 complete session
        for (int i = 0; i < 2; i++) {
            Path s = Files.createDirectories(run.resolve("session-partial-" + i));
            var t = new Timeline("P" + i, 0);
            t.ticks = 10;
            t.save(s, player, "", true);
        }
        Path complete = Files.createDirectories(run.resolve("session-complete"));
        var tc = new Timeline("Complete", 0);
        tc.ticks = 20;
        tc.save(complete, player, "", false);

        var props = new Properties();
        props.setProperty("perPlayer", "1");
        Catalog.prune(root, root, Policy.parse(props), now);

        // Complete session must survive because partial sessions are not counted in perPlayer!
        assertTrue(Files.isDirectory(complete));
    }

    @Test void policyValidatesNewKnobsAndDimension() {
        var props = new Properties();
        props.setProperty("checkpointSeconds", "10");
        props.setProperty("maxSessions", "32");
        props.setProperty("bufferMiB", "24");
        props.setProperty("zstdLevel", "3");
        props.setProperty("chatKeywords", "clip, gg, OMG");
        props.setProperty("triggers", "death,advancement,low_hp,totem,chat,loud");
        props.setProperty("dimension", "minecraft:the_nether");
        Policy p = Policy.parse(props);
        assertEquals(10, p.checkpointSeconds());
        assertEquals(32, p.maxSessions());
        assertEquals(24, p.bufferMiB());
        assertEquals(3, p.zstdLevel());
        assertEquals(Set.of("clip", "gg", "omg"), p.chatKeywords());

        props.setProperty("dimension", "invalid dimension!!");
        assertThrows(IllegalArgumentException.class, () -> Policy.parse(props));
        props.setProperty("dimension", "minecraft:overworld");
        props.setProperty("checkpointSeconds", "0");
        assertThrows(IllegalArgumentException.class, () -> Policy.parse(props));
    }

    @Test void markerIconsPreventManualSpoofingAndCoverAllNewEvents() {
        for (String event : Policy.EVENTS) assertNotNull(MarkerIcons.glyph(event + " Player"), event);
        assertSame(MarkerIcons.glyph("manual flag"), MarkerIcons.glyph("manual test · death note"));
        assertSame(MarkerIcons.glyph("death Alex"), MarkerIcons.glyph("combat Steve · death Alex"));
    }

    @Test void timelineMarkersIgnoreMalformedKeys() {
        var props = new Properties();
        props.setProperty("mark.abc", "manual broken");
        props.setProperty("mark.5", "manual valid");
        String json = Timeline.markers(props, 10);
        assertTrue(json.contains("\"5\":"));
        assertFalse(json.contains("broken"));
    }

    @Test void chunkPackReaderRejectsTruncatedReference() throws Exception {
        Path packFile = root.resolve("empty.pack");
        Files.write(packFile, new byte[0]);
        try (var ch = FileChannel.open(packFile, StandardOpenOption.READ);
             var reader = new ChunkPack.Reader(ch)) {
            assertThrows(IOException.class, () ->
                    reader.transfer(new byte[10], new DataOutputStream(new ByteArrayOutputStream())));
        }
    }

    @Test void voiceTracksPrunesOldCacheAndIgnoresStrayFiles() throws Exception {
        Path cache = Files.createDirectories(root.resolve("voice-cache"));
        Path oldDir = Files.createDirectories(cache.resolve("old-replay"));
        Files.write(oldDir.resolve("stray.wav"), new byte[1024]);
        Path keepDir = Files.createDirectories(cache.resolve("keep-replay"));
        Files.write(keepDir.resolve("keep.wav"), new byte[1024]);
        VoiceTracks.pruneCache(cache, keepDir, 512, 86400_000L);
        assertFalse(Files.exists(oldDir));
        assertTrue(Files.exists(keepDir));
    }

    @Test void voiceOpusResetNullDecodeAndLocationalSound() throws Exception {
        UUID listener = UUID.randomUUID();
        UUID sourceId = UUID.randomUUID();
        var rec = new Recording(listener, List.of(), new byte[]{1});
        rec.packet(new byte[]{2}, true);
        var handlers = new HashMap<Class<?>, Consumer<Object>>();
        AtomicInteger resets = new AtomicInteger();
        var decoder = (OpusDecoder) Proxy.newProxyInstance(OpusDecoder.class.getClassLoader(),
                new Class[]{OpusDecoder.class}, (proxy, method, args) -> {
                    if ("resetState".equals(method.getName())) { resets.incrementAndGet(); return null; }
                    if ("decode".equals(method.getName())) {
                        byte[] data = (byte[]) args[0];
                        return data[0] == 99 ? null : new short[]{50, -50};
                    }
                    return null;
                });
        var api = (VoicechatApi) Proxy.newProxyInstance(VoicechatApi.class.getClassLoader(),
                new Class[]{VoicechatApi.class}, (proxy, method, args) -> {
                    if ("createDecoder".equals(method.getName())) return decoder;
                    if ("getVoiceChatDistance".equals(method.getName())) return 48.0;
                    return null;
                });
        var voice = new Voice((l, s, g) -> l.equals(listener) ? rec : null);
        voice.initialize(api);
        voice.registerEvents(new EventRegistration() {
            @Override public <T extends Event> void registerEvent(Class<T> type, Consumer<T> consumer, int priority) {
                handlers.put(type, e -> consumer.accept(type.cast(e)));
            }
        });
        var receiverConn = (VoicechatConnection) Proxy.newProxyInstance(VoicechatConnection.class.getClassLoader(),
                new Class[]{VoicechatConnection.class}, (p, m, a) -> {
                    if ("getPlayer".equals(m.getName())) {
                        return Proxy.newProxyInstance(ServerPlayer.class.getClassLoader(),
                                new Class[]{ServerPlayer.class}, (p2, m2, a2) -> "getUuid".equals(m2.getName()) ? listener : null);
                    }
                    return null;
                });
        // Locational sound packet (normal + null decode + reset empty packet)
        for (byte[] payload : List.of(new byte[]{1}, new byte[]{99}, new byte[0])) {
            var pkt = Proxy.newProxyInstance(LocationalSoundPacket.class.getClassLoader(),
                    new Class[]{LocationalSoundPacket.class}, (p, m, a) -> switch (m.getName()) {
                        case "getSender" -> sourceId;
                        case "getOpusEncodedData" -> payload;
                        case "getDistance" -> 32.0f;
                        default -> null;
                    });
            var evt = Proxy.newProxyInstance(LocationalSoundPacketEvent.class.getClassLoader(),
                    new Class[]{LocationalSoundPacketEvent.class}, (p, m, a) -> switch (m.getName()) {
                        case "isCancelled" -> false;
                        case "getReceiverConnection" -> receiverConn;
                        case "getPacket" -> pkt;
                        default -> null;
                    });
            handlers.get(LocationalSoundPacketEvent.class).accept(evt);
        }
        rec.tick(null);
        rec.stop(null);
        Path outDir = root.resolve("locational");
        rec.write(outDir);
        assertFalse(rec.partial);
        assertTrue(resets.get() >= 1);
        var clips = VoiceTracks.read(outDir.toFile().listFiles()[0].toPath(), listener, root.resolve("vcache"));
        assertEquals(1, clips.size());
        assertEquals(sourceId, clips.getFirst().speaker());
    }

    @Test void takeApiReturnsOffForUnknownPlayer() {
        assertEquals(TakeAPI.Status.OFF, TakeAPI.getRecordingStatus(UUID.randomUUID()));
    }
}
