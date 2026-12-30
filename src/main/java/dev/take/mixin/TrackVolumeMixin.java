package dev.take.mixin;

import com.google.gson.annotations.SerializedName;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.take.TrackVolume;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.state.KeyframeTrack", remap = false)
abstract class TrackVolumeMixin implements TrackVolume.Control {
    // Flashback uses Gson for both saved scenes and copies queued for export.
    @Unique @SerializedName("takeVolume") private volatile Integer take$percent;
    @Unique @SerializedName("takeMuted") private volatile Boolean take$muted;
    @Unique private transient volatile TrackVolume take$mix;

    @Override public int take$volume() { return TrackVolume.percent(take$percent); }
    @Override public void take$volume(int value) {
        take$percent = value == 100 ? null : TrackVolume.percent(value);
    }

    @Override public boolean take$muted() { return Boolean.TRUE.equals(take$muted); }
    @Override public void take$muted(boolean value) { take$muted = value ? Boolean.TRUE : null; }

    @ModifyReturnValue(method = "createKeyframeChange", at = @At("RETURN"), require = 0)
    private Object take$adjust(Object change) {
        if (change == null) return null;
        int effective = TrackVolume.effectiveVolume(this);
        if (effective == 100) return change;
        TrackVolume mix = take$mix;
        if (mix == null) {
            mix = new TrackVolume();
            take$mix = mix;
        }
        return mix.adjust(change, effective);
    }
}
