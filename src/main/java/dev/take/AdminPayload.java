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

    static int open(ServerPlayerEntity player) {
        if (player == null || !Take.operator(player)) return 0;
        try {
            player.networkHandler.sendPacket(new CustomPayloadS2CPacket(encode(Policy.read(Take.SETTINGS))));
            return 1;
        } catch (Exception ex) {
            player.sendMessage(Text.literal("[Take] Erro ao abrir configurações"), false);
            Take.LOG.warn("Take settings", ex);
            return 0;
        }
    }

    public void save(ServerPlayerEntity player) {
        var server = player.getServerWorld().getServer();
        if (!server.isOnThread() || !Take.operator(player) ||
                server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
        try {
            var updated = Policy.read(Take.SETTINGS);
            updated.putAll(decode());
            Take.updateSettings(server, updated);
            player.sendMessage(Text.literal("[Take] Salvo no servidor. Regras para novas sessões, compressão no reinício."), false);
        } catch (Exception ex) {
            player.sendMessage(Text.literal("[Take] Não foi possível aplicar as configurações."), false);
            Take.LOG.warn("Take settings", ex);
        }
    }
}
