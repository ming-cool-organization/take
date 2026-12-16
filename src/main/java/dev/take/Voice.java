package dev.take;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import java.util.UUID;

/** Loaded only by the optional Simple Voice Chat plugin entrypoint. */
public final class Voice implements VoicechatPlugin {
    private VoicechatApi api;
    interface Lookup { Recording find(UUID listener, UUID speaker, boolean group); }
    private final Lookup lookup;
    private final Recording.Factory factory = this::decoder;

    public Voice() { this(Take::audio); }
    Voice(Lookup lookup) { this.lookup = lookup; }

    @Override public String getPluginId() { return "take"; }
    @Override public void initialize(VoicechatApi api) { this.api = api; }

    @Override public void registerEvents(EventRegistration events) {
        events.registerEvent(MicrophonePacketEvent.class, event -> {
            var source = event.getSenderConnection();
            if (event.isCancelled() || source == null) return;
            UUID id = source.getPlayer().getUuid();
            boolean group = source.isInGroup();
            Recording rec = lookup.find(id, id, group);
            if (rec == null) return;
            var packet = event.getPacket();
            rec.voice(id, packet.getOpusEncodedData(), group, packet.isWhispering(),
                    (float) api.getVoiceChatDistance(), factory);
        }, -100);
        // Group packets are sent once per actual recipient, including password-protected groups.
        // Other static sources (spectators and plugins) are not group conversations.
        events.registerEvent(StaticSoundPacketEvent.class, event -> {
            if (event.isCancelled() ||
                    !SoundPacketEvent.SOURCE_GROUP.equals(event.getSource())) return;
            var source = event.getSenderConnection();
            var target = event.getReceiverConnection();
            if (source == null || target == null) return;
            var from = source.getGroup();
            var to = target.getGroup();
            if (from == null || to == null || !from.getId().equals(to.getId())) return;
            var packet = event.getPacket();
            UUID id = source.getPlayer().getUuid();
            UUID listener = target.getPlayer().getUuid();
            if (id.equals(listener) || !id.equals(packet.getSender())) return;
            Recording rec = lookup.find(listener, id, true);
            if (rec != null) rec.voice(id, packet.getOpusEncodedData(), true, false, 0, factory);
        }, -100);
        events.registerEvent(EntitySoundPacketEvent.class, event -> {
            var source = event.getSenderConnection();
            var target = event.getReceiverConnection();
            if (event.isCancelled() || source == null || target == null || !SoundPacketEvent.SOURCE_PROXIMITY.equals(event.getSource())) return;
            UUID id = source.getPlayer().getUuid();
            UUID listener = target.getPlayer().getUuid();
            var packet = event.getPacket();
            if (id.equals(listener) || !id.equals(packet.getEntityUuid())) return;
            Recording rec = lookup.find(listener, id, false);
            if (rec != null) rec.voice(id, packet.getOpusEncodedData(), false, packet.isWhispering(),
                    packet.getDistance(), factory);
        }, -100);
    }

    private Recording.Decoder decoder(UUID source) {
        OpusDecoder opus = api.createDecoder();
        return new Recording.Decoder() {
            @Override public byte[] decode(byte[] data, boolean group, boolean whisper, float distance) {
                short[] samples = opus.decode(data);
                return Snapshot.bytes(b -> {
                    b.writeUuid(source);
                    b.writeVarInt(samples.length);
                    for (short sample : samples) b.writeShort(sample);
                    b.writeByte(group ? 0 : 2);
                    if (!group) {
                        b.writeBoolean(whisper);
                        b.writeFloat(distance);
                    }
                });
            }
            @Override public void close() { opus.close(); }
        };
    }
}
