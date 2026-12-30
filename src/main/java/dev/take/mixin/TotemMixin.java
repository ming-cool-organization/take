package dev.take.mixin;

import dev.take.TakeAPI;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LivingEntity.class)
abstract class TotemMixin {
    @Inject(method = "tryUseTotem", at = @At("RETURN"))
    private void take$totem(DamageSource source, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && (Object) this instanceof ServerPlayerEntity player) {
            TakeAPI.event(player, "totem", player.getGameProfile().getName());
        }
    }
}
