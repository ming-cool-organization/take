package dev.take;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import java.util.UUID;

/** Loaded only by the optional Simple Voice Chat plugin entrypoint. */
public final class Voice implements VoicechatPlugin {
    private VoicechatApi api;

    @Override public String getPluginId() { return "take"; }
    @Override public void initialize(VoicechatApi api) { this.api = api; }

    @Override public void registerEvents(EventRegistration events) {
        events.registerEvent(MicrophonePacketEvent.class, event -> {
            var source = event.getSenderConnection();
            if (event.isCancelled() || source == null || source.isInGroup()) return;
            UUID id = source.getPlayer().getUuid();
            Recording rec = Take.audio(id, id);
            if (rec == null) return;
            var packet = event.getPacket();
            rec.voice(id, packet.getOpusEncodedData(), packet.isWhispering(),
                    (float) api.getVoiceChatDistance(), this::decoder);
        }, -100);
        events.registerEvent(EntitySoundPacketEvent.class, event -> {
            var source = event.getSenderConnection();
            var target = event.getReceiverConnection();
            if (event.isCancelled() || source == null || target == null || source.isInGroup()) return;
            UUID id = source.getPlayer().getUuid();
            UUID listener = target.getPlayer().getUuid();
            var packet = event.getPacket();
            if (id.equals(listener) || !id.equals(packet.getEntityUuid())) return;
            Recording rec = Take.audio(listener, id);
            if (rec != null) rec.voice(id, packet.getOpusEncodedData(), packet.isWhispering(),
                    packet.getDistance(), this::decoder);
        }, -100);
    }

    private Recording.Decoder decoder(UUID source) {
        OpusDecoder opus = api.createDecoder();
        return new Recording.Decoder() {
            @Override public byte[] decode(byte[] data, boolean whisper, float distance) {
                short[] samples = opus.decode(data);
                return Snapshot.bytes(b -> {
                    b.writeUuid(source);
                    b.writeVarInt(samples.length);
                    for (short sample : samples) b.writeShort(sample);
                    b.writeByte(2);
                    b.writeBoolean(whisper);
                    b.writeFloat(distance);
                });
            }
            @Override public void close() { opus.close(); }
        };
    }
}
