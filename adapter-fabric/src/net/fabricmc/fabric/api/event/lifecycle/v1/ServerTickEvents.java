package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

public final class ServerTickEvents {
    private ServerTickEvents() {}

    public static final Event<StartTick> START_SERVER_TICK = EventFactory.createArrayBacked(
        StartTick.class,
        callbacks -> server -> {
            for (StartTick cb : callbacks) cb.onStartTick(server);
        }
    );

    public static final Event<EndTick> END_SERVER_TICK = EventFactory.createArrayBacked(
        EndTick.class,
        callbacks -> server -> {
            for (EndTick cb : callbacks) cb.onEndTick(server);
        }
    );

    public static final Event<StartLevelTick> START_LEVEL_TICK = EventFactory.createArrayBacked(
        StartLevelTick.class,
        callbacks -> level -> {
            for (StartLevelTick cb : callbacks) cb.onStartTick(level);
        }
    );

    public static final Event<EndLevelTick> END_LEVEL_TICK = EventFactory.createArrayBacked(
        EndLevelTick.class,
        callbacks -> level -> {
            for (EndLevelTick cb : callbacks) cb.onEndTick(level);
        }
    );

    // Back-compat aliases for older code referencing StartWorldTick/EndWorldTick
    public static final Event<StartWorldTick> START_WORLD_TICK = EventFactory.createArrayBacked(
        StartWorldTick.class,
        callbacks -> world -> {
            for (StartWorldTick cb : callbacks) cb.onStartTick(world);
        }
    );

    public static final Event<EndWorldTick> END_WORLD_TICK = EventFactory.createArrayBacked(
        EndWorldTick.class,
        callbacks -> world -> {
            for (EndWorldTick cb : callbacks) cb.onEndTick(world);
        }
    );

    @FunctionalInterface
    public interface StartTick {
        void onStartTick(MinecraftServer server);
    }

    @FunctionalInterface
    public interface EndTick {
        void onEndTick(MinecraftServer server);
    }

    @FunctionalInterface
    public interface StartLevelTick {
        void onStartTick(ServerLevel world);
    }

    @FunctionalInterface
    public interface EndLevelTick {
        void onEndTick(ServerLevel world);
    }

    @FunctionalInterface
    public interface StartWorldTick {
        void onStartTick(ServerLevel world);
    }

    @FunctionalInterface
    public interface EndWorldTick {
        void onEndTick(ServerLevel world);
    }
}
