package dev.take.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import dev.take.MarkerIcons;
import dev.take.TrackVolume;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "com.moulberry.flashback.editor.ui.windows.TimelineWindow", remap = false)
abstract class TimelineMixin {
    @WrapOperation(method = "renderKeyframeElements", require = 0, at = @At(value = "FIELD", ordinal = 0,
            opcode = Opcodes.GETFIELD, target = "Lcom/moulberry/flashback/state/KeyframeTrack;customName:Ljava/lang/String;"))
    private static String take$track(@Coerce Object track, Operation<String> original,
                                     @Share("track") LocalRef<Object> current) {
        current.set(track);
        return original.call(track);
    }

    @Inject(method = "renderKeyframeElements", require = 0, at = @At(value = "INVOKE", ordinal = 0,
            target = "Limgui/moulberry90/ImGui;invisibleButton(Ljava/lang/String;FF)Z"))
    private static void take$volume(CallbackInfo ci, @Share("track") LocalRef<Object> current) {
        Object track = current.get();
        current.set(null);
        if (track instanceof TrackVolume.Control control) TrackVolume.button(control);
    }

    @WrapOperation(method = "renderInner", require = 0, at = @At(value = "INVOKE",
            target = "Lcom/moulberry/flashback/record/ReplayMarker;colour()I"))
    private static int take$remember(@Coerce Object marker, Operation<Integer> original,
                                     @Share("marker") LocalRef<Object> current) {
        current.set(marker);
        return original.call(marker);
    }

    @WrapOperation(method = "renderInner", require = 0, at = @At(value = "INVOKE", ordinal = 0,
            target = "Limgui/moulberry90/ImDrawList;addCircleFilled(FFFI)V"))
    private static void take$icon(@Coerce Object list, float x, float y, float radius, int color,
                                  Operation<Void> original, @Coerce Object server, @Coerce Object metadata,
                                  @Share("marker") LocalRef<Object> current) {
        Object marker = current.get();
        current.set(null);
        if (!MarkerIcons.draw(metadata, marker, list, x, y, radius, color))
            original.call(list, x, y, radius, color);
    }
}
