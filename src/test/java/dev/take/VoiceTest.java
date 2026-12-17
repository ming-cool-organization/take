package dev.take;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import de.maxhenkel.voicechat.api.packets.*;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class VoiceTest {
    @TempDir Path dir;
    private final UUID speaker = UUID.randomUUID(), member = UUID.randomUUID(), other = UUID.randomUUID();
    private final UUID group = UUID.randomUUID();
    private final Map<Class<?>,Consumer<Object>> handlers = new HashMap<>();

    @Test void voiceClipsKeepTickOffsetsAcrossSilentSegmentsAndCacheHits() throws Exception {
        var session = dir.resolve("session-voice");
        try (var pack = new ChunkPack(dir)) {
            for (int segment = 0; segment < 2; segment++) {
                try (var archive = new Archive(session, member, pack, segment)) {
                    archive.start(List.of(), new byte[]{1}, new byte[]{2});
                    for (int tick = 0; tick < 20; tick++) {
                        if (segment == 1 && (tick == 1 || tick == 18)) {
                            archive.action(Archive.SOUND, Snapshot.bytes(buf -> {
                                buf.writeUuid(speaker);
                                buf.writeVarInt(960);
                                buf.writeZero(1920);
                                buf.writeByte(2);
                                buf.writeBoolean(false);
                                buf.writeFloat(48);
                            }));
                        }
                        archive.action(Archive.TICK, new byte[0]);
                    }
                    archive.publish(false);
                }
            }
        }
        var zip = dir.resolve("voices.zip");
        new Export().write(session, zip);
        var cache = dir.resolve("cache");
        var clips = VoiceTracks.read(zip, member, cache);
        assertEquals(List.of(21, 38), clips.stream().map(VoiceTracks.Clip::tick).toList());
        assertEquals(clips, VoiceTracks.read(zip, member, cache));
    }

    private static <T> T stub(Class<T> type, Map<String,Object> values) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type},
                (proxy, method, args) -> values.get(method.getName())));
    }

    private VoicechatConnection connection(UUID player, UUID channel) {
        return stub(VoicechatConnection.class, Map.of("isInGroup", true,
                "getGroup", stub(Group.class, Map.of("getId", channel, "hasPassword", true)),
                "getPlayer", stub(ServerPlayer.class, Map.of("getUuid", player))));
    }

    private void groupPacket(UUID listener, UUID channel, String kind, boolean cancelled) {
        handlers.get(StaticSoundPacketEvent.class).accept(stub(StaticSoundPacketEvent.class, Map.of(
                "getSource",kind, "isCancelled",cancelled, "getSenderConnection",connection(speaker,group),
                "getReceiverConnection",connection(listener,channel),
                "getPacket",stub(StaticSoundPacket.class,Map.of("getSender",speaker,"getOpusEncodedData",new byte[]{1})))));
    }

    @Test void privateGroupOnlyReachesSpeakerAndIntendedMember() throws Exception {
        var sessions = new HashMap<UUID, Recording>();
        for (var player : List.of(speaker, member, other)) {
            var rec = new Recording(player, List.of(), new byte[]{1});
            rec.packet(new byte[]{2}, true);
            sessions.put(player,rec);
        }
        var policy = Policy.parse(Policy.smp(Policy.DEFAULTS));
        var plugin = new Voice((listener, source, grouped) ->
                policy.allowsAudio(listener, source, grouped) ? sessions.get(listener) : null);
        var decoder = stub(OpusDecoder.class, Map.of("decode", new short[]{123,-321}));
        plugin.initialize(stub(VoicechatApi.class,Map.of("createDecoder", decoder, "getVoiceChatDistance",48d)));
        plugin.registerEvents(new EventRegistration() {
            public <T extends Event> void registerEvent(Class<T> type, Consumer<T> consumer, int priority) {
                handlers.put(type, event -> consumer.accept(type.cast(event)));
            }
        });
        handlers.get(MicrophonePacketEvent.class).accept(stub(MicrophonePacketEvent.class, Map.of(
                "isCancelled",false, "getSenderConnection",connection(speaker,group),
                "getPacket",stub(MicrophonePacket.class,Map.of("getOpusEncodedData",new byte[]{1},"isWhispering",false)))));
        groupPacket(member, group, "group", false);
        groupPacket(speaker, group, "group", false);
        groupPacket(other, UUID.randomUUID(), "group", false);
        groupPacket(other, group, "spectator", false);
        groupPacket(other, group, "plugin", false);
        groupPacket(other, group, "group", true);

        for (var rec : sessions.values()) {
            rec.tick(null);
            rec.stop(null);
            Path folder = dir.resolve(rec.player.toString());
            rec.write(folder);
            var clips = VoiceTracks.read(folder.toFile().listFiles()[0].toPath(), rec.player, dir.resolve("audio"));
            if (rec.player.equals(other)) {
                assertTrue(clips.isEmpty());
            } else {
                assertEquals(1, clips.size());
                assertEquals(speaker, clips.getFirst().speaker());
                assertEquals(0, clips.getFirst().tick());
                var stereo = VoiceTracks.stereo(clips.getFirst().path());
                assertTrue(stereo.isDirect());
                assertEquals(8, stereo.remaining());
                for (short sample : new short[]{123, 123, -321, -321}) assertEquals(sample, stereo.getShort());
                try (var stream = javax.sound.sampled.AudioSystem.getAudioInputStream(clips.getFirst().path().toFile())) {
                    assertEquals(48000f, stream.getFormat().getSampleRate());
                    assertArrayEquals(new byte[]{123, 0, (byte)0xbf, (byte)0xfe}, stream.readAllBytes());
                }
            }
            try (var zip = new ZipFile(folder.toFile().listFiles()[0])) {
                var in = new DataInputStream(zip.getInputStream(zip.getEntry("c0.flashback")));
                in.readInt();
                for (int i = in.readUnsignedByte(); i > 0; i--) in.skipNBytes(in.readUnsignedByte());
                in.skipNBytes(in.readInt());
                if (!rec.player.equals(other)) {
                    assertEquals(Archive.SOUND, in.readUnsignedByte());
                    assertEquals(22, in.readInt());
                    assertEquals(speaker, new UUID(in.readLong(),in.readLong()));
                    assertEquals(2, in.readUnsignedByte());
                    assertEquals(123, in.readShort());
                    assertEquals(-321, in.readShort());
                    assertEquals(0, in.readUnsignedByte());
                }
                assertEquals(Archive.TICK, in.readUnsignedByte());
            }
        }
    }

    @Test void legacySelectionAndSmpPreset() throws Exception {
        assertTrue(Policy.parse(Policy.DEFAULTS).allowsAudio(other, speaker, true));
        var config = dir.resolve("take.properties");
        java.nio.file.Files.writeString(config, "voice=" + speaker + "," + member);
        var p = Policy.read(config);
        assertFalse(Policy.parse(p).allowsAudio(member,speaker,true));
        p.setProperty("groups","true");
        assertTrue(Policy.parse(p).allowsAudio(member,speaker,true));
        assertFalse(Policy.parse(p).allowsAudio(other,speaker,true));
        var smp = Policy.parse(Policy.smp(p));
        assertTrue(smp.accepts(other,true));
        assertTrue(smp.allowsAudio(other,speaker,true));
        assertEquals(Policy.Mode.ALWAYS,smp.mode());
    }
}
