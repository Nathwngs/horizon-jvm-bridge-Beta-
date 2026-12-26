package net.fabricmc.fabric.api.entity.event.v1;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;

public final class ServerLivingEntityEvents {
    private ServerLivingEntityEvents() {}

    public static final Event<AllowDeath> ALLOW_DEATH = EventFactory.createArrayBacked(
        AllowDeath.class,
        callbacks -> (entity, damageSource, damageAmount) -> {
            for (AllowDeath cb : callbacks) {
                if (!cb.allowDeath(entity, damageSource, damageAmount)) return false;
            }
            return true;
        }
    );

    public static final Event<AfterDeath> AFTER_DEATH = EventFactory.createArrayBacked(
        AfterDeath.class,
        callbacks -> (entity, damageSource) -> {
            for (AfterDeath cb : callbacks) cb.afterDeath(entity, damageSource);
        }
    );

    public static final Event<AllowDamage> ALLOW_DAMAGE = EventFactory.createArrayBacked(
        AllowDamage.class,
        callbacks -> (entity, source, amount) -> {
            for (AllowDamage cb : callbacks) {
                if (!cb.allowDamage(entity, source, amount)) return false;
            }
            return true;
        }
    );

    @FunctionalInterface
    public interface AllowDeath {
        boolean allowDeath(LivingEntity entity, DamageSource damageSource, float damageAmount);
    }

    @FunctionalInterface
    public interface AfterDeath {
        void afterDeath(LivingEntity entity, DamageSource damageSource);
    }

    @FunctionalInterface
    public interface AllowDamage {
        boolean allowDamage(LivingEntity entity, DamageSource source, float amount);
    }
}
