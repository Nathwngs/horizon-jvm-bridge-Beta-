package net.fabricmc.fabric.api.message.v1;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.level.ServerPlayer;

public final class ServerMessageEvents {
    private ServerMessageEvents() {}

    public static final Event<AllowChatMessage> ALLOW_CHAT_MESSAGE = EventFactory.createArrayBacked(
        AllowChatMessage.class,
        listeners -> (message, sender, params) -> {
            for (AllowChatMessage l : listeners) {
                if (!l.allowChatMessage(message, sender, params)) return false;
            }
            return true;
        }
    );

    public static final Event<ChatMessage> CHAT_MESSAGE = EventFactory.createArrayBacked(
        ChatMessage.class,
        listeners -> (message, sender, params) -> {
            for (ChatMessage l : listeners) {
                l.onChatMessage(message, sender, params);
            }
        }
    );

    @FunctionalInterface
    public interface AllowChatMessage {
        boolean allowChatMessage(PlayerChatMessage message, ServerPlayer sender, ChatType.Bound params);
    }

    @FunctionalInterface
    public interface ChatMessage {
        void onChatMessage(PlayerChatMessage message, ServerPlayer sender, ChatType.Bound params);
    }
}
