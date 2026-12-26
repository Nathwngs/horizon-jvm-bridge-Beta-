package net.fabricmc.fabric.api.event.registry;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.Identifier;

public interface FabricRegistry {
    Map<Identifier, Identifier> ALIASES = new ConcurrentHashMap<>();

    default void addAlias(Identifier oldId, Identifier newId) {
        if (oldId != null && newId != null) {
            ALIASES.put(oldId, newId);
            dev.horizonjvm.hollow.HorizonHollowHooks.registryAddAlias(this, oldId, newId);
        }
    }
}
