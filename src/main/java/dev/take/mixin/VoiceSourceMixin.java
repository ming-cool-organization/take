package dev.take.mixin;

import dev.take.VoiceSources;
import net.minecraft.client.sound.Source;
import net.minecraft.client.sound.StaticSound;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Source.class)
abstract class VoiceSourceMixin {
    @Shadow @Final private int pointer;
    @Shadow public abstract void setRelative(boolean relative);

    @Inject(method = "setBuffer", at = @At("RETURN"))
    private void take$bind(StaticSound buffer, CallbackInfo ci) {
        if (VoiceSources.bind(pointer, buffer)) setRelative(true);
    }

    @Inject(method = {"setStream", "close"}, at = @At("HEAD"))
    private void take$release(CallbackInfo ci) { VoiceSources.bind(pointer, null); }
}
