package net.fabricmc.fabric.api.networking.v1;

import dev.horizonjvm.core.NativeBridge;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * In-JVM Fabric ServerPlayNetworking loopback bridge.
 * Delivers S2C payloads directly to ClientPlayNetworking receivers and receives
 * C2S payloads directly from ClientPlayNetworking.send().
 */
public final class ServerPlayNetworking {
    private static final Map<Identifier, PlayPayloadHandler<?>> RECEIVERS = new ConcurrentHashMap<>();
    private static final java.util.Queue<CustomPacketPayload> PENDING_C2S = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static volatile Supplier<MinecraftServer> serverSupplier;
    private static volatile Supplier<ServerPlayer> activePlayerSupplier;
    private static volatile Runnable postDeliverCallback;

    private ServerPlayNetworking() {}

    public static void bindLoopbackSuppliers(
        Supplier<MinecraftServer> serverSup,
        Supplier<ServerPlayer> playerSup
    ) {
        serverSupplier = serverSup;
        activePlayerSupplier = playerSup;
    }

    public static void setPostDeliverCallback(Runnable callback) {
        postDeliverCallback = callback;
    }

    public interface Context {
        MinecraftServer server();
        ServerPlayer player();
        PacketSender responseSender();
    }

    @FunctionalInterface
    public interface PlayPayloadHandler<T extends CustomPacketPayload> {
        void receive(T payload, Context context);
    }

    public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(
        CustomPacketPayload.Type<T> type,
        PlayPayloadHandler<T> handler
    ) {
        NativeBridge.logInfo("[ServerPlayNetworking] Registered C2S receiver: " + type.id());
        return RECEIVERS.put(type.id(), handler) == null;
    }

    public static boolean unregisterGlobalReceiver(Identifier id) {
        return RECEIVERS.remove(id) != null;
    }

    public static void send(ServerPlayer player, CustomPacketPayload payload) {
        if (payload == null) return;
        NativeBridge.logInfo("[ServerPlayNetworking] S2C payload " + payload.type().id() + " -> player " + (player != null ? player.getUUID() : "null"));
        ClientPlayNetworking.deliverFromServer(payload);
    }

    public static void deliverFromClient(CustomPacketPayload payload) {
        if (payload == null) return;
        if (NativeBridge.isNativeConnected()) {
            // In live Horizon, client input runs on the Client thread (no ServerFrameGuard!).
            // Enqueue so the Server thread drains & executes with live ServerHost access next tick (<50ms).
            PENDING_C2S.add(payload);
            return;
        }
        deliverNow(payload);
    }

    public static void drainPendingClientPackets() {
        CustomPacketPayload p;
        while ((p = PENDING_C2S.poll()) != null) {
            deliverNow(p);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void deliverNow(CustomPacketPayload payload) {
        if (payload == null) return;
        Identifier id = payload.type().id();
        PlayPayloadHandler handler = RECEIVERS.get(id);
        if (handler == null) {
            NativeBridge.logWarn("[ServerPlayNetworking] No C2S receiver registered for " + id);
            return;
        }
        try {
            MinecraftServer srv = serverSupplier != null ? serverSupplier.get() : null;
            ServerPlayer sp = activePlayerSupplier != null ? activePlayerSupplier.get() : null;
            PacketSender replySender = new PacketSender() {
                @Override
                public void sendPacket(CustomPacketPayload reply) {
                    ServerPlayNetworking.send(sp, reply);
                }
            };
            Context ctx = new Context() {
                @Override public MinecraftServer server() { return srv; }
                @Override public ServerPlayer player() { return sp; }
                @Override public PacketSender responseSender() { return replySender; }
            };
            handler.receive(payload, ctx);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[ServerPlayNetworking] C2S handler error for " + id + ": " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        } finally {
            Runnable cb = postDeliverCallback;
            if (cb != null) {
                try {
                    cb.run();
                } catch (Throwable ignored) {}
            }
        }
    }

    public static boolean canSend(ServerPlayer player, Identifier channelName) {
        return true;
    }

    public static boolean canSend(ServerPlayer player, CustomPacketPayload.Type<?> type) {
        return true;
    }

    public static Map<Identifier, PlayPayloadHandler<?>> receivers() {
        return RECEIVERS;
    }
}
