package dev.take.mixin;

import dev.take.FlashbackAudio;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.compat.simple_voice_chat.SimpleVoiceChatPlayback", remap = false)
abstract class VoicePlaybackMixin {
    @Inject(method = "play", at = @At("HEAD"), cancellable = true, require = 0)
    private static void take$avoidEcho(CallbackInfo ci) {
        if (FlashbackAudio.replacesVoice()) ci.cancel();
    }
}
