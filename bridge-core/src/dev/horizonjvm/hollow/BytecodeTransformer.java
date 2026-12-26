package dev.horizonjvm.hollow;

import dev.horizonjvm.core.NativeBridge;
import java.lang.classfile.AccessFlags;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JDK 25 Class-File API (JEP 484) bytecode transformer.
 *
 * Performs three composable transformations on real Minecraft 26.3 and mod classes at load time:
 * 1. Fabric AccessWidener rules (public/mutable/extendable visibility widening).
 * 2. Hollowing-Out redirections on core MC 26.3 engine boundary classes (MappedRegistry, Level,
 *    ServerLevel, Entity, LivingEntity, ServerPlayer, MenuType) so authoritative world state
 *    lives in Horizon Rust while ~4,950+ data/codec/math/registry classes remain 100% genuine MC.
 * 3. Custom weavers registered by MixinEngine for Java-side @Mixin / @Unique / @Accessor targets.
 */
public final class BytecodeTransformer {
    public interface ExtraWeaver {
        byte[] weave(String internalName, byte[] bytecode);
    }

    private static final ClassDesc HOOKS = ClassDesc.of("dev.horizonjvm.hollow.HorizonHollowHooks");
    private static final ClassDesc OBJECT = ClassDesc.of("java.lang.Object");
    private static final ClassDesc STRING = ClassDesc.of("java.lang.String");
    private static final ClassDesc UUID_DESC = ClassDesc.of("java.util.UUID");
    private static final ClassDesc OPTIONAL_INT = ClassDesc.of("java.util.OptionalInt");
    private static final ClassDesc BLOCK_STATE = ClassDesc.of("net.minecraft.world.level.block.state.BlockState");
    private static final ClassDesc FLUID_STATE = ClassDesc.of("net.minecraft.world.level.material.FluidState");
    private static final ClassDesc BLOCK_ENTITY = ClassDesc.of("net.minecraft.world.level.block.entity.BlockEntity");
    private static final ClassDesc RESOURCE_KEY = ClassDesc.of("net.minecraft.resources.ResourceKey");
    private static final ClassDesc MC_SERVER = ClassDesc.of("net.minecraft.server.MinecraftServer");
    private static final ClassDesc SERVER_PLAYER = ClassDesc.of("net.minecraft.server.level.ServerPlayer");
    private static final ClassDesc SERVER_LEVEL = ClassDesc.of("net.minecraft.server.level.ServerLevel");
    private static final ClassDesc ENTITY_DESC = ClassDesc.of("net.minecraft.world.entity.Entity");
    private static final ClassDesc REGISTRY_ACCESS = ClassDesc.of("net.minecraft.core.RegistryAccess");
    private static final ClassDesc REGISTRY_ACCESS_FROZEN = ClassDesc.ofInternalName("net/minecraft/core/RegistryAccess$Frozen");
    private static final ClassDesc SAVED_DATA_STORAGE = ClassDesc.of("net.minecraft.world.level.storage.SavedDataStorage");
    private static final ClassDesc LEVEL_BASED_PERM_SET = ClassDesc.of("net.minecraft.server.permissions.LevelBasedPermissionSet");
    private static final ClassDesc LEVEL_ENTITY_GETTER = ClassDesc.of("net.minecraft.world.level.entity.LevelEntityGetter");
    private static final ClassDesc ITERABLE = ClassDesc.of("java.lang.Iterable");
    private static final ClassDesc LIST_DESC = ClassDesc.of("java.util.List");
    private static final MethodTypeDesc MTD_OBJ_OBJ_TO_LIST = MethodTypeDesc.of(LIST_DESC, OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_STRING = MethodTypeDesc.of(STRING, OBJECT);
    private static final MethodTypeDesc MTD_TELEPORT_TO = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("Z"),
        OBJECT, OBJECT,
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"),
        ClassDesc.ofDescriptor("F"), ClassDesc.ofDescriptor("F")
    );

    private static final MethodTypeDesc MTD_OBJ_TO_BOOL = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_OBJ = MethodTypeDesc.of(OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_INT = MethodTypeDesc.of(ClassDesc.ofDescriptor("I"), OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_UUID = MethodTypeDesc.of(UUID_DESC, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_DOUBLE = MethodTypeDesc.of(ClassDesc.ofDescriptor("D"), OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_FLOAT = MethodTypeDesc.of(ClassDesc.ofDescriptor("F"), OBJECT);
    private static final MethodTypeDesc MTD_OBJ_FLOAT_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT, ClassDesc.ofDescriptor("F"));
    private static final MethodTypeDesc MTD_OBJ_OBJ_TO_OBJ = MethodTypeDesc.of(OBJECT, OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_OBJ_TO_BOOL = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_OBJ_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT);
    private static final MethodTypeDesc MTD_INT_TO_BOOL = MethodTypeDesc.of(ClassDesc.ofDescriptor("Z"), ClassDesc.ofDescriptor("I"));
    private static final MethodTypeDesc MTD_OBJ_OBJ_TO_OPTINT = MethodTypeDesc.of(OPTIONAL_INT, OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ_OBJ_BOOL_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT, OBJECT, ClassDesc.ofDescriptor("Z"));
    private static final MethodTypeDesc MTD_OBJ_OBJ_OBJ_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT, OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_OBJ4_TO_VOID = MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), OBJECT, OBJECT, OBJECT, OBJECT);
    private static final MethodTypeDesc MTD_SET_BLOCK = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("Z"), OBJECT, OBJECT, OBJECT, ClassDesc.ofDescriptor("I"), ClassDesc.ofDescriptor("I")
    );
    private static final ClassDesc COMPOUND_TAG = ClassDesc.of("net.minecraft.nbt.CompoundTag");
    private static final ClassDesc PLAY_RESULT = ClassDesc.of("net.minecraft.client.sounds.SoundEngine$PlayResult");
    private static final MethodTypeDesc MTD_SAFE_DATAFIX_UPDATE = MethodTypeDesc.of(
        OBJECT, OBJECT, OBJECT, OBJECT, ClassDesc.ofDescriptor("I"), ClassDesc.ofDescriptor("I")
    );
    private static final MethodTypeDesc MTD_CLIENT_ADD_PARTICLE = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("V"), OBJECT, OBJECT,
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"),
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D")
    );
    private static final MethodTypeDesc MTD_LEVEL_PLAY_SOUND = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("V"), OBJECT,
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"),
        OBJECT, ClassDesc.ofDescriptor("F"), ClassDesc.ofDescriptor("F")
    );
    private static final MethodTypeDesc MTD_LEVEL_PLAY_ENTITY_SOUND = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("V"), OBJECT, OBJECT, OBJECT,
        ClassDesc.ofDescriptor("F"), ClassDesc.ofDescriptor("F")
    );
    private static final MethodTypeDesc MTD_LEVEL_SEND_PARTICLES = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("I"), OBJECT, OBJECT,
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"),
        ClassDesc.ofDescriptor("I"),
        ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"), ClassDesc.ofDescriptor("D"),
        ClassDesc.ofDescriptor("D")
    );
    private static final MethodTypeDesc MTD_CLIENT_CONTAINER_INPUT = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("V"), OBJECT,
        ClassDesc.ofDescriptor("I"), ClassDesc.ofDescriptor("I"), ClassDesc.ofDescriptor("I"),
        OBJECT, OBJECT
    );
    private static final MethodTypeDesc MTD_CLIENT_INV_BUTTON = MethodTypeDesc.of(
        ClassDesc.ofDescriptor("V"), OBJECT, ClassDesc.ofDescriptor("I"), ClassDesc.ofDescriptor("I")
    );
    private static final MethodTypeDesc MTD_THREAD_TO_GROUP = MethodTypeDesc.of(
        ClassDesc.of("java.lang.ThreadGroup"), ClassDesc.of("java.lang.Thread")
    );
    private static final byte[] GET_THREAD_GROUP_ASCII = "getThreadGroup".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static final ClassDesc ATTACHMENT_TARGET = ClassDesc.of("net.fabricmc.fabric.api.attachment.v1.AttachmentTarget");
    private static final Set<String> ATTACHMENT_TARGET_OWNERS = Set.of(
        "net/minecraft/world/entity/Entity",
        "net/minecraft/world/level/Level",
        "net/minecraft/world/level/block/entity/BlockEntity"
    );
    private static final Set<String> HOLLOW_TARGETS = Set.of(
        "net/minecraft/core/MappedRegistry",
        "net/minecraft/world/level/Level",
        "net/minecraft/world/level/LevelAccessor",
        "net/minecraft/server/level/ServerLevel",
        "net/minecraft/server/level/ServerChunkCache",
        "net/minecraft/server/level/ChunkMap",
        "net/minecraft/world/entity/Entity",
        "net/minecraft/world/entity/item/ItemEntity",
        "net/minecraft/world/entity/LivingEntity",
        "net/minecraft/world/entity/player/Player",
        "net/minecraft/server/level/ServerPlayer",
        "net/minecraft/world/level/block/entity/BlockEntity",
        "net/minecraft/world/inventory/MenuType",
        "net/minecraft/commands/CommandSourceStack",
        "net/minecraft/server/MinecraftServer",
        "net/minecraft/util/thread/BlockableEventLoop",
        "net/minecraft/world/level/storage/SavedDataStorage",
        "net/minecraft/client/gui/Gui",
        "net/minecraft/client/Minecraft",
        "net/minecraft/client/sounds/SoundManager",
        "net/minecraft/client/gui/screens/Screen",
        "net/minecraft/client/gui/Hud",
        "com/mojang/blaze3d/platform/TextInputManager",
        "com/mojang/blaze3d/platform/InputConstants",
        "com/mojang/blaze3d/platform/cursor/CursorType",
        "net/minecraft/client/multiplayer/ClientCommonPacketListenerImpl",
        "net/minecraft/server/network/ServerCommonPacketListenerImpl",
        "net/minecraft/client/multiplayer/ClientLevel",
        "net/minecraft/client/multiplayer/MultiPlayerGameMode"
    );

    private final AccessWidenerTable accessWideners;
    private final List<ExtraWeaver> extraWeavers = new ArrayList<>();
    private final AtomicInteger transformedCount = new AtomicInteger();

    public BytecodeTransformer(AccessWidenerTable accessWideners) {
        this.accessWideners = accessWideners;
    }

    public void addWeaver(ExtraWeaver weaver) {
        extraWeavers.add(weaver);
    }

    public int transformedClassCount() {
        return transformedCount.get();
    }

    public byte[] transform(String internalName, byte[] rawBytes) {
        boolean hasAw = accessWideners.hasRulesFor(internalName);
        boolean isHollow = HOLLOW_TARGETS.contains(internalName);
        boolean hasThreadGroupCall = containsAscii(rawBytes, GET_THREAD_GROUP_ASCII);

        byte[] current = rawBytes;
        if (hasAw || isHollow || hasThreadGroupCall) {
            try {
                ClassFile cf = ClassFile.of(ClassFile.DebugElementsOption.DROP_DEBUG);
                ClassModel model = cf.parse(current);
                AccessWidenerTable.ClassRules aw = accessWideners.rulesFor(internalName);
                current = cf.transformClass(model, (builder, element) -> {
                    if (element instanceof AccessFlags flags) {
                        if (aw != null && (aw.classAccessible || aw.classExtendable)) {
                            builder.withFlags(widenFlags(flags.flags(), aw.classAccessible, aw.classExtendable));
                        } else {
                            builder.with(element);
                        }
                        return;
                    }
                    if (element instanceof java.lang.classfile.Interfaces ifaces) {
                        boolean needsAttachment = ATTACHMENT_TARGET_OWNERS.contains(internalName);
                        boolean needsAwIfaces = aw != null && !aw.injectedInterfaces.isEmpty();
                        if (needsAttachment || needsAwIfaces) {
                            List<ClassDesc> merged = new ArrayList<>();
                            Set<ClassDesc> seen = new java.util.HashSet<>();
                            for (var entry : ifaces.interfaces()) {
                                ClassDesc sym = entry.asSymbol();
                                if (seen.add(sym)) merged.add(sym);
                            }
                            if (needsAttachment && seen.add(ATTACHMENT_TARGET)) {
                                merged.add(ATTACHMENT_TARGET);
                            }
                            if (needsAwIfaces) {
                                for (String ifaceInternal : aw.injectedInterfaces) {
                                    ClassDesc sym = ClassDesc.ofInternalName(ifaceInternal);
                                    if (seen.add(sym)) merged.add(sym);
                                }
                            }
                            builder.withInterfaceSymbols(merged);
                        } else {
                            builder.with(element);
                        }
                        return;
                    }
                    if (element instanceof FieldModel field) {
                        transformField(builder, field, aw);
                        return;
                    }
                    if (element instanceof MethodModel method) {
                        transformMethod(builder, internalName, method, aw, isHollow, hasThreadGroupCall);
                        return;
                    }
                    builder.with(element);
                });
                transformedCount.incrementAndGet();
            } catch (Throwable t) {
                NativeBridge.logError("BytecodeTransformer failed on " + internalName + ": " + t);
                throw new RuntimeException("Failed to transform " + internalName, t);
            }
        }

        for (ExtraWeaver weaver : extraWeavers) {
            current = weaver.weave(internalName, current);
        }
        return current;
    }

    private static boolean containsAscii(byte[] hay, byte[] needle) {
        if (hay == null || needle == null || needle.length == 0 || hay.length < needle.length) return false;
        int limit = hay.length - needle.length;
        byte first = needle[0];
        outer:
        for (int i = 0; i <= limit; i++) {
            if (hay[i] != first) continue;
            for (int j = 1; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static void transformField(ClassBuilder builder, FieldModel field, AccessWidenerTable.ClassRules aw) {
        if (aw == null) {
            builder.with(field);
            return;
        }
        String fieldName = field.fieldName().stringValue();
        String key = fieldName + ":" + field.fieldType().stringValue();
        boolean makeAcc = aw.accessibleFields.contains(key)
            || aw.accessibleFields.contains(fieldName)
            || aw.accessibleFields.contains("*");
        boolean makeMut = aw.mutableFields.contains(key)
            || aw.mutableFields.contains(fieldName)
            || aw.mutableFields.contains("*");
        if (!makeAcc && !makeMut) {
            builder.with(field);
            return;
        }
        int newFlags = widenFlags(field.flags().flags(), makeAcc, makeMut);
        builder.withField(field.fieldName(), field.fieldType(), fb -> {
            fb.withFlags(newFlags);
            for (var el : field) {
                if (!(el instanceof AccessFlags)) {
                    fb.with(el);
                }
            }
        });
    }

    private static void transformMethod(
        ClassBuilder builder,
        String internalName,
        MethodModel method,
        AccessWidenerTable.ClassRules aw,
        boolean isHollow,
        boolean rewriteThreadGroup
    ) {
        String name = method.methodName().stringValue();
        String desc = method.methodType().stringValue();
        String key = name + desc;

        boolean widenAcc = aw != null && (aw.accessibleMethods.contains(key) || aw.accessibleMethods.contains("*()"));
        boolean widenExt = aw != null && (aw.extendableMethods.contains(key) || aw.extendableMethods.contains("*()"));

        // Allow Fabric mods / Fabric API to construct MenuType directly
        if ("net/minecraft/world/inventory/MenuType".equals(internalName) && "<init>".equals(name)) {
            widenAcc = true;
        }

        CodeTransform headTransform = isHollow ? hollowHeadFor(internalName, name, desc) : null;
        CodeTransform tgTransform = rewriteThreadGroup ? (cb, ce) -> {
            if (ce instanceof java.lang.classfile.instruction.InvokeInstruction inv
                && inv.opcode() == java.lang.classfile.Opcode.INVOKEVIRTUAL
                && "java/lang/Thread".equals(inv.owner().asInternalName())
                && "getThreadGroup".equals(inv.name().stringValue())
                && "()Ljava/lang/ThreadGroup;".equals(inv.type().stringValue())) {
                cb.invokestatic(HOOKS, "currentThreadGroup", MTD_THREAD_TO_GROUP);
            } else {
                cb.with(ce);
            }
        } : null;
        CodeTransform combined = (headTransform != null && tgTransform != null)
            ? headTransform.andThen(tgTransform)
            : (headTransform != null ? headTransform : tgTransform);

        if (!widenAcc && !widenExt && combined == null) {
            builder.with(method);
            return;
        }

        int finalFlags = (widenAcc || widenExt)
            ? widenFlags(method.flags().flags(), widenAcc, widenExt)
            : method.flags().flagsMask();

        builder.withMethod(method.methodName(), method.methodType(), finalFlags, mb -> {
            for (var el : method) {
                if (el instanceof java.lang.classfile.CodeModel code && combined != null) {
                    mb.transformCode(code, combined);
                } else if (!(el instanceof AccessFlags)) {
                    mb.with(el);
                }
            }
        });
    }

    private static CodeTransform hollowHeadFor(String owner, String name, String desc) {
        return switch (owner) {
            case "net/minecraft/core/MappedRegistry" -> {
                if (("get".equals(name) && "(Lnet/minecraft/resources/Identifier;)Ljava/util/Optional;".equals(desc))
                    || ("getValue".equals(name) && "(Lnet/minecraft/resources/Identifier;)Ljava/lang/Object;".equals(desc))
                    || ("containsKey".equals(name) && "(Lnet/minecraft/resources/Identifier;)Z".equals(desc))) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "resolveRegistryAlias", MethodTypeDesc.of(OBJECT, OBJECT, OBJECT));
                        cb.checkcast(ClassDesc.of("net.minecraft.resources.Identifier"));
                        cb.astore(1);
                    });
                }
                if ("freeze".equals(name) && "()Lnet/minecraft/core/Registry;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "shouldAllowRegistryFreeze", MTD_OBJ_TO_BOOL);
                        cb.ifne(cont);
                        cb.aload(0);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("register".equals(name) &&
                    "(Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;".equals(desc)) {
                    yield (cb, el) -> {
                        if (el instanceof java.lang.classfile.instruction.ReturnInstruction) {
                            cb.dup();
                            cb.aload(0);
                            cb.aload(1);
                            cb.aload(2);
                            cb.invokestatic(HOOKS, "onRegistryRegisterReturn", MTD_OBJ4_TO_VOID);
                        }
                        cb.with(el);
                    };
                }
                yield null;
            }
            case "net/minecraft/world/level/Level" -> {
                if ("getBlockState".equals(name) && "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelGetBlockState", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(BLOCK_STATE);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getFluidState".equals(name) && "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelGetFluidState", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(FLUID_STATE);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("removeBlockEntity".equals(name) && "(Lnet/minecraft/core/BlockPos;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelRemoveBlockEntity", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("isLoaded".equals(name) && "(Lnet/minecraft/core/BlockPos;)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_1();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("updateNeighbourForOutputSignal".equals(name) && "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("blockEntityChanged".equals(name) && "(Lnet/minecraft/core/BlockPos;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("setBlock".equals(name) && "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.aload(2);
                        cb.iload(3);
                        cb.iload(4);
                        cb.invokestatic(HOOKS, "levelSetBlock", MTD_SET_BLOCK);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getBlockEntity".equals(name) && "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelGetBlockEntity", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(BLOCK_ENTITY);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("setBlockEntity".equals(name) && "(Lnet/minecraft/world/level/block/entity/BlockEntity;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelSetBlockEntity", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("getChunkForCollisions".equals(name)
                    && "(II)Lnet/minecraft/world/level/BlockGetter;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("isClientSide".equals(name) && "()Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "levelIsClientSide", MTD_OBJ_TO_BOOL);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("dimension".equals(name) && "()Lnet/minecraft/resources/ResourceKey;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "levelDimension", MTD_OBJ_TO_OBJ);
                        cb.checkcast(RESOURCE_KEY);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("registryAccess".equals(name) && "()Lnet/minecraft/core/RegistryAccess;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverRegistryAccess", MTD_OBJ_TO_OBJ);
                        cb.checkcast(REGISTRY_ACCESS);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getServer".equals(name) && "()Lnet/minecraft/server/MinecraftServer;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "levelGetServer", MTD_OBJ_TO_OBJ);
                        cb.checkcast(MC_SERVER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getHeight".equals(name) && "(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.iload(2);
                        cb.iload(3);
                        cb.invokestatic(
                            HOOKS,
                            "levelGetHeight",
                            MethodTypeDesc.of(
                                ClassDesc.ofDescriptor("I"),
                                java.lang.constant.ConstantDescs.CD_Object,
                                java.lang.constant.ConstantDescs.CD_Object,
                                ClassDesc.ofDescriptor("I"),
                                ClassDesc.ofDescriptor("I")
                            )
                        );
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/world/level/LevelAccessor" -> {
                if ("hasChunk".equals(name) && "(II)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_1();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getChunk".equals(name)
                    && "(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aconst_null();
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/server/level/ServerLevel" -> {
                if ("getSeed".equals(name) && "()J".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(
                            HOOKS,
                            "levelGetSeed",
                            MethodTypeDesc.of(ClassDesc.ofDescriptor("J"), java.lang.constant.ConstantDescs.CD_Object)
                        );
                        cb.lreturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getServer".equals(name) && "()Lnet/minecraft/server/MinecraftServer;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "levelGetServer", MTD_OBJ_TO_OBJ);
                        cb.checkcast(MC_SERVER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getDataStorage".equals(name) && "()Lnet/minecraft/world/level/storage/SavedDataStorage;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverGetDataStorage", MTD_OBJ_TO_OBJ);
                        cb.checkcast(SAVED_DATA_STORAGE);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getEntities".equals(name) && "()Lnet/minecraft/world/level/entity/LevelEntityGetter;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "levelGetEntities", MTD_OBJ_TO_OBJ);
                        cb.checkcast(LEVEL_ENTITY_GETTER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("enabledFeatures".equals(name) && "()Lnet/minecraft/world/flag/FeatureFlagSet;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.getstatic(
                            ClassDesc.of("net.minecraft.world.flag.FeatureFlags"),
                            "VANILLA_SET",
                            ClassDesc.of("net.minecraft.world.flag.FeatureFlagSet")
                        );
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendBlockUpdated".equals(name) && "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;I)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if (("addFreshEntity".equals(name) || "tryAddFreshEntityWithPassengers".equals(name))
                    && "(Lnet/minecraft/world/entity/Entity;)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "levelAddFreshEntity", MTD_OBJ_OBJ_TO_BOOL);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendParticles".equals(name)
                    && "(Lnet/minecraft/core/particles/ParticleOptions;DDDIDDDD)I".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.dload(2);
                        cb.dload(4);
                        cb.dload(6);
                        cb.iload(8);
                        cb.dload(9);
                        cb.dload(11);
                        cb.dload(13);
                        cb.dload(15);
                        cb.invokestatic(HOOKS, "levelSendParticles", MTD_LEVEL_SEND_PARTICLES);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendParticles".equals(name)
                    && "(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDIDDDD)I".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.dload(4);
                        cb.dload(6);
                        cb.dload(8);
                        cb.iload(10);
                        cb.dload(11);
                        cb.dload(13);
                        cb.dload(15);
                        cb.dload(17);
                        cb.invokestatic(HOOKS, "levelSendParticles", MTD_LEVEL_SEND_PARTICLES);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("playSeededSound".equals(name)
                    && "(Lnet/minecraft/world/entity/Entity;DDDLnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.dload(2);
                        cb.dload(4);
                        cb.dload(6);
                        cb.aload(8);
                        cb.fload(10);
                        cb.fload(11);
                        cb.invokestatic(HOOKS, "levelPlaySound", MTD_LEVEL_PLAY_SOUND);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("playSeededSound".equals(name)
                    && "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(2);
                        cb.aload(3);
                        cb.fload(5);
                        cb.fload(6);
                        cb.invokestatic(HOOKS, "levelPlayEntitySound", MTD_LEVEL_PLAY_ENTITY_SOUND);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("gameEvent".equals(name)
                    || "levelEvent".equals(name) || "globalLevelEvent".equals(name) || "broadcastEntityEvent".equals(name)) {
                    if (desc.endsWith(")V")) {
                        yield prepend(cb -> {
                            Label cont = cb.newLabel();
                            cb.aload(0);
                            cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                            cb.ifeq(cont);
                            cb.return_();
                            cb.labelBinding(cont);
                        });
                    }
                }
                yield null;
            }
            case "net/minecraft/server/level/ChunkMap" -> {
                if ("getPlayers".equals(name)
                    && "(Lnet/minecraft/world/level/ChunkPos;Z)Ljava/util/List;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "chunkMapGetPlayers", MTD_OBJ_OBJ_TO_LIST);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getPlayersCloseForSpawning".equals(name)
                    && "(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "chunkMapGetPlayers", MTD_OBJ_OBJ_TO_LIST);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/server/level/ServerChunkCache" -> {
                if ("blockChanged".equals(name) && "(Lnet/minecraft/core/BlockPos;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("hasEntityWithId".equals(name) && "(I)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_0();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("hasChunk".equals(name) && "(II)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_1();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getChunk".equals(name)
                    && "(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aconst_null();
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if (("sendToTrackingPlayers".equals(name) || "sendToTrackingPlayersAndSelf".equals(name))
                    && desc.endsWith(")V")) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("addTicketAndLoadWithRadius".equals(name)
                    && "(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)Ljava/util/concurrent/CompletableFuture;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        ClassDesc cfDesc = ClassDesc.of("java.util.concurrent.CompletableFuture");
                        cb.aconst_null();
                        cb.invokestatic(cfDesc, "completedFuture", MethodTypeDesc.of(cfDesc, OBJECT));
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if (("addTicket".equals(name) || "addTicketWithRadius".equals(name)
                    || "removeTicketWithRadius".equals(name) || "deactivateTicketsOnClosing".equals(name))
                    && desc.endsWith(")V")) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("runDistanceManagerUpdates".equals(name) && "()Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_0();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("isPositionTicking".equals(name) && "(J)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_1();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/world/entity/Entity" -> {
                if ("getId".equals(name) && "()I".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "entityGetId", MTD_OBJ_TO_INT);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("remove".equals(name) && "(Lnet/minecraft/world/entity/Entity$RemovalReason;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "entityRemove", MTD_OBJ_OBJ_TO_VOID);
                        cb.labelBinding(cont);
                    });
                }
                if ("getUUID".equals(name) && "()Ljava/util/UUID;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "entityGetUuid", MTD_OBJ_TO_UUID);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getX".equals(name) && "()D".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "entityGetX", MTD_OBJ_TO_DOUBLE);
                        cb.dreturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getY".equals(name) && "()D".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "entityGetY", MTD_OBJ_TO_DOUBLE);
                        cb.dreturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getZ".equals(name) && "()D".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "entityGetZ", MTD_OBJ_TO_DOUBLE);
                        cb.dreturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("teleport".equals(name) && "(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/world/entity/Entity;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "entityTeleportTransition", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(ENTITY_DESC);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("teleportTo".equals(name) && "(DDD)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aconst_null();
                        cb.dload(1);
                        cb.dload(3);
                        cb.dload(5);
                        cb.fconst_0();
                        cb.fconst_0();
                        cb.invokestatic(HOOKS, "entityTeleportTo", MTD_TELEPORT_TO);
                        cb.pop();
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("teleportTo".equals(name) && "(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FFZ)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.dload(2);
                        cb.dload(4);
                        cb.dload(6);
                        cb.fload(9);
                        cb.fload(10);
                        cb.invokestatic(HOOKS, "entityTeleportTo", MTD_TELEPORT_TO);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/world/entity/item/ItemEntity" -> {
                if ("setItem".equals(name) && "(Lnet/minecraft/world/item/ItemStack;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "itemEntitySetItem", MTD_OBJ_OBJ_TO_VOID);
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/world/entity/LivingEntity" -> {
                if ("getHealth".equals(name) && "()F".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "livingGetHealth", MTD_OBJ_TO_FLOAT);
                        cb.freturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("setHealth".equals(name) && "(F)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.fload(1);
                        cb.invokestatic(HOOKS, "livingSetHealth", MTD_OBJ_FLOAT_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("updatePlayersWithNewEquipment".equals(name) && desc.endsWith(")V")) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/world/entity/player/Player" -> {
                if ("addItem".equals(name) && "(Lnet/minecraft/world/item/ItemStack;)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "playerAddItem", MTD_OBJ_OBJ_TO_BOOL);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/server/level/ServerPlayer" -> {
                if ("sendSystemMessage".equals(name) && "(Lnet/minecraft/network/chat/Component;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.iconst_0();
                        cb.invokestatic(HOOKS, "playerSendMessage", MTD_OBJ_OBJ_BOOL_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendSystemMessage".equals(name) && "(Lnet/minecraft/network/chat/Component;Z)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.iload(2);
                        cb.invokestatic(HOOKS, "playerSendMessage", MTD_OBJ_OBJ_BOOL_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendOverlayMessage".equals(name) && "(Lnet/minecraft/network/chat/Component;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.iconst_1();
                        cb.invokestatic(HOOKS, "playerSendMessage", MTD_OBJ_OBJ_BOOL_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if (("closeContainer".equals(name) || "doCloseContainer".equals(name)) && "()V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "playerCloseContainer", MTD_OBJ_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("openMenu".equals(name) && "(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "playerOpenMenu", MTD_OBJ_OBJ_TO_OPTINT);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if (("awardStat".equals(name) && "(Lnet/minecraft/stats/Stat;I)V".equals(desc))
                    || ("resetStat".equals(name) && "(Lnet/minecraft/stats/Stat;)V".equals(desc))) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("teleport".equals(name) && "(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/server/level/ServerPlayer;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "entityTeleportTransition", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(SERVER_PLAYER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("teleportTo".equals(name) && "(Lnet/minecraft/server/level/ServerLevel;DDDLjava/util/Set;FFZ)Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonEntity", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.dload(2);
                        cb.dload(4);
                        cb.dload(6);
                        cb.fload(9);
                        cb.fload(10);
                        cb.invokestatic(HOOKS, "entityTeleportTo", MTD_TELEPORT_TO);
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/commands/CommandSourceStack" -> {
                if ("sendSuccess".equals(name) && "(Ljava/util/function/Supplier;Z)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.iload(2);
                        cb.invokestatic(HOOKS, "commandSourceSendSuccess", MTD_OBJ_OBJ_BOOL_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendFailure".equals(name) && "(Lnet/minecraft/network/chat/Component;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "commandSourceSendFailure", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if ("sendSystemMessage".equals(name) && "(Lnet/minecraft/network/chat/Component;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "commandSourceSendSystemMessage", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                if (("getPlayer".equals(name) || "getPlayerOrException".equals(name))
                    && "()Lnet/minecraft/server/level/ServerPlayer;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "commandSourceGetPlayer", MTD_OBJ_TO_OBJ);
                        cb.checkcast(SERVER_PLAYER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if (("getEntity".equals(name) || "getEntityOrException".equals(name))
                    && "()Lnet/minecraft/world/entity/Entity;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "commandSourceGetPlayer", MTD_OBJ_TO_OBJ);
                        cb.checkcast(ENTITY_DESC);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getLevel".equals(name) && "()Lnet/minecraft/server/level/ServerLevel;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "commandSourceGetLevel", MTD_OBJ_TO_OBJ);
                        cb.checkcast(SERVER_LEVEL);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getServer".equals(name) && "()Lnet/minecraft/server/MinecraftServer;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "commandSourceGetServer", MTD_OBJ_TO_OBJ);
                        cb.checkcast(MC_SERVER);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                if ("getTextName".equals(name) && "()Ljava/lang/String;".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonCommandSource", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "commandSourceGetTextName", MTD_OBJ_TO_STRING);
                        cb.areturn();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/util/thread/BlockableEventLoop" -> {
                if ("isSameThread".equals(name) && "()Z".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.iconst_1();
                        cb.ireturn();
                        cb.labelBinding(cont);
                    });
                }
                if (("execute".equals(name) || "executeIfPossible".equals(name) || "executeBlocking".equals(name) || "schedule".equals(name))
                    && "(Ljava/lang/Runnable;)V".equals(desc)) {
                    yield prepend(cb -> {
                        Label cont = cb.newLabel();
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "isHorizonLevel", MTD_OBJ_TO_BOOL);
                        cb.ifeq(cont);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "runEventLoopTask", MethodTypeDesc.of(ClassDesc.ofDescriptor("V"), ClassDesc.of("java.lang.Runnable")));
                        cb.return_();
                        cb.labelBinding(cont);
                    });
                }
                yield null;
            }
            case "net/minecraft/server/MinecraftServer" -> {
                if ("registryAccess".equals(name) && "()Lnet/minecraft/core/RegistryAccess$Frozen;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverRegistryAccess", MTD_OBJ_TO_OBJ);
                        cb.checkcast(REGISTRY_ACCESS_FROZEN);
                        cb.areturn();
                    });
                }
                if ("overworld".equals(name) && "()Lnet/minecraft/server/level/ServerLevel;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverOverworld", MTD_OBJ_TO_OBJ);
                        cb.checkcast(SERVER_LEVEL);
                        cb.areturn();
                    });
                }
                if ("getDataStorage".equals(name) && "()Lnet/minecraft/world/level/storage/SavedDataStorage;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverGetDataStorage", MTD_OBJ_TO_OBJ);
                        cb.checkcast(SAVED_DATA_STORAGE);
                        cb.areturn();
                    });
                }
                if ("getLevel".equals(name) && "(Lnet/minecraft/resources/ResourceKey;)Lnet/minecraft/server/level/ServerLevel;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "serverGetLevel", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(SERVER_LEVEL);
                        cb.areturn();
                    });
                }
                if ("getProfilePermissions".equals(name)
                    && "(Lnet/minecraft/server/players/NameAndId;)Lnet/minecraft/server/permissions/LevelBasedPermissionSet;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "serverGetProfilePermissions", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(LEVEL_BASED_PERM_SET);
                        cb.areturn();
                    });
                }
                if ("getAllLevels".equals(name) && "()Ljava/lang/Iterable;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.invokestatic(HOOKS, "serverGetAllLevels", MTD_OBJ_TO_OBJ);
                        cb.checkcast(ITERABLE);
                        cb.areturn();
                    });
                }
                yield null;
            }
            case "net/minecraft/world/level/storage/SavedDataStorage" -> {
                // Fabric mods register SavedDataType with dataFixType = null; guard DataFixTypes.update() against null!
                if ("readTagFromDisk".equals(name)) {
                    yield (cb, el) -> {
                        if (el instanceof java.lang.classfile.instruction.InvokeInstruction inv
                            && "net/minecraft/util/datafix/DataFixTypes".equals(inv.owner().asInternalName())
                            && "update".equals(inv.name().stringValue())) {
                            cb.invokestatic(HOOKS, "safeDataFixUpdate", MTD_SAFE_DATAFIX_UPDATE);
                            cb.checkcast(COMPOUND_TAG);
                        } else {
                            cb.with(el);
                        }
                    };
                }
                yield null;
            }
            case "net/minecraft/client/gui/Gui" -> {
                if ("setScreen".equals(name) && "(Lnet/minecraft/client/gui/screens/Screen;)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "clientSetScreen", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/Minecraft" -> {
                if ("setScreenAndShow".equals(name) && "(Lnet/minecraft/client/gui/screens/Screen;)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "clientSetScreen", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/sounds/SoundManager" -> {
                if ("play".equals(name) && "(Lnet/minecraft/client/resources/sounds/SoundInstance;)Lnet/minecraft/client/sounds/SoundEngine$PlayResult;".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "clientPlaySound", MTD_OBJ_OBJ_TO_OBJ);
                        cb.checkcast(PLAY_RESULT);
                        cb.areturn();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/gui/screens/Screen" -> {
                if ("extractBlurredBackground".equals(name) && "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "clientBlurBackground", MTD_OBJ_TO_VOID);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/gui/Hud" -> {
                if ("extractDeferredSubtitles".equals(name) && "()V".equals(desc)) {
                    yield prepend(CodeBuilder::return_);
                }
                yield null;
            }
            case "com/mojang/blaze3d/platform/TextInputManager" -> {
                if ("onTextInputFocusChange".equals(name) || "setTextInputRect".equals(name)
                    || "setTextInputArea".equals(name) || "stopTextInput".equals(name)) {
                    yield prepend(CodeBuilder::return_);
                }
                yield null;
            }
            case "com/mojang/blaze3d/platform/InputConstants" -> {
                if ("isKeyDown".equals(name) && "(I)Z".equals(desc)) {
                    yield prepend(cb -> {
                        cb.iload(0);
                        cb.invokestatic(HOOKS, "clientIsKeyDown", MTD_INT_TO_BOOL);
                        cb.ireturn();
                    });
                }
                yield null;
            }
            case "com/mojang/blaze3d/platform/cursor/CursorType" -> {
                if ("createStandardCursor".equals(name)) {
                    yield prepend(cb -> {
                        cb.aload(2);
                        cb.areturn();
                    });
                }
                if ("select".equals(name) && "()V".equals(desc)) {
                    yield prepend(CodeBuilder::return_);
                }
                yield null;
            }
            case "net/minecraft/client/multiplayer/ClientCommonPacketListenerImpl" -> {
                if ("send".equals(name) && "(Lnet/minecraft/network/protocol/Packet;)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "clientSendPacket", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/server/network/ServerCommonPacketListenerImpl" -> {
                if ("send".equals(name)
                    && ("(Lnet/minecraft/network/protocol/Packet;)V".equals(desc)
                        || "(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V".equals(desc))) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.invokestatic(HOOKS, "serverSendPacket", MTD_OBJ_OBJ_TO_VOID);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/multiplayer/ClientLevel" -> {
                if ("doAddParticle".equals(name)
                    && "(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDDDD)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.aload(1);
                        cb.dload(4);
                        cb.dload(6);
                        cb.dload(8);
                        cb.dload(10);
                        cb.dload(12);
                        cb.dload(14);
                        cb.invokestatic(HOOKS, "clientAddParticle", MTD_CLIENT_ADD_PARTICLE);
                        cb.return_();
                    });
                }
                yield null;
            }
            case "net/minecraft/client/multiplayer/MultiPlayerGameMode" -> {
                if ("handleContainerInput".equals(name)
                    && "(IIILnet/minecraft/world/inventory/ContainerInput;Lnet/minecraft/world/entity/player/Player;)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.iload(1);
                        cb.iload(2);
                        cb.iload(3);
                        cb.aload(4);
                        cb.aload(5);
                        cb.invokestatic(HOOKS, "clientHandleContainerInput", MTD_CLIENT_CONTAINER_INPUT);
                        cb.return_();
                    });
                }
                if ("handleInventoryButtonClick".equals(name) && "(II)V".equals(desc)) {
                    yield prepend(cb -> {
                        cb.aload(0);
                        cb.iload(1);
                        cb.iload(2);
                        cb.invokestatic(HOOKS, "clientHandleInventoryButtonClick", MTD_CLIENT_INV_BUTTON);
                        cb.return_();
                    });
                }
                yield null;
            }
            default -> null;
        };
    }

    @FunctionalInterface
    private interface HeadEmitter {
        void emit(CodeBuilder cb);
    }

    private static CodeTransform prepend(HeadEmitter emitter) {
        return new CodeTransform() {
            private boolean emitted = false;

            @Override
            public void atStart(CodeBuilder builder) {
                if (!emitted) {
                    emitted = true;
                    emitter.emit(builder);
                }
            }

            @Override
            public void accept(CodeBuilder builder, CodeElement element) {
                builder.with(element);
            }
        };
    }

    private static int widenFlags(Set<AccessFlag> flags, boolean makePublic, boolean clearFinal) {
        EnumSet<AccessFlag> copy = EnumSet.noneOf(AccessFlag.class);
        copy.addAll(flags);
        if (makePublic) {
            copy.remove(AccessFlag.PRIVATE);
            copy.remove(AccessFlag.PROTECTED);
            copy.add(AccessFlag.PUBLIC);
        }
        if (clearFinal) {
            copy.remove(AccessFlag.FINAL);
        }
        int mask = 0;
        for (AccessFlag f : copy) {
            mask |= f.mask();
        }
        return mask;
    }
}
