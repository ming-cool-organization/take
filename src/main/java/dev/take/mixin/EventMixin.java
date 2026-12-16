package dev.take.mixin;

import dev.take.TakeAPI;
import net.minecraft.entity.Entity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.boss.WitherEntity;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;

@Mixin(ServerPlayerEntity.class)
abstract class EventMixin {
    @Inject(method = "damage", at = @At("RETURN"))
    private void take$combat(DamageSource source, float amount, CallbackInfoReturnable<Boolean> result) {
        if (!result.getReturnValueZ() || !(source.getAttacker() instanceof ServerPlayerEntity attacker)) return;
        var victim = (ServerPlayerEntity)(Object)this;
        if (attacker == victim) return;
        TakeAPI.event(victim, "combat", attacker.getGameProfile().getName());
        TakeAPI.event(attacker, "combat", victim.getGameProfile().getName());
    }

    @Inject(method = "onDeath", at = @At("HEAD"))
    private void take$death(DamageSource source, CallbackInfo info) {
        var victim = (ServerPlayerEntity)(Object)this;
        TakeAPI.event(victim, "death", victim.getGameProfile().getName());
        if (source.getAttacker() instanceof ServerPlayerEntity attacker && attacker != victim)
            TakeAPI.event(attacker, "kill", victim.getGameProfile().getName());
    }

    @Inject(method = "updateKilledAdvancementCriterion", at = @At("HEAD"))
    private void take$boss(Entity entity, int score, DamageSource source, CallbackInfo info) {
        if (entity instanceof EnderDragonEntity || entity instanceof WitherEntity)
            TakeAPI.event((ServerPlayerEntity)(Object)this, "rare", entity.getType().getTranslationKey());
    }
}
