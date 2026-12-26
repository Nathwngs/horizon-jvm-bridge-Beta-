package net.fabricmc.fabric.api.networking.v1;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntSupplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public interface PayloadTypeRegistry<B extends FriendlyByteBuf> {
    <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> register(
        CustomPacketPayload.Type<T> type,
        StreamCodec<? super B, T> codec
    );

    default <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
        CustomPacketPayload.Type<T> type,
        StreamCodec<? super B, T> codec,
        int maxPayloadSize
    ) {
        return register(type, codec);
    }

    default <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
        CustomPacketPayload.Type<T> type,
        StreamCodec<? super B, T> codec,
        IntSupplier maxPayloadSize
    ) {
        return register(type, codec);
    }

    default Map<Identifier, CustomPacketPayload.TypeAndCodec<? super B, ?>> allEntries() {
        return Collections.emptyMap();
    }

    static PayloadTypeRegistry<RegistryFriendlyByteBuf> serverboundPlay() {
        return Impl.PLAY_C2S;
    }

    static PayloadTypeRegistry<RegistryFriendlyByteBuf> clientboundPlay() {
        return Impl.PLAY_S2C;
    }

    static PayloadTypeRegistry<FriendlyByteBuf> serverboundConfiguration() {
        return Impl.CONFIG_C2S;
    }

    static PayloadTypeRegistry<FriendlyByteBuf> clientboundConfiguration() {
        return Impl.CONFIG_S2C;
    }

    // Legacy aliases
    static PayloadTypeRegistry<RegistryFriendlyByteBuf> playC2S() { return Impl.PLAY_C2S; }
    static PayloadTypeRegistry<RegistryFriendlyByteBuf> playS2C() { return Impl.PLAY_S2C; }
    static PayloadTypeRegistry<FriendlyByteBuf> configurationC2S() { return Impl.CONFIG_C2S; }
    static PayloadTypeRegistry<FriendlyByteBuf> configurationS2C() { return Impl.CONFIG_S2C; }

    final class Impl<B extends FriendlyByteBuf> implements PayloadTypeRegistry<B> {
        static final Impl<RegistryFriendlyByteBuf> PLAY_C2S = new Impl<>("play_c2s");
        static final Impl<RegistryFriendlyByteBuf> PLAY_S2C = new Impl<>("play_s2c");
        static final Impl<FriendlyByteBuf> CONFIG_C2S = new Impl<>("config_c2s");
        static final Impl<FriendlyByteBuf> CONFIG_S2C = new Impl<>("config_s2c");

        private final String channel;
        private final Map<Identifier, CustomPacketPayload.TypeAndCodec<? super B, ?>> entries = new LinkedHashMap<>();

        private Impl(String channel) {
            this.channel = channel;
        }

        @Override
        @SuppressWarnings("unchecked")
        public synchronized <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> register(
            CustomPacketPayload.Type<T> type,
            StreamCodec<? super B, T> codec
        ) {
            CustomPacketPayload.TypeAndCodec<B, T> entry =
                new CustomPacketPayload.TypeAndCodec<>(type, (StreamCodec<B, T>) codec);
            entries.put(type.id(), entry);
            return entry;
        }

        @Override
        public Map<Identifier, CustomPacketPayload.TypeAndCodec<? super B, ?>> allEntries() {
            return Collections.unmodifiableMap(entries);
        }

        public String channelName() {
            return channel;
        }
    }
}
