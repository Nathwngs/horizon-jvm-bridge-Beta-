package net.fabricmc.fabric.api.client.networking.v1;

import dev.horizonjvm.core.NativeBridge;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerCommonPacketListener;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * In-JVM Fabric ClientPlayNetworking loopback bridge.
 * Delivers C2S payloads directly to ServerPlayNetworking receivers and receives
 * S2C payloads directly from ServerPlayNetworking.send().
 */
public final class ClientPlayNetworking {
    private static final Map<Identifier, PlayPayloadHandler<?>> RECEIVERS = new ConcurrentHashMap<>();

    private ClientPlayNetworking() {}

    public interface Context {
        Minecraft client();
        LocalPlayer player();
        PacketSender responseSender();
    }

    @FunctionalInterface
    public interface PlayPayloadHandler<T extends CustomPacketPayload> {
        void receive(T payload, Context context);
    }

    private static final PacketSender C2S_SENDER = new PacketSender() {
        @Override
        public void sendPacket(CustomPacketPayload payload) {
            ClientPlayNetworking.send(payload);
        }
    };

    public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(
        CustomPacketPayload.Type<T> type,
        PlayPayloadHandler<T> handler
    ) {
        NativeBridge.logInfo("[ClientPlayNetworking] Registered S2C receiver: " + type.id());
        return RECEIVERS.put(type.id(), handler) == null;
    }

    public static PlayPayloadHandler<?> unregisterGlobalReceiver(Identifier id) {
        return RECEIVERS.remove(id);
    }

    public static Set<Identifier> getGlobalReceivers() {
        return RECEIVERS.keySet();
    }

    public static <T extends CustomPacketPayload> boolean registerReceiver(
        CustomPacketPayload.Type<T> type,
        PlayPayloadHandler<T> handler
    ) {
        return registerGlobalReceiver(type, handler);
    }

    public static PlayPayloadHandler<?> unregisterReceiver(Identifier id) {
        return unregisterGlobalReceiver(id);
    }

    public static Set<Identifier> getReceived() {
        return RECEIVERS.keySet();
    }

    public static Set<Identifier> getSendable() {
        return ServerPlayNetworking.receivers().keySet();
    }

    public static boolean canSend(Identifier channelName) {
        return true;
    }

    public static boolean canSend(CustomPacketPayload.Type<?> type) {
        return true;
    }

    public static PacketSender getSender() {
        return C2S_SENDER;
    }

    public static <T extends CustomPacketPayload> Packet<ServerCommonPacketListener> createServerboundPacket(T payload) {
        return null;
    }

    public static void send(CustomPacketPayload payload) {
        if (payload == null) return;
        NativeBridge.logEvent("[ClientPlayNetworking] C2S payload " + payload.type().id() + " -> server");
        ServerPlayNetworking.deliverFromClient(payload);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void deliverFromServer(CustomPacketPayload payload) {
        if (payload == null) return;
        Identifier id = payload.type().id();
        PlayPayloadHandler handler = RECEIVERS.get(id);
        if (handler == null) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer lp = mc != null ? mc.player : null;
            Context ctx = new Context() {
                @Override public Minecraft client() { return mc; }
                @Override public LocalPlayer player() { return lp; }
                @Override public PacketSender responseSender() { return C2S_SENDER; }
            };
            handler.receive(payload, ctx);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[ClientPlayNetworking] S2C handler error for " + id + ": " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
    }
}
