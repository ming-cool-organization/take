package dev.take.mixin;

import dev.take.VoiceSources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.sonicether.soundphysics.SoundPhysics", remap = false)
abstract class VoicePhysicsMixin {
    // Editor tracks are not world sounds. Sound Physics otherwise raycasts to (0,0,0).
    @Inject(method = "onPlaySound(DDDI)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void take$dryVoice(double x, double y, double z, int source, CallbackInfo ci) {
        if (VoiceSources.voice(source)) ci.cancel();
    }
}
