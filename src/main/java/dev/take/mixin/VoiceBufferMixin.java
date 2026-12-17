package dev.take.mixin;

import dev.take.FlashbackAudio;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.sound.FlashbackAudioBuffer", remap = false)
abstract class VoiceBufferMixin {
    @Inject(method = "readRaw", at = @At("HEAD"), cancellable = true, require = 0)
    private static void take$voice(Path path, CallbackInfoReturnable<Object> ci) {
        Object raw = FlashbackAudio.voiceBuffer(path);
        if (raw != null) ci.setReturnValue(raw);
    }
}
