package com.smpcam.mixin;

import com.smpcam.CameraMode;
import com.smpcam.CameraSmoother;
import com.smpcam.SmpCamClient;
import net.minecraft.client.render.Camera;
import net.minecraft.entity.Entity;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

@Mixin(Camera.class)
public abstract class CameraMixin {
    @Unique private Entity smpcam$entity;
    @Unique private float smpcam$tickDelta;
    /** True for the third-person back view, the one SMP Cam controls. */
    @Unique private boolean smpcam$backView;

    @Inject(method = "update", at = @At("HEAD"))
    private void smpcam$captureArgs(BlockView area, Entity focusedEntity, boolean thirdPerson,
                                    boolean inverseView, float tickDelta, CallbackInfo ci) {
        this.smpcam$entity = focusedEntity;
        this.smpcam$tickDelta = tickDelta;
        this.smpcam$backView = thirdPerson && !inverseView;
    }

    /** Distant shot: smooth (and optionally lock) the camera rotation. */
    @ModifyArgs(method = "update", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/render/Camera;setRotation(FF)V", ordinal = 0))
    private void smpcam$rotation(Args args) {
        if (!this.smpcam$backView || SmpCamClient.mode != CameraMode.DISTANT) {
            CameraSmoother.reset();
            return;
        }
        float[] rot = CameraSmoother.apply(this.smpcam$entity, this.smpcam$tickDelta,
                args.get(0), args.get(1), SmpCamClient.config);
        args.set(0, rot[0]);
        args.set(1, rot[1]);
    }

    /** Third person and distant shot: replace vanilla's 4-block distance (kept scaled by entity size). */
    @ModifyArg(method = "update", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/render/Camera;clipToSpace(F)F"), index = 0)
    private float smpcam$distance(float original) {
        if (!this.smpcam$backView) return original;
        float scale = original / 4.0f;
        return SmpCamClient.currentDistance() * scale;
    }
}
