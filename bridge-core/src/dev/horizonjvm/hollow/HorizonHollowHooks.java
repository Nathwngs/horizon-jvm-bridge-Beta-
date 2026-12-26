package dev.horizonjvm.hollow;

import dev.horizonjvm.core.NativeBridge;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Static runtime trampoline invoked directly by bytecode injected into hollowed
 * Minecraft 26.3 classes by {@link BytecodeTransformer}.
 *
 * Lives in the bootstrap/parent classloader and uses {@code Object} signatures so
 * hollowed classes inside {@link HollowClassLoader} never suffer classloader linkage splits.
 * The child-loader runtime installs {@link RuntimeDelegate} once MC 26.3 boots.
 */
public final class HorizonHollowHooks {
    public interface RuntimeDelegate {
        void onRegistryRegister(Object registry, Object resourceKey, Object value);
        void onRegistryRegisterReturn(Object holder, Object registry, Object resourceKey, Object value);
        Object levelGetBlockState(Object level, Object blockPos);
        Object levelGetFluidState(Object level, Object blockPos);
        boolean levelSetBlock(Object level, Object blockPos, Object blockState, int flags, int maxDepth);
        Object levelGetBlockEntity(Object level, Object blockPos);
        void levelSetBlockEntity(Object level, Object blockEntity);
        void levelRemoveBlockEntity(Object level, Object blockPos);
        boolean levelIsClientSide(Object level);
        Object levelDimension(Object level);
        Object levelGetServer(Object level);
        Object levelGetEntities(Object level);

        int entityGetId(Object entity);
        UUID entityGetUuid(Object entity);
        double entityGetX(Object entity);
        double entityGetY(Object entity);
        double entityGetZ(Object entity);

        float livingGetHealth(Object living);
        void livingSetHealth(Object living, float health);

        void playerSendMessage(Object player, Object component, boolean overlay);
        OptionalInt playerOpenMenu(Object player, Object menuProvider);
        default void playerCloseContainer(Object player) {}
        boolean playerAddItem(Object player, Object itemStack);

        void commandSourceSendSuccess(Object source, Object componentSupplier, boolean broadcast);
        void commandSourceSendFailure(Object source, Object component);
        void commandSourceSendSystemMessage(Object source, Object component);
        Object commandSourceGetPlayer(Object source);
        Object commandSourceGetLevel(Object source);
        Object commandSourceGetServer(Object source);
        String commandSourceGetTextName(Object source);

        Object serverRegistryAccess(Object server);
        Object serverOverworld(Object server);
        Object serverGetLevel(Object server, Object dimensionKey);
        Object serverGetAllLevels(Object server);
        Object serverGetDataStorage(Object serverOrLevel);
        Object entityTeleportTransition(Object entity, Object teleportTransition);
        boolean entityTeleportTo(Object entity, Object targetLevel, double x, double y, double z, float yaw, float pitch);

        default void clientSetScreen(Object guiOrMc, Object screen) {}
        default Object clientPlaySound(Object soundManager, Object soundInstance) { return null; }
        default void clientBlurBackground(Object guiGraphics) {}
        default void clientAddParticle(Object level, Object particleOptions, double x, double y, double z, double dx, double dy, double dz) {}
        default void levelPlaySound(Object level, double x, double y, double z, Object soundHolder, float volume, float pitch) {}
        default void levelPlayEntitySound(Object level, Object targetEntity, Object soundHolder, float volume, float pitch) {}
        default int levelSendParticles(Object level, Object particleOptions, double x, double y, double z, int count, double dx, double dy, double dz, double speed) { return 0; }
        default boolean levelAddFreshEntity(Object level, Object entity) { return false; }
        default long levelGetSeed(Object level) { return 0L; }
        default int levelGetHeight(Object level, Object heightmapType, int x, int z) { return 64; }
        default List<?> chunkMapGetPlayers(Object chunkMap, Object chunkPos) { return Collections.emptyList(); }
        default void clientHandleContainerInput(Object gameMode, int containerId, int slotNum, int buttonNum, Object containerInput, Object player) {}
        default void clientHandleInventoryButtonClick(Object gameMode, int containerId, int buttonId) {}
        default void clientSendPacket(Object listener, Object packet) {}
        default void serverSendPacket(Object listener, Object packet) {}
        default Object serverGetProfilePermissions(Object server, Object nameAndId) { return null; }
        default void entityRemove(Object entity, Object reason) {}
        default void itemEntitySetItem(Object itemEntity, Object itemStack) {}
    }

    public record RegisteredRecord(String registryName, String entryId, Object value, String modHint) {}

    private static volatile boolean allowRegistryFreeze = false;
    private static volatile RuntimeDelegate delegate = null;

    // Identity-tracked proxy registries: only hollowed proxy instances bypass vanilla method bodies.
    private static final Map<Object, Boolean> HORIZON_LEVELS = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Object, Boolean> HORIZON_ENTITIES = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Object, Boolean> HORIZON_COMMAND_SOURCES = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final List<RegisteredRecord> REGISTERED = new CopyOnWriteArrayList<>();

    public static void setDelegate(RuntimeDelegate d) {
        delegate = d;
    }

    public static RuntimeDelegate getDelegate() {
        return delegate;
    }

    public static void setAllowRegistryFreeze(boolean allow) {
        allowRegistryFreeze = allow;
    }

    public static boolean shouldAllowRegistryFreeze(Object registry) {
        return allowRegistryFreeze;
    }

    public static void markHorizonLevel(Object level) {
        if (level != null) HORIZON_LEVELS.put(level, Boolean.TRUE);
    }

    public static boolean isHorizonLevel(Object level) {
        return level != null && Boolean.TRUE.equals(HORIZON_LEVELS.get(level));
    }

    public static void markHorizonEntity(Object entity) {
        if (entity != null) HORIZON_ENTITIES.put(entity, Boolean.TRUE);
    }

    public static boolean isHorizonEntity(Object entity) {
        return entity != null && Boolean.TRUE.equals(HORIZON_ENTITIES.get(entity));
    }

    public static void markHorizonCommandSource(Object source) {
        if (source != null) HORIZON_COMMAND_SOURCES.put(source, Boolean.TRUE);
    }

    public static boolean isHorizonCommandSource(Object source) {
        return source != null && Boolean.TRUE.equals(HORIZON_COMMAND_SOURCES.get(source));
    }

    public static List<RegisteredRecord> registeredRecords() {
        return REGISTERED;
    }

    public static void recordRegistration(String registryName, String entryId, Object value, String modHint) {
        REGISTERED.add(new RegisteredRecord(registryName, entryId, value, modHint));
    }

    // ---- Bytecode trampolines ----

    public static void onRegistryRegister(Object registry, Object resourceKey, Object value) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.onRegistryRegister(registry, resourceKey, value);
        }
    }

    public static void onRegistryRegisterReturn(Object holder, Object registry, Object resourceKey, Object value) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.onRegistryRegisterReturn(holder, registry, resourceKey, value);
        }
    }

    public static Object levelGetBlockState(Object level, Object blockPos) {
        RuntimeDelegate d = delegate;
        if (d == null) {
            throw new IllegalStateException("HorizonHollowHooks delegate not installed");
        }
        return d.levelGetBlockState(level, blockPos);
    }

    public static Object levelGetFluidState(Object level, Object blockPos) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetFluidState(level, blockPos) : null;
    }

    public static boolean levelSetBlock(Object level, Object blockPos, Object blockState, int flags, int maxDepth) {
        RuntimeDelegate d = delegate;
        return d != null && d.levelSetBlock(level, blockPos, blockState, flags, maxDepth);
    }

    public static Object levelGetBlockEntity(Object level, Object blockPos) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetBlockEntity(level, blockPos) : null;
    }

    public static void levelSetBlockEntity(Object level, Object blockEntity) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.levelSetBlockEntity(level, blockEntity);
        }
    }

    public static void levelRemoveBlockEntity(Object level, Object blockPos) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.levelRemoveBlockEntity(level, blockPos);
        }
    }

    public static boolean levelIsClientSide(Object level) {
        RuntimeDelegate d = delegate;
        return d != null && d.levelIsClientSide(level);
    }

    public static Object levelDimension(Object level) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelDimension(level) : null;
    }

    public static Object levelGetServer(Object level) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetServer(level) : null;
    }

    public static Object levelGetEntities(Object level) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetEntities(level) : null;
    }

    public static int entityGetId(Object entity) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityGetId(entity) : 0;
    }

    public static UUID entityGetUuid(Object entity) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityGetUuid(entity) : new UUID(0L, 0L);
    }

    public static double entityGetX(Object entity) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityGetX(entity) : 0.0;
    }

    public static double entityGetY(Object entity) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityGetY(entity) : 0.0;
    }

    public static double entityGetZ(Object entity) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityGetZ(entity) : 0.0;
    }

    public static float livingGetHealth(Object living) {
        RuntimeDelegate d = delegate;
        return d != null ? d.livingGetHealth(living) : 20.0f;
    }

    public static void livingSetHealth(Object living, float health) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.livingSetHealth(living, health);
        }
    }

    public static void playerSendMessage(Object player, Object component, boolean overlay) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.playerSendMessage(player, component, overlay);
        } else {
            NativeBridge.logInfo("[playerSendMessage] " + component);
        }
    }

    public static OptionalInt playerOpenMenu(Object player, Object menuProvider) {
        RuntimeDelegate d = delegate;
        return d != null ? d.playerOpenMenu(player, menuProvider) : OptionalInt.empty();
    }

    public static void playerCloseContainer(Object player) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.playerCloseContainer(player);
        }
    }

    public static boolean playerAddItem(Object player, Object itemStack) {
        RuntimeDelegate d = delegate;
        return d != null && d.playerAddItem(player, itemStack);
    }

    public static void commandSourceSendSuccess(Object source, Object componentSupplier, boolean broadcast) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.commandSourceSendSuccess(source, componentSupplier, broadcast);
        }
    }

    public static void commandSourceSendFailure(Object source, Object component) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.commandSourceSendFailure(source, component);
        }
    }

    public static void commandSourceSendSystemMessage(Object source, Object component) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.commandSourceSendSystemMessage(source, component);
        }
    }

    public static Object commandSourceGetPlayer(Object source) {
        RuntimeDelegate d = delegate;
        return d != null ? d.commandSourceGetPlayer(source) : null;
    }

    public static Object commandSourceGetLevel(Object source) {
        RuntimeDelegate d = delegate;
        return d != null ? d.commandSourceGetLevel(source) : null;
    }

    public static Object commandSourceGetServer(Object source) {
        RuntimeDelegate d = delegate;
        return d != null ? d.commandSourceGetServer(source) : null;
    }

    public static String commandSourceGetTextName(Object source) {
        RuntimeDelegate d = delegate;
        return d != null ? d.commandSourceGetTextName(source) : "Server";
    }

    public static Object serverRegistryAccess(Object server) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverRegistryAccess(server) : null;
    }

    public static Object serverOverworld(Object server) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverOverworld(server) : null;
    }

    public static Object serverGetDataStorage(Object serverOrLevel) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverGetDataStorage(serverOrLevel) : null;
    }

    public static Object serverGetLevel(Object server, Object dimensionKey) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverGetLevel(server, dimensionKey) : null;
    }

    public static Object serverGetAllLevels(Object server) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverGetAllLevels(server) : java.util.Collections.emptyList();
    }

    public static Object entityTeleportTransition(Object entity, Object teleportTransition) {
        RuntimeDelegate d = delegate;
        return d != null ? d.entityTeleportTransition(entity, teleportTransition) : entity;
    }

    public static boolean entityTeleportTo(Object entity, Object targetLevel, double x, double y, double z, float yaw, float pitch) {
        RuntimeDelegate d = delegate;
        return d != null && d.entityTeleportTo(entity, targetLevel, x, y, z, yaw, pitch);
    }

    /**
     * Null-safe guard for MC 26.3 SavedDataStorage.readTagFromDisk when Fabric mods register
     * SavedDataType with DataFixTypes == null.
     */
    public static Object safeDataFixUpdate(Object dataFixType, Object fixerUpper, Object tag, int fromVer, int toVer) {
        if (dataFixType == null || fixerUpper == null) {
            return tag;
        }
        try {
            for (var m : dataFixType.getClass().getMethods()) {
                if ("update".equals(m.getName()) && m.getParameterCount() == 4) {
                    return m.invoke(dataFixType, fixerUpper, tag, fromVer, toVer);
                }
            }
        } catch (Throwable ignored) {}
        return tag;
    }

    public static void clientSetScreen(Object guiOrMc, Object screen) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientSetScreen(guiOrMc, screen);
        }
    }

    public static Object clientPlaySound(Object soundManager, Object soundInstance) {
        RuntimeDelegate d = delegate;
        return d != null ? d.clientPlaySound(soundManager, soundInstance) : null;
    }

    public static void clientBlurBackground(Object guiGraphics) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientBlurBackground(guiGraphics);
        }
    }

    public static void clientAddParticle(Object level, Object particleOptions, double x, double y, double z, double dx, double dy, double dz) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientAddParticle(level, particleOptions, x, y, z, dx, dy, dz);
        }
    }

    public static void levelPlaySound(Object level, double x, double y, double z, Object soundHolder, float volume, float pitch) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.levelPlaySound(level, x, y, z, soundHolder, volume, pitch);
        }
    }

    public static void levelPlayEntitySound(Object level, Object targetEntity, Object soundHolder, float volume, float pitch) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.levelPlayEntitySound(level, targetEntity, soundHolder, volume, pitch);
        }
    }

    public static int levelSendParticles(
        Object level, Object particleOptions, double x, double y, double z,
        int count, double dx, double dy, double dz, double speed
    ) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            return d.levelSendParticles(level, particleOptions, x, y, z, count, dx, dy, dz, speed);
        }
        return 0;
    }

    public static boolean levelAddFreshEntity(Object level, Object entity) {
        RuntimeDelegate d = delegate;
        return d != null && d.levelAddFreshEntity(level, entity);
    }

    public static long levelGetSeed(Object level) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetSeed(level) : 0L;
    }

    public static int levelGetHeight(Object level, Object heightmapType, int x, int z) {
        RuntimeDelegate d = delegate;
        return d != null ? d.levelGetHeight(level, heightmapType, x, z) : 64;
    }

    public static List<?> chunkMapGetPlayers(Object chunkMap, Object chunkPos) {
        RuntimeDelegate d = delegate;
        return d != null ? d.chunkMapGetPlayers(chunkMap, chunkPos) : Collections.emptyList();
    }

    public static void clientHandleContainerInput(Object gameMode, int containerId, int slotNum, int buttonNum, Object containerInput, Object player) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientHandleContainerInput(gameMode, containerId, slotNum, buttonNum, containerInput, player);
        }
    }

    public static void clientHandleInventoryButtonClick(Object gameMode, int containerId, int buttonId) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientHandleInventoryButtonClick(gameMode, containerId, buttonId);
        }
    }

    public static void clientSendPacket(Object listener, Object packet) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.clientSendPacket(listener, packet);
        }
    }

    public static void serverSendPacket(Object listener, Object packet) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.serverSendPacket(listener, packet);
        }
    }

    public static Object serverGetProfilePermissions(Object server, Object nameAndId) {
        RuntimeDelegate d = delegate;
        return d != null ? d.serverGetProfilePermissions(server, nameAndId) : null;
    }

    public static void entityRemove(Object entity, Object reason) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.entityRemove(entity, reason);
        }
    }

    public static void itemEntitySetItem(Object itemEntity, Object itemStack) {
        RuntimeDelegate d = delegate;
        if (d != null) {
            d.itemEntitySetItem(itemEntity, itemStack);
        }
    }

    private static final java.util.Set<Integer> PRESSED_KEYS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void setClientKeyDown(int glfwKey, boolean down) {
        if (down) PRESSED_KEYS.add(glfwKey);
        else PRESSED_KEYS.remove(glfwKey);
    }

    public static void clearClientKeys() {
        PRESSED_KEYS.clear();
    }

    public static boolean clientIsKeyDown(int glfwKey) {
        return PRESSED_KEYS.contains(glfwKey);
    }

    public static void runEventLoopTask(Runnable task) {
        if (task == null) return;
        try {
            task.run();
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            StackTraceElement[] st = root.getStackTrace();
            StringBuilder where = new StringBuilder();
            for (int i = 0; i < Math.min(5, st.length); i++) {
                where.append(i == 0 ? " @ " : " <- ").append(st[i]);
            }
            NativeBridge.logWarn("[EventLoop] Task threw " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            throw t;
        }
    }

    // ---- Universal NeoForge SidedThreadGroups Virtual Side Scope ----
    public interface SideScope extends AutoCloseable {
        @Override
        void close();
    }

    private static volatile ThreadGroup SERVER_THREAD_GROUP = null;
    private static volatile ThreadGroup CLIENT_THREAD_GROUP = null;
    private static final ThreadLocal<ThreadGroup> OVERRIDE_THREAD_GROUP = new ThreadLocal<>();

    public static void setServerThreadGroup(ThreadGroup group) {
        SERVER_THREAD_GROUP = group;
    }

    public static void setClientThreadGroup(ThreadGroup group) {
        CLIENT_THREAD_GROUP = group;
    }

    public static ThreadGroup currentThreadGroup(Thread t) {
        if (t == Thread.currentThread()) {
            ThreadGroup override = OVERRIDE_THREAD_GROUP.get();
            if (override != null) return override;
        }
        return t != null ? t.getThreadGroup() : null;
    }

    public static SideScope enterServerSide() {
        ThreadGroup prev = OVERRIDE_THREAD_GROUP.get();
        ThreadGroup srv = SERVER_THREAD_GROUP;
        if (srv != null) OVERRIDE_THREAD_GROUP.set(srv);
        return () -> {
            if (prev == null) OVERRIDE_THREAD_GROUP.remove();
            else OVERRIDE_THREAD_GROUP.set(prev);
        };
    }

    public static SideScope enterClientSide() {
        ThreadGroup prev = OVERRIDE_THREAD_GROUP.get();
        ThreadGroup cli = CLIENT_THREAD_GROUP;
        if (cli != null) OVERRIDE_THREAD_GROUP.set(cli);
        else OVERRIDE_THREAD_GROUP.remove();
        return () -> {
            if (prev == null) OVERRIDE_THREAD_GROUP.remove();
            else OVERRIDE_THREAD_GROUP.set(prev);
        };
    }

    // ---- Universal Fabric Registry Alias Table (`Registry.addAlias`) ----
    private static final java.util.Map<Object, java.util.Map<Object, Object>> REGISTRY_ALIASES =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    public static void registryAddAlias(Object registry, Object oldId, Object newId) {
        if (registry == null || oldId == null || newId == null) return;
        java.util.Map<Object, Object> map;
        synchronized (REGISTRY_ALIASES) {
            map = REGISTRY_ALIASES.computeIfAbsent(registry, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
        map.put(oldId, newId);
    }

    public static Object resolveRegistryAlias(Object registry, Object id) {
        if (registry == null || id == null) return id;
        java.util.Map<Object, Object> map;
        synchronized (REGISTRY_ALIASES) {
            map = REGISTRY_ALIASES.get(registry);
        }
        if (map == null || map.isEmpty()) return id;
        Object cur = id;
        for (int hops = 0; hops < 4; hops++) {
            Object next = map.get(cur);
            if (next == null || next.equals(cur)) break;
            cur = next;
        }
        return cur;
    }
}
