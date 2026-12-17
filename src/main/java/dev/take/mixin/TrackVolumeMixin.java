package dev.take.mixin;

import com.google.gson.annotations.SerializedName;
import dev.take.TrackVolume;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.state.KeyframeTrack", remap = false)
abstract class TrackVolumeMixin implements TrackVolume.Control {
    // Flashback uses Gson for both saved scenes and copies queued for export.
    @Unique @SerializedName("takeVolume") private Integer take$percent;
    @Unique private transient TrackVolume take$mix;

    @Override public int take$volume() { return TrackVolume.percent(take$percent); }
    @Override public void take$volume(int value) {
        take$percent = value == 100 ? null : TrackVolume.percent(value);
        take$mix = null;
    }

    @Inject(method = "createKeyframeChange", at = @At("RETURN"), cancellable = true, require = 0)
    private void take$adjust(CallbackInfoReturnable<Object> ci) {
        Object change = ci.getReturnValue();
        if (change == null || take$volume() == 100) return;
        if (take$mix == null) take$mix = new TrackVolume();
        ci.setReturnValue(take$mix.adjust(change, take$volume()));
    }
}
