package dev.take;

import com.mojang.datafixers.util.Pair;
import java.util.*;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Hand;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** State which the game normally predicts on the owning client instead of sending back to it. */
final class FirstPerson {
    private final EnumMap<EquipmentSlot, ItemStack> equipment = new EnumMap<>(EquipmentSlot.class);
    private int swing = -1, hurt;
    private boolean swinging;
    private Object world;
    private int entity;
    private Vec3d last, serverPosition, velocity = Vec3d.ZERO;
    private float yaw, pitch;
    private long start;
    private record Look(long time, Vec3d position, float yaw, float pitch) {}
    private final ArrayList<Look> samples = new ArrayList<>();

    // Integrated client render thread. Do not retain client entities on the server.
    synchronized void look(long time, Vec3d position, float yaw, float pitch) {
        if (time <= start) return;
        if (samples.size() == 32) samples.removeFirst();
        samples.add(new Look(time, position, yaw, pitch));
    }

    boolean swingStarted(boolean active, int ticks) {
        boolean begin = active && (!swinging || ticks < swing);
        swing = ticks;
        swinging = active;
        return begin;
    }

    byte[] capture(ServerPlayerEntity player, Recording rec) {
        if (world != player.getWorld() || entity != player.getId()) {
            world = player.getWorld();
            entity = player.getId();
            equipment.clear();
            last = serverPosition = null;
            swinging = false;
            hurt = 0;
        }
        List<Pair<EquipmentSlot, ItemStack>> changed = null;
        for (var slot : EquipmentSlot.values()) {
            var item = player.getEquippedStack(slot);
            var old = equipment.get(slot);
            if (old != null && ItemStack.areEqual(old, item)) continue;
            var copy = item.copy();
            equipment.put(slot, copy);
            if (old != null || !item.isEmpty()) {
                if (changed == null) changed = new ArrayList<>();
                changed.add(Pair.of(slot, copy));
            }
        }
        if (changed != null)
            rec.packet(Snapshot.encode(player, new EntityEquipmentUpdateS2CPacket(entity, changed)), false);
        if (swingStarted(player.handSwinging, player.handSwingTicks)) {
            int hand = player.preferredHand == Hand.OFF_HAND ? EntityAnimationS2CPacket.SWING_OFF_HAND
                    : EntityAnimationS2CPacket.SWING_MAIN_HAND;
            rec.packet(Snapshot.encode(player, new EntityAnimationS2CPacket(player, hand)), false);
        }
        if (player.hurtTime > hurt)
            rec.packet(Snapshot.encode(player, new DamageTiltS2CPacket(player)), false);
        hurt = player.hurtTime;
        // Remote players use horizontal velocity for first-person view bobbing.
        Vec3d now = player.getPos();
        Vec3d delta = serverPosition == null || serverPosition.squaredDistanceTo(now) > 16
                ? Vec3d.ZERO : now.subtract(serverPosition);
        serverPosition = now;
        if (!velocity.equals(delta)) {
            rec.packet(Snapshot.encode(player, new EntityVelocityUpdateS2CPacket(entity, delta)), false);
            velocity = delta;
        }
        return camera(entity, now, player.getYaw(), player.getPitch(), System.nanoTime());
    }

    // Flashback interpolates uniformly spaced poses. Resample real frame times to at most
    // six intervals per tick. Remote perspectives use the two authoritative tick poses.
    synchronized byte[] camera(int id, Vec3d serverPos, float serverYaw, float serverPitch, long end) {
        Look latest = samples.isEmpty() ? null : samples.getLast();
        // Keep first-person frames aligned with the rendered client, but never interpolate
        // stale client samples across a dimension change or teleport.
        if (latest != null && latest.position.squaredDistanceTo(serverPos) > 16) {
            samples.clear();
            latest = null;
        }
        Vec3d now = latest == null ? serverPos : latest.position;
        float y = latest == null ? serverYaw : latest.yaw;
        float p = latest == null ? serverPitch : latest.pitch;
        if (latest != null) end = latest.time;
        final long duration = end - start;
        boolean cut = last == null || last.squaredDistanceTo(now) > 16 || end <= start;
        boolean moving = cut || !now.equals(last) || y != yaw || p != pitch;
        if (!moving) for (Look sample : samples)
            if (!sample.position.equals(now) || sample.yaw != y || sample.pitch != p) { moving = true; break; }
        int intervals = cut ? 1 : Math.clamp(samples.size(), 1, 6);
        byte[] data = moving ? Snapshot.bytes(b -> {
            b.writeVarInt(id);
            b.writeVarInt(intervals + 1);
            int index = 0;
            Look a = new Look(start, last, yaw, pitch);
            for (int i = 0; i <= intervals; i++) {
                double fraction = (double)i / intervals;
                long time = start + (long)(duration * fraction);
                while (index < samples.size() && samples.get(index).time <= time)
                    a = samples.get(index++);
                Look z = index < samples.size() ? samples.get(index) : new Look(start + duration, now, y, p);
                float f = z.time <= a.time ? 1 : (float)(time - a.time) / (z.time - a.time);
                b.writeVec3d(cut ? now : a.position.lerp(z.position, f));
                b.writeFloat(cut ? y : MathHelper.lerpAngleDegrees(f, a.yaw, z.yaw));
                b.writeFloat(cut ? p : MathHelper.lerp(f, a.pitch, z.pitch));
            }
        }) : null;
        samples.clear();
        start = end;
        last = now;
        yaw = y;
        pitch = p;
        return data;
    }
}
