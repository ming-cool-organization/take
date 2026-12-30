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
        if (!result.getReturnValueZ() || amount <= 0.0f) return;
        var victim = (ServerPlayerEntity)(Object)this;
        float hp = victim.getHealth();
        if (hp > 0.0f && hp <= 4.0f)
            TakeAPI.event(victim, "low_hp", String.format(java.util.Locale.ROOT, "%.1f HP", hp));
        if (!(source.getAttacker() instanceof ServerPlayerEntity attacker) || attacker == victim) return;
        TakeAPI.event(victim, "combat", attacker.getGameProfile().getName());
        TakeAPI.event(attacker, "combat", victim.getGameProfile().getName());
    }

    @Inject(method = "onDeath", at = @At("TAIL"))
    private void take$death(DamageSource source, CallbackInfo info) {
        var victim = (ServerPlayerEntity)(Object)this;
        TakeAPI.event(victim, "death", victim.getGameProfile().getName());
        Entity killer = source.getAttacker();
        if (!(killer instanceof ServerPlayerEntity)) killer = victim.getPrimeAdversary();
        if (killer instanceof ServerPlayerEntity attacker && attacker != victim)
            TakeAPI.event(attacker, "kill", victim.getGameProfile().getName());
    }

    @Inject(method = "updateKilledAdvancementCriterion", at = @At("HEAD"))
    private void take$boss(Entity entity, int score, DamageSource source, CallbackInfo info) {
        if (entity instanceof EnderDragonEntity || entity instanceof WitherEntity)
            TakeAPI.event((ServerPlayerEntity)(Object)this, "rare", entity.getType().getTranslationKey());
    }
}
