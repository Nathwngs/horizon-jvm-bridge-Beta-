package net.fabricmc.fabric.api.attachment.v1;

import com.mojang.serialization.Codec;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;

public final class AttachmentRegistry {
    private static final Map<Identifier, AttachmentType<?>> REGISTRY = new LinkedHashMap<>();

    private AttachmentRegistry() {}

    public static <A> AttachmentType<A> create(Identifier id) {
        return create(id, b -> {});
    }

    public static <A> AttachmentType<A> create(Identifier id, Consumer<Builder<A>> consumer) {
        Builder<A> builder = builder();
        consumer.accept(builder);
        return builder.buildAndRegister(id);
    }

    public static <A> AttachmentType<A> createDefaulted(Identifier id, Supplier<A> initializer) {
        return create(id, b -> b.initializer(initializer));
    }

    public static <A> AttachmentType<A> createPersistent(Identifier id, Codec<A> codec) {
        return create(id, b -> b.persistent(codec));
    }

    public static <A> Builder<A> builder() {
        return new BuilderImpl<>();
    }

    public static Map<Identifier, AttachmentType<?>> all() {
        return Collections.unmodifiableMap(REGISTRY);
    }

    public interface Builder<A> {
        Builder<A> persistent(Codec<A> codec);

        Builder<A> copyOnDeath();

        Builder<A> initializer(Supplier<A> initializer);

        Builder<A> syncWith(StreamCodec<? super RegistryFriendlyByteBuf, A> codec, AttachmentSyncPredicate predicate);

        default Builder<A> syncWith(
            StreamCodec<? super RegistryFriendlyByteBuf, A> codec,
            AttachmentSyncPredicate predicate,
            int maxSyncSize
        ) {
            return syncWith(codec, predicate);
        }

        AttachmentType<A> buildAndRegister(Identifier id);
    }

    private record Impl<A>(
        Identifier identifier,
        Supplier<A> initializer,
        Codec<A> persistenceCodec,
        StreamCodec<? super RegistryFriendlyByteBuf, A> syncCodec,
        boolean copyOnDeath
    ) implements AttachmentType<A> {
        @Override
        public boolean isSynced() {
            return syncCodec != null;
        }
    }

    private static final class BuilderImpl<A> implements Builder<A> {
        private Supplier<A> initializer;
        private Codec<A> persistenceCodec;
        private StreamCodec<? super RegistryFriendlyByteBuf, A> syncCodec;
        private boolean copyOnDeath;

        @Override
        public Builder<A> initializer(Supplier<A> initializer) {
            this.initializer = initializer;
            return this;
        }

        @Override
        public Builder<A> persistent(Codec<A> codec) {
            this.persistenceCodec = codec;
            return this;
        }

        @Override
        public Builder<A> copyOnDeath() {
            this.copyOnDeath = true;
            return this;
        }

        @Override
        public Builder<A> syncWith(StreamCodec<? super RegistryFriendlyByteBuf, A> codec, AttachmentSyncPredicate predicate) {
            this.syncCodec = codec;
            return this;
        }

        @Override
        public AttachmentType<A> buildAndRegister(Identifier id) {
            AttachmentType<A> type = new Impl<>(id, initializer, persistenceCodec, syncCodec, copyOnDeath);
            synchronized (REGISTRY) {
                REGISTRY.put(id, type);
            }
            return type;
        }
    }
}
