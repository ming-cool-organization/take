package dev.take;

import java.util.UUID;
import net.minecraft.server.network.ServerPlayerEntity;

/** Call start/stop on the Minecraft server thread. Status and markers may be used from workers. */
public final class TakeAPI {
    private TakeAPI() {}
    public enum Status { OFF, BUFFERING, RECORDING, STOPPING, FAILED }

    public static boolean startRecording(ServerPlayerEntity player) {
        requireServer(player);
        var rec = Take.recording(player.getUuid());
        if (rec != null && rec.smart && rec.active()) {
            rec.smart = false;
            return addMarker(player, "Start");
        }
        return Take.beginPlayer(player);
    }

    public static boolean stopRecording(ServerPlayerEntity player) {
        requireServer(player);
        var rec = Take.recording(player.getUuid());
        if (rec == null || !rec.active()) return false;
        rec.stop(null);
        return true;
    }

    public static boolean addMarker(ServerPlayerEntity player, String label) {
        return event(player, "manual", label);
    }

    public static boolean event(ServerPlayerEntity player, String kind, String label) {
        if (!Policy.EVENTS.contains(kind) || label == null || label.length() > 256) return false;
        var rec = Take.recording(player.getUuid());
        if (rec == null || !rec.ready()) return false;
        Take.signal(rec, kind, label);
        return true;
    }

    public static Status getRecordingStatus(ServerPlayerEntity player) {
        return getRecordingStatus(player.getUuid());
    }

    public static Status getRecordingStatus(UUID player) {
        var rec = Take.recording(player);
        if (rec == null) return Status.OFF;
        if (rec.fault() != null) return Status.FAILED;
        if (!rec.active()) return Status.STOPPING;
        return rec.buffering ? Status.BUFFERING : Status.RECORDING;
    }

    private static void requireServer(ServerPlayerEntity player) {
        if (!player.getServerWorld().getServer().isOnThread()) throw new IllegalStateException("Use server.execute");
    }
}
