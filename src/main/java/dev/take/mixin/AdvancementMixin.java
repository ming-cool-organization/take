package dev.take.mixin;

import dev.take.TakeAPI;
import net.minecraft.advancement.AdvancementEntry;
import net.minecraft.advancement.AdvancementFrame;
import net.minecraft.advancement.PlayerAdvancementTracker;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerAdvancementTracker.class)
abstract class AdvancementMixin {
    @Shadow private ServerPlayerEntity owner;

    @Inject(method = "grantCriterion", at = @At("RETURN"))
    private void take$advancement(AdvancementEntry advancement, String criterionName, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() || owner == null) return;
        var display = advancement.value().display().orElse(null);
        if (display == null || !display.shouldAnnounceToChat()) return;
        var progress = ((PlayerAdvancementTracker) (Object) this).getProgress(advancement);
        if (!progress.isDone()) return;
        if (display.getFrame() == AdvancementFrame.CHALLENGE || display.getFrame() == AdvancementFrame.GOAL) {
            TakeAPI.event(owner, "advancement", display.getTitle().getString());
        }
    }
}
