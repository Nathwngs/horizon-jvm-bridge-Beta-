package net.fabricmc.fabric.api.attachment.v1;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import net.minecraft.resources.Identifier;

/**
 * Injected onto real MC 26.3 Entity, Level, and BlockEntity at class-load time by
 * BytecodeTransformer. All methods are default methods backed by an in-memory store
 * keyed by holder identity (and ready to sync to Horizon AttachmentType storage).
 */
public interface AttachmentTarget {
    final class Store {
        private static final Map<Object, Map<Identifier, Object>> BY_HOLDER =
            Collections.synchronizedMap(new IdentityHashMap<>());

        static Map<Identifier, Object> mapFor(Object holder) {
            synchronized (BY_HOLDER) {
                return BY_HOLDER.computeIfAbsent(holder, k -> new ConcurrentHashMap<>());
            }
        }
    }

    @SuppressWarnings("unchecked")
    default <A> A getAttached(AttachmentType<A> type) {
        return (A) Store.mapFor(this).get(type.identifier());
    }

    default <A> A getAttachedOrElse(AttachmentType<A> type, A defaultValue) {
        A existing = getAttached(type);
        return existing != null ? existing : defaultValue;
    }

    default <A> A getAttachedOrCreate(AttachmentType<A> type) {
        A existing = getAttached(type);
        if (existing != null) return existing;
        Supplier<A> init = type.initializer();
        if (init == null) {
            throw new IllegalArgumentException("Attachment " + type.identifier() + " has no initializer");
        }
        A created = init.get();
        setAttached(type, created);
        return created;
    }

    default <A> A getAttachedOrCreate(AttachmentType<A> type, Supplier<A> initializer) {
        A existing = getAttached(type);
        if (existing != null) return existing;
        A created = initializer.get();
        setAttached(type, created);
        return created;
    }

    default <A> A getAttachedOrSet(AttachmentType<A> type, A defaultValue) {
        A existing = getAttached(type);
        if (existing != null) return existing;
        setAttached(type, defaultValue);
        return defaultValue;
    }

    default boolean hasAttached(AttachmentType<?> type) {
        return Store.mapFor(this).containsKey(type.identifier());
    }

    @SuppressWarnings("unchecked")
    default <A> A setAttached(AttachmentType<A> type, A value) {
        if (value == null) return removeAttached(type);
        return (A) Store.mapFor(this).put(type.identifier(), value);
    }

    @SuppressWarnings("unchecked")
    default <A> A removeAttached(AttachmentType<A> type) {
        return (A) Store.mapFor(this).remove(type.identifier());
    }

    default <A> A modifyAttached(AttachmentType<A> type, UnaryOperator<A> modifier) {
        A next = modifier.apply(getAttached(type));
        return setAttached(type, next);
    }
}
