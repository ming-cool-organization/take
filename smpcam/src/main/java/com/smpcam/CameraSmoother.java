package com.smpcam;

import net.minecraft.entity.Entity;
import net.minecraft.util.math.MathHelper;

/**
 * Smooths the distant-shot camera rotation. Time is measured in game ticks of the
 * followed entity (age + tickDelta), so it behaves the same live and when the
 * Replay Mod renders slower or faster than real time.
 */
public final class CameraSmoother {
    private static boolean initialized;
    private static int entityId;
    private static double lastTime;
    private static float yaw;
    private static float pitch;

    private CameraSmoother() {}

    public static void reset() {
        initialized = false;
    }

    public static float[] apply(Entity entity, float tickDelta, float targetYaw, float targetPitch, SmpCamConfig cfg) {
        float wantedPitch = cfg.distantLockPitch ? cfg.distantPitch : targetPitch;

        if (!cfg.distantSmoothing || entity == null) {
            initialized = false;
            return new float[]{targetYaw, wantedPitch};
        }

        double time = entity.age + tickDelta;
        double dt = time - lastTime;

        // Start over on first use, after switching player, or after a jump in time (replay seek).
        if (!initialized || entity.getId() != entityId || dt < 0 || dt > 40) {
            initialized = true;
            entityId = entity.getId();
            lastTime = time;
            yaw = targetYaw;
            pitch = wantedPitch;
            return new float[]{yaw, pitch};
        }

        lastTime = time;
        float alpha = (float) (1.0 - Math.pow(1.0 - cfg.smoothingStrength, dt));
        yaw += MathHelper.wrapDegrees(targetYaw - yaw) * alpha;
        pitch += (wantedPitch - pitch) * alpha;
        return new float[]{yaw, pitch};
    }
}
