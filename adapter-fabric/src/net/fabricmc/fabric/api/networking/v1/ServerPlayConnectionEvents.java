package net.fabricmc.fabric.api.networking.v1;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

public final class ServerPlayConnectionEvents {
    private ServerPlayConnectionEvents() {}

    public static final Event<Init> INIT = EventFactory.createArrayBacked(
        Init.class,
        callbacks -> (handler, server) -> {
            for (Init cb : callbacks) cb.onPlayInit(handler, server);
        }
    );

    public static final Event<Join> JOIN = EventFactory.createArrayBacked(
        Join.class,
        callbacks -> (handler, sender, server) -> {
            for (Join cb : callbacks) cb.onPlayReady(handler, sender, server);
        }
    );

    public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(
        Disconnect.class,
        callbacks -> (handler, server) -> {
            for (Disconnect cb : callbacks) cb.onPlayDisconnect(handler, server);
        }
    );

    @FunctionalInterface
    public interface Init {
        void onPlayInit(ServerGamePacketListenerImpl handler, MinecraftServer server);
    }

    @FunctionalInterface
    public interface Join {
        void onPlayReady(ServerGamePacketListenerImpl handler, PacketSender sender, MinecraftServer server);
    }

    @FunctionalInterface
    public interface Disconnect {
        void onPlayDisconnect(ServerGamePacketListenerImpl handler, MinecraftServer server);
    }
}
