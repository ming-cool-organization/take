package dev.take;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FeaturesTest {
    @TempDir Path root;
    private final UUID player = UUID.randomUUID();

    @Test void markerIconsCoverAllEventsAndPreferDeaths() {
        for (String event : Policy.EVENTS) assertNotNull(MarkerIcons.glyph(event + " Alex"));
        assertSame(MarkerIcons.glyph("death Alex"), MarkerIcons.glyph("combat Steve · death Alex"));
        assertNull(MarkerIcons.glyph("ordinary Flashback note"));
    }

    @Test void oldAndNewStandalone() throws Exception {
        var exporter = new Export();
        byte[] data = new byte[64000];
        new Random(7).nextBytes(data);
        for (boolean modern : new boolean[]{false, true}) {
            Path run = root.resolve("run-" + modern), dir = run.resolve("session-test");
            try (var pack = new ChunkPack(run, modern);
                 var archive = new Archive(dir, player, pack, 0)) {
                archive.start(List.of(), new byte[]{1}, new byte[]{2});
                byte[] ref = pack.put(data);
                assertEquals(modern, ByteBuffer.wrap(ref).getInt(8) < 0);
                archive.action(Archive.CHUNK, ref);
                archive.action(Archive.TICK, new byte[0]);
                archive.publish(false);
            }
            Path file = run.resolve("test.zip");
            assertEquals(1, exporter.write(dir, run.resolve("repeat.zip")));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-jar", System.getProperty("take.jar"), dir.toString(), file.toString()).redirectErrorStream(true).start();
            assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
            try (var zip = new ZipFile(file.toFile())) {
                assertEquals("take:silent:1", zip.getEntry("c0.flashback").getComment());
                var in = new DataInputStream(zip.getInputStream(zip.getEntry("level_chunk_caches/0")));
                assertArrayEquals(data, in.readNBytes(in.readInt()));
            }
        }
    }

    private Recording smart() {
        var rec = new Recording(player, List.of(), new byte[]{1});
        rec.smart = rec.buffering = true;
        var props = new Properties();
        props.setProperty("mode","SMART");
        props.setProperty("previous","30");
        rec.policy = Policy.parse(props);
        rec.timeline = new Timeline("Alex", 200);
        rec.packet(new byte[]{2}, true);
        return rec;
    }

    @Test void noEventNoFiles() throws Exception {
        var rec = smart();
        rec.terrain(Archive.CHUNK, 2, new byte[]{5});
        rec.tick(null);
        rec.stop(null);
        try (var pack = new ChunkPack(root.resolve("run-test"))) {
            assertNull(rec.write(pack));
        }
        assertFalse(Files.exists(root.resolve("run-test")));
    }

    @Test void rollingWindowCarriesTerrainAndMarker() throws Exception {
        var rec = smart();
        rec.terrain(Archive.CHUNK, 2, new byte[]{5});
        rec.terrain(Segments.CHANGE, 2, new byte[]{6});
        rec.terrain(Archive.CHUNK, 3, new byte[]{9});
        rec.terrain(Segments.FORGET, 3, new byte[0]);
        for (int i=1; i<=835; i++) {
            rec.tick(null);
            if (i%100 == 0) rec.rotate(new Segments.Seed(new byte[]{1}, new byte[]{2}, List.of()));
        }
        rec.event(new Timeline.Event("manual", "A \"test\"", "", 0, 0));
        rec.tick(null);
        rec.stop(null);
        Path dir;
        try (var pack = new ChunkPack(root.resolve("run-test"))) { dir = rec.write(pack); }
        assertEquals(235, rec.timeline.skipped);
        rec.timeline.save(dir, player, "Take-test.zip", false);
        Path output = root.resolve("Take-test.zip");
        new Export().write(dir, output);
        try (var zip = new ZipFile(output.toFile())) {
            var meta = JsonParser.parseReader(new InputStreamReader(zip.getInputStream(zip.getEntry("metadata.json")))).getAsJsonObject();
            assertEquals(601, meta.get("total_ticks").getAsInt());
            assertEquals("manual A \"test\"", meta.getAsJsonObject("markers").getAsJsonObject("600").get("description").getAsString());
            assertArrayEquals(new byte[]{0,0,0,1,5}, zip.getInputStream(zip.getEntry("level_chunk_caches/0")).readAllBytes());
        }
        var found = Catalog.read(root).getFirst();
        assertTrue(found.matches("alex manual min=30 max=31"));
        assertFalse(found.matches("max=29"));
        assertEquals(435, found.start());
        assertEquals(-1, found.at(found, 601));
        assertEquals(23, found.at(found, 23));
        var p = new Properties();
        p.setProperty("days","1");
        Catalog.prune(root,root,Policy.parse(p),System.currentTimeMillis()+172800000L);
        assertTrue(Files.exists(output));
        Files.writeString(dir.getParent().resolve("closed"),"Take");
        Catalog.prune(root,root,Policy.parse(p),System.currentTimeMillis()+172800000L);
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(dir));
    }

    @Test void rulesAndIsolation() {
        Properties props = new Properties();
        props.setProperty("players",player.toString());
        props.setProperty("integrated","false");
        props.setProperty("triggers","combat");
        props.setProperty("after","3");
        var p = Policy.parse(props);
        assertTrue(p.accepts(player,true));
        assertFalse(p.accepts(UUID.randomUUID(),false));
        var t = new Timeline("A", 0);
        for (int i=0; i<=100; i+=20) {
            assertEquals(-1,t.until);
            t.ticks=i;
            t.event(new Timeline.Event("combat","B","",0,0), p);
        }
        assertEquals(160,t.until);
        props.setProperty("days","-10");
        assertThrows(IllegalArgumentException.class, () -> Policy.parse(props));
    }

    @Test void identityHitsDoNotMergeDistinctViews() throws Exception {
        byte[] packet = new byte[]{1,2,3};
        try (var pack = new ChunkPack(root)) {
            long before = Costs.IDENTITY.count();
            var ref = pack.putImmutable(packet);
            assertSame(ref, pack.putImmutable(packet));
            assertEquals(before + 1, Costs.IDENTITY.count());
            assertArrayEquals(ref, pack.putImmutable(packet.clone()));
            assertFalse(Arrays.equals(ref, pack.putImmutable(new byte[]{1,2,4})));
            assertEquals(6, pack.reusedBytes());
        }
    }

    @Test void eventsAndPositionsAreAlignedAcrossDifferentStarts() throws Exception {
        var a = new Timeline("First", 100);
        var b = new Timeline("Second", 170);
        for (var t : List.of(a, b)) {
            var p = Policy.parse(Policy.DEFAULTS);
            t.ticks = 800 - t.origin;
            t.event(new Timeline.Event("sample","","minecraft:overworld",0,0),p);
            t.event(new Timeline.Event("death", "Test","",0,0),p);
            t.event(new Timeline.Event("manual","Highlight","",0,0),p);
            t.ticks += 60;
            var folder = Files.createDirectories(root.resolve("run-test").resolve("session-" + t.name));
            t.save(folder, UUID.randomUUID(), "", false);
        }
        var list = Catalog.read(root);
        assertEquals(2, list.size());
        var x = list.getFirst();
        var y = list.getLast();
        assertTrue(x.matches("0/0 overworld death highlight"));
        assertEquals(800 - x.start(), x.at(y, 800 - y.start()));
    }

    @Test void policyRoundTripDoesNotBroadenLegacySelection() throws Exception {
        Path file = root.resolve("take.properties");
        Files.writeString(file, "integrated=false\nplayers=" + player + "\nvoice=\n");
        var props = Policy.read(file);
        Policy.save(file, props);
        var loaded = Policy.parse(Policy.read(file));
        assertTrue(loaded.accepts(player,true));
        assertFalse(loaded.accepts(UUID.randomUUID(),false));
        assertFalse(loaded.accepts(UUID.randomUUID(),true));
        assertTrue(loaded.voice().isEmpty());
    }
}
