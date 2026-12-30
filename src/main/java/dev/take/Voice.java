package dev.take;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import java.util.*;
import java.util.concurrent.*;

/** Loaded only by the optional Simple Voice Chat plugin entrypoint. */
public final class Voice implements VoicechatPlugin {
    private static final double LOUD_RMS = 18000.0;
    private static final long LOUD_COOLDOWN_NS = 5_000_000_000L;
    private static final UUID UNKNOWN_SPEAKER = new UUID(0L, 0L);

    private volatile VoicechatApi api;
    interface Lookup { Recording find(UUID listener, UUID speaker, boolean group); }
    private final Lookup lookup;
    private final Recording.Factory factory = this::decoder;
    private final ConcurrentMap<UUID, SharedDecoder> shared = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> lastLoud = new ConcurrentHashMap<>();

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
            float dist = (float) api.getVoiceChatDistance();
            if (!group && packet.isWhispering()) dist *= 0.25f;
            deliver(rec, id, packet.getOpusEncodedData(), group, packet.isWhispering(), dist, true);
        }, -100);
        // Group packets are sent once per actual recipient, including password-protected groups.
        // Server-side plugin broadcasts (with no player sender connection) are also captured.
        events.registerEvent(StaticSoundPacketEvent.class, event -> {
            if (event.isCancelled()) return;
            var target = event.getReceiverConnection();
            if (target == null) return;
            var source = event.getSenderConnection();
            var packet = event.getPacket();
            if (SoundPacketEvent.SOURCE_GROUP.equals(event.getSource())) {
                if (source == null) return;
                var from = source.getGroup();
                var to = target.getGroup();
                if (from == null || to == null || !from.getId().equals(to.getId())) return;
                UUID id = source.getPlayer().getUuid();
                UUID listener = target.getPlayer().getUuid();
                if (id.equals(listener) || !id.equals(packet.getSender())) return;
                Recording rec = lookup.find(listener, id, true);
                if (rec != null) deliver(rec, id, packet.getOpusEncodedData(), true, false, 0, false);
            } else if (SoundPacketEvent.SOURCE_PLUGIN.equals(event.getSource()) && source == null) {
                UUID id = packet.getSender() != null ? packet.getSender() : UNKNOWN_SPEAKER;
                UUID listener = target.getPlayer().getUuid();
                Recording rec = lookup.find(listener, id, true);
                if (rec != null) deliver(rec, id, packet.getOpusEncodedData(), true, false, 0, false);
            }
        }, -100);
        events.registerEvent(EntitySoundPacketEvent.class, event -> {
            var source = event.getSenderConnection();
            var target = event.getReceiverConnection();
            if (event.isCancelled() || source == null || target == null
                    || !SoundPacketEvent.SOURCE_PROXIMITY.equals(event.getSource())) return;
            UUID id = source.getPlayer().getUuid();
            UUID listener = target.getPlayer().getUuid();
            var packet = event.getPacket();
            if (id.equals(listener) || !id.equals(packet.getEntityUuid())) return;
            Recording rec = lookup.find(listener, id, false);
            if (rec != null) deliver(rec, id, packet.getOpusEncodedData(), false, packet.isWhispering(),
                    packet.getDistance(), false);
        }, -100);
        events.registerEvent(LocationalSoundPacketEvent.class, event -> {
            var target = event.getReceiverConnection();
            if (event.isCancelled() || target == null) return;
            var packet = event.getPacket();
            UUID id = packet.getSender() != null ? packet.getSender() : UNKNOWN_SPEAKER;
            UUID listener = target.getPlayer().getUuid();
            Recording rec = lookup.find(listener, id, false);
            if (rec != null) deliver(rec, id, packet.getOpusEncodedData(), false, false,
                    packet.getDistance(), false);
        }, -100);
    }

    private void deliver(Recording rec, UUID speaker, byte[] opus, boolean group, boolean whisper,
                         float distance, boolean checkLoud) {
        if (opus == null || opus.length > 4096) return;
        VoicechatApi currentApi = this.api;
        if (currentApi == null) return;
        if (opus.length == 0) {
            SharedDecoder dec = shared.get(speaker);
            if (dec != null) dec.reset();
            rec.voice(speaker, opus, group, whisper, distance, factory);
            return;
        }
        // Shared Opus decode across all simultaneous SMP recorders listening to the same speaker.
        if (shared.size() < 128 || shared.containsKey(speaker)) {
            try {
                SharedDecoder dec = shared.computeIfAbsent(speaker, k -> new SharedDecoder(currentApi.createDecoder()));
                byte[] encoded = dec.encode(speaker, opus, group, whisper, distance, checkLoud ? rec : null);
                if (encoded != null) {
                    rec.voiceEncoded(encoded);
                    return;
                }
                return;
            } catch (RuntimeException | LinkageError ex) {
                SharedDecoder bad = shared.remove(speaker);
                if (bad != null) bad.close();
            }
        }
        rec.voice(speaker, opus, group, whisper, distance, factory);
    }

    private void checkLoudPeak(Recording rec, UUID speaker, short[] samples) {
        if (rec == null || samples.length == 0) return;
        Policy p = rec.policy;
        if (p == null || !p.triggers().contains("loud")) return;
        double sum = 0;
        for (short s : samples) sum += (double) s * s;
        double rms = Math.sqrt(sum / samples.length);
        if (rms < LOUD_RMS) return;
        long now = System.nanoTime();
        Long prev = lastLoud.get(speaker);
        if (prev == null || now - prev >= LOUD_COOLDOWN_NS) {
            lastLoud.put(speaker, now);
            Take.signal(rec, "loud", "Voice peak");
        }
    }

    private static byte[] serialize(UUID source, short[] samples, boolean group, boolean whisper, float distance) {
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

    private final class SharedDecoder {
        private final OpusDecoder opus;
        private byte[] lastOpus;
        private short[] lastSamples;
        private byte[] lastEncoded;
        private boolean lastGroup, lastWhisper;
        private float lastDistance;

        SharedDecoder(OpusDecoder opus) { this.opus = opus; }

        synchronized void reset() {
            lastOpus = null;
            lastSamples = null;
            lastEncoded = null;
            try { opus.resetState(); } catch (RuntimeException | LinkageError ignored) {}
        }

        synchronized byte[] encode(UUID speaker, byte[] data, boolean group, boolean whisper,
                                   float distance, Recording loudTarget) {
            short[] samples;
            if (lastOpus != null && Arrays.equals(lastOpus, data) && lastSamples != null) {
                samples = lastSamples;
                if (lastEncoded != null && lastGroup == group && lastWhisper == whisper
                        && Float.compare(lastDistance, distance) == 0) {
                    return lastEncoded;
                }
            } else {
                long start = Costs.start();
                samples = opus.decode(data);
                if (samples == null || samples.length == 0) return null;
                Costs.AUDIO.end(start, samples.length * 2L);
                lastOpus = data.clone();
                lastSamples = samples;
                lastEncoded = null;
                if (loudTarget != null) checkLoudPeak(loudTarget, speaker, samples);
            }
            byte[] encoded = serialize(speaker, samples, group, whisper, distance);
            lastEncoded = encoded;
            lastGroup = group;
            lastWhisper = whisper;
            lastDistance = distance;
            return encoded;
        }

        synchronized void close() {
            try { opus.close(); } catch (RuntimeException | LinkageError ignored) {}
        }
    }

    private Recording.Decoder decoder(UUID source) {
        OpusDecoder opus = api.createDecoder();
        return new Recording.Decoder() {
            @Override public byte[] decode(byte[] data, boolean group, boolean whisper, float distance) {
                short[] samples = opus.decode(data);
                if (samples == null || samples.length == 0) return null;
                return serialize(source, samples, group, whisper, distance);
            }
            @Override public void reset() { opus.resetState(); }
            @Override public void close() { opus.close(); }
        };
    }
}
