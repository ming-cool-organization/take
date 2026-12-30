package dev.take;

import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.network.state.PlayStateFactories;
import net.minecraft.registry.DynamicRegistryManager;
import dev.take.mixin.MovementAccess;

/** The integrated host uses a local channel without Minecraft's packet encoder. */
final class LocalCapture extends ChannelOutboundHandlerAdapter {
    private final net.minecraft.network.NetworkState<ClientPlayPacketListener> state;

    LocalCapture(DynamicRegistryManager registries) {
        state = PlayStateFactories.S2C.bind(RegistryByteBuf.makeFactory(registries));
    }

    @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
        if (message instanceof BundleS2CPacket bundle) {
            for (var packet : bundle.getPackets()) safeCapture(ctx, packet);
        } else if (message instanceof Packet<?> packet) {
            safeCapture(ctx, packet);
        }
        ctx.write(message, promise);
    }

    private void safeCapture(ChannelHandlerContext ctx, Packet<?> packet) {
        try {
            capture(ctx, packet);
        } catch (RuntimeException ex) {
            Recording rec = ctx.channel().attr(Take.KEY).get();
            if (rec != null) rec.stop("local encoding error");
            Take.LOG.error("Local replay capture failed", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private void capture(ChannelHandlerContext ctx, Packet<?> packet) {
        Channel channel = ctx.channel();
        Recording rec = channel.attr(Take.KEY).get();
        if (rec == null || !rec.active()) {
            Take.observe(channel, packet);
            return;
        }
        if (packet instanceof MovementAccess ||
                packet instanceof UnloadChunkS2CPacket) {
            Take.captured(channel, packet, null);
            return;
        }
        if (!Take.allowed(packet)) {
            Take.observe(channel, packet);
            return;
        }
        ByteBuf bytes = ctx.alloc().buffer();
        try {
            long start = Costs.start();
            state.codec().encode(bytes, (Packet<? super ClientPlayPacketListener>) packet);
            Costs.SERIALIZE.end(start, bytes.readableBytes());
            Take.captured(channel, packet, bytes);
        } finally { bytes.release(); }
    }
}
