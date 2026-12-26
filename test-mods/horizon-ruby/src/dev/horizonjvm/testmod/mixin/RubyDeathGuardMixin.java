package dev.horizonjvm.testmod.mixin;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntity.class)
public abstract class RubyDeathGuardMixin {
    @Inject(method = "die", at = @At("HEAD"), cancellable = true)
    private void horizonRuby$onDie(DamageSource source, CallbackInfo ci) {
        System.out.println("[RubyDeathGuardMixin] Intercepted LivingEntity.die via Mixin -> Horizon hook!");
    }
}
