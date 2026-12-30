package dev.take;

import java.io.*;
import java.util.*;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/** Server sends a settings snapshot only on an operator's explicit request.
 * Client sends the edited snapshot back. No local client file is involved. */
public record AdminPayload(String data) implements CustomPayload {
    private static final int LIMIT = 24000;
    private static final Id<AdminPayload> ID = new Id<>(Identifier.of("take", "settings_v1"));
    private static final PacketCodec<PacketByteBuf, AdminPayload> CODEC =
            CustomPayload.codecOf((packet, buf) -> buf.writeString(packet.data, LIMIT),
                    buf -> new AdminPayload(buf.readString(LIMIT)));

    @Override public Id<AdminPayload> getId() { return ID; }

    public static <B extends PacketByteBuf> List<Type<? super B, ?>> codecs(List<Type<? super B, ?>> original) {
        List<Type<? super B, ?>> copy = new ArrayList<>(original);
        copy.add(new Type<>(ID, CODEC));
        return copy;
    }

    static AdminPayload encode(Properties settings) throws IOException {
        var known = new Properties();
        for (var key : Policy.DEFAULTS.stringPropertyNames())
            known.setProperty(key, settings.getProperty(key, Policy.DEFAULTS.getProperty(key)));
        Policy.parse(known);
        var text = new StringWriter();
        known.store(text, null);
        if (text.toString().length() > LIMIT) throw new IOException("Configuração muito longa");
        return new AdminPayload(text.toString());
    }

    Properties decode() throws IOException {
        var options = new Properties();
        options.load(new StringReader(data));
        if (!options.keySet().equals(Policy.DEFAULTS.keySet())) throw new IOException("Versões incompatíveis");
        Policy.parse(options);
        return options;
    }

    private static final java.util.concurrent.ConcurrentMap<UUID, Long> LAST_SAVE =
            new java.util.concurrent.ConcurrentHashMap<>();

    static int open(ServerPlayerEntity player) {
        if (player == null || !Take.operator(player)) return 0;
        var server = player.getServerWorld().getServer();
        UUID id = player.getUuid();
        Thread.startVirtualThread(() -> {
            try {
                AdminPayload payload = encode(Policy.read(Take.SETTINGS));
                server.execute(() -> {
                    var target = server.getPlayerManager().getPlayer(id);
                    if (target != null && Take.operator(target))
                        target.networkHandler.sendPacket(new CustomPayloadS2CPacket(payload));
                });
            } catch (Exception ex) {
                Take.LOG.warn("Take settings", ex);
                server.execute(() -> {
                    var target = server.getPlayerManager().getPlayer(id);
                    if (target != null) target.sendMessage(Text.translatable("take.settings.open_error"), false);
                });
            }
        });
        return 1;
    }

    public void save(ServerPlayerEntity player) {
        if (player == null) return;
        var server = player.getServerWorld().getServer();
        if (!server.isOnThread() || !Take.operator(player) ||
                server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
        UUID id = player.getUuid();
        long now = System.nanoTime();
        Long prev = LAST_SAVE.get(id);
        if (prev != null && now - prev < 1_000_000_000L) return;
        LAST_SAVE.put(id, now);
        Properties decoded;
        try { decoded = decode(); }
        catch (Exception ex) {
            player.sendMessage(Text.translatable("take.settings.save_error"), false);
            Take.LOG.warn("Take settings", ex);
            return;
        }
        Thread.startVirtualThread(() -> {
            try {
                var updated = Policy.read(Take.SETTINGS);
                updated.putAll(decoded);
                Policy.save(Take.SETTINGS, updated);
                Policy parsed = Policy.parse(updated);
                server.execute(() -> {
                    Take.applyPolicy(server, parsed);
                    var target = server.getPlayerManager().getPlayer(id);
                    if (target != null) target.sendMessage(Text.translatable("take.settings.saved"), false);
                });
            } catch (Exception ex) {
                Take.LOG.warn("Take settings", ex);
                server.execute(() -> {
                    var target = server.getPlayerManager().getPlayer(id);
                    if (target != null) target.sendMessage(Text.translatable("take.settings.save_error"), false);
                });
            }
        });
    }
}
