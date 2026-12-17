package dev.take.mixin;

import dev.take.FlashbackAudio;
import dev.take.VoiceSources;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.sound.FlashbackAudioBuffer", remap = false)
abstract class VoiceBufferMixin {
    @Inject(method = "load", at = @At("RETURN"), require = 0)
    private static void take$loaded(Path path, CallbackInfoReturnable<Object> ci) {
        if (FlashbackAudio.isVoice(path)) VoiceSources.mark(ci.getReturnValue());
    }

    @Inject(method = "soundBuffer", at = @At("RETURN"), require = 0)
    private void take$buffer(CallbackInfoReturnable<Object> ci) {
        if (VoiceSources.marked(this)) VoiceSources.mark(ci.getReturnValue());
    }

    @Inject(method = "readRaw", at = @At("HEAD"), cancellable = true, require = 0)
    private static void take$voice(Path path, CallbackInfoReturnable<Object> ci) {
        Object raw = FlashbackAudio.voiceBuffer(path);
        if (raw != null) ci.setReturnValue(raw);
    }
}
