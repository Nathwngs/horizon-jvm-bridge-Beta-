package net.fabricmc.fabric.api.attachment.v1;

import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;

@FunctionalInterface
public interface AttachmentSyncPredicate {
    boolean test(AttachmentTarget target, ServerPlayer player);

    static AttachmentSyncPredicate all() {
        return (target, player) -> true;
    }

    static AttachmentSyncPredicate targetOnly() {
        return (target, player) -> target == player;
    }

    static AttachmentSyncPredicate of(Predicate<ServerPlayer> predicate) {
        return (target, player) -> predicate.test(player);
    }
}
