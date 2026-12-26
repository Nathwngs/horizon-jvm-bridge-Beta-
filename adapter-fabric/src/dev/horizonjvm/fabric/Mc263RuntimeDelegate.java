package dev.horizonjvm.fabric;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Lifecycle;
import dev.horizonjvm.core.MiniJson;
import dev.horizonjvm.core.NativeBridge;
import dev.horizonjvm.hollow.HorizonHollowHooks;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.util.datafix.DataFixers;
import sun.misc.Unsafe;

/**
 * Runtime delegate backing the hollowed Minecraft 26.3 boundary classes.
 *
 * Initializes real Mojang 26.3 registries via {@code Bootstrap.bootStrap()} while keeping
 * them unfrozen for mod registration, constructs lightweight hollowed proxy instances of
 * {@code MinecraftServer}, {@code ServerLevel}, {@code ServerPlayer}, and {@code LivingEntity},
 * and bridges all world/entity/player operations synchronously to Rust {@link NativeBridge}.
 */
public final class Mc263RuntimeDelegate implements HorizonHollowHooks.RuntimeDelegate {
    private static final Unsafe UNSAFE = acquireUnsafe();

    public record LevelMeta(String dimensionId, boolean clientSide, ResourceKey<Level> key) {}
    public record EntityMeta(String dimensionId, int entityId, UUID uuid, String name, double x, double y, double z) {}
    public record CommandSourceMeta(ServerPlayer player, ServerLevel level, String textName) {}
    public record MenuDestination(String name, String dimension, int x, int y, int z, String iconItem, Object targetObj) {}
    public record ActiveMenuSession(ServerPlayer player, AbstractContainerMenu menu, Map<Integer, MenuDestination> destinations) {}
    public record PendingRename(Object targetObj, long expiresAtMs) {}

    private final Map<Object, LevelMeta> levelMeta = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Object, EntityMeta> entityMeta = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Object, CommandSourceMeta> commandSourceMeta = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<String, ServerLevel> levelsByDim = new ConcurrentHashMap<>();
    private final Map<UUID, ServerPlayer> playersByUuid = new ConcurrentHashMap<>();
    private final List<ServerPlayer> onlinePlayersList = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Map<String, Map<Long, BlockEntity>> blockEntitiesByDim = new ConcurrentHashMap<>();
    private final Map<String, Map<Long, CompoundTag>> persistedBeTagsByDim = new ConcurrentHashMap<>();
    private final Map<UUID, CompoundTag> persistedPlayerData = new ConcurrentHashMap<>();
    private final Map<String, BlockState> stateSpecCache = new ConcurrentHashMap<>();
    private final Map<UUID, ActiveMenuSession> activeMenus = new ConcurrentHashMap<>();
    private final Map<UUID, PendingRename> pendingRenames = new ConcurrentHashMap<>();
    private final Map<String, String> modTranslations = new ConcurrentHashMap<>();
    private volatile HollowClientRuntime clientRuntime;
    private volatile ServerPlayer lastActivePlayer;
    private volatile dev.horizonjvm.mixin.MixinEngine mixinEngine;
    private final Map<String, Method> cachedTickMethods = new ConcurrentHashMap<>();

    public void setMixinEngine(dev.horizonjvm.mixin.MixinEngine engine) {
        this.mixinEngine = engine;
    }

    public void setClientRuntime(HollowClientRuntime rt) {
        this.clientRuntime = rt;
    }

    public HollowClientRuntime clientRuntime() {
        return clientRuntime;
    }

    public Map<String, String> getModTranslations() {
        return modTranslations;
    }

    public ServerPlayer getLastActivePlayer() {
        ServerPlayer sp = lastActivePlayer;
        if (sp != null) {
            syncEntityPos(sp);
        }
        return sp;
    }

    public void registerClientLevelMeta(Level clientLevel, String dimensionId) {
        String dim = (dimensionId != null && !dimensionId.isBlank()) ? dimensionId : "minecraft:overworld";
        Identifier parsed = Identifier.tryParse(dim);
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, parsed != null ? parsed : Identifier.withDefaultNamespace("overworld"));
        levelMeta.put(clientLevel, new LevelMeta(dim, true, key));
        setFieldSafe(Level.class, clientLevel, "dimension", key);
        setFieldSafe(Level.class, clientLevel, "isClientSide", true);
        setFieldSafe(Level.class, clientLevel, "random", RandomSource.create());
        setFieldSafe(Level.class, clientLevel, "thread", Thread.currentThread());
        setFieldSafe(Level.class, clientLevel, "biomeManager", createFallbackBiomeManager(dim));
        setFieldSafe(Level.class, clientLevel, "capturedBlockSnapshots", new java.util.ArrayList<>());
        if (clientLevel instanceof net.minecraft.client.multiplayer.ClientLevel cl) {
            try {
                if (cl.getLevelData() == null) {
                    net.minecraft.client.multiplayer.ClientLevel.ClientLevelData cld =
                        new net.minecraft.client.multiplayer.ClientLevel.ClientLevelData(
                            net.minecraft.world.Difficulty.NORMAL, false, false
                        );
                    cld.setGameTime(worldGameTime.get());
                    setFieldSafe(Level.class, cl, "levelData", cld);
                    setFieldSafe(net.minecraft.client.multiplayer.ClientLevel.class, cl, "clientLevelData", cld);
                }
            } catch (Throwable ignored) {}
        }
    }

    public void registerClientPlayerMeta(Entity clientPlayer, String dimensionId, int entityId, UUID uuid, String name) {
        String dim = (dimensionId != null && !dimensionId.isBlank()) ? dimensionId : "minecraft:overworld";
        EntityMeta prev = entityMeta.get(clientPlayer);
        double px = prev != null ? prev.x() : 0.0;
        double py = prev != null ? prev.y() : 64.0;
        double pz = prev != null ? prev.z() : 0.0;
        entityMeta.put(clientPlayer, new EntityMeta(dim, entityId, uuid, name != null ? name : "Player", px, py, pz));
    }

    public void refreshActivePlayerPos() {
        ServerPlayer sp = this.lastActivePlayer;
        if (sp != null) {
            refreshPlayerPos(sp, entityMeta.get(sp));
        }
    }

    public static void initLivingProxyFieldsPublic(LivingEntity entity, Level level, UUID uuid) {
        setFieldSafe(LivingEntity.class, entity, "equipment", new EntityEquipment());
        setFieldSafe(LivingEntity.class, entity, "activeEffects", new java.util.HashMap<>());
        setFieldSafe(LivingEntity.class, entity, "attributes", new net.minecraft.world.entity.ai.attributes.AttributeMap(Player.createAttributes().build()));
        setFieldSafe(Entity.class, entity, "level", level);
        setFieldSafe(Entity.class, entity, "position", new Vec3(0.0, 64.0, 0.0));
        setFieldSafe(Entity.class, entity, "deltaMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, entity, "knownMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, entity, "passengers", com.google.common.collect.ImmutableList.of());
        setFieldSafe(Entity.class, entity, "dimensions", net.minecraft.world.entity.EntityDimensions.scalable(0.6f, 1.8f));
        setFieldSafe(Entity.class, entity, "eyeHeight", 1.62f);
        setFieldSafe(Entity.class, entity, "blockPosition", new BlockPos(0, 64, 0));
        setFieldSafe(Entity.class, entity, "bb", new AABB(-0.3, 64.0, -0.3, 0.3, 65.8, 0.3));
        setFieldSafe(Entity.class, entity, "random", RandomSource.create());
        setFieldSafe(Entity.class, entity, "uuid", uuid);
        setFieldSafe(Entity.class, entity, "stringUUID", uuid.toString());
        initEntitySynchedData(entity);
    }
    private final AtomicInteger menuCounter = new AtomicInteger(1);
    private final AtomicInteger unnamedCounter = new AtomicInteger(1);
    private final java.util.concurrent.atomic.AtomicLong worldGameTime = new java.util.concurrent.atomic.AtomicLong(1L);
    private volatile Object neoForgeSupport;

    public void setNeoForgeSupport(Object neoForgeSupport) {
        this.neoForgeSupport = neoForgeSupport;
    }

    public void advanceWorldTime() {
        long t = worldGameTime.incrementAndGet();
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null && crt.clientLevel() != null) {
            try {
                net.minecraft.client.multiplayer.ClientLevel.ClientLevelData cld = crt.clientLevel().getLevelData();
                if (cld != null) cld.setGameTime(t);
            } catch (Throwable ignored) {}
        }
    }

    private net.minecraft.world.level.storage.ServerLevelData createServerLevelDataProxy() {
        return (net.minecraft.world.level.storage.ServerLevelData) java.lang.reflect.Proxy.newProxyInstance(
            net.minecraft.world.level.storage.ServerLevelData.class.getClassLoader(),
            new Class<?>[] { net.minecraft.world.level.storage.ServerLevelData.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getGameTime", "getDayTime" -> worldGameTime.get();
                case "getDifficulty" -> net.minecraft.world.Difficulty.NORMAL;
                case "getLevelName" -> "Horizon";
                case "getGameType" -> net.minecraft.world.level.GameType.CREATIVE;
                case "getRespawnData" -> net.minecraft.world.level.storage.LevelData.RespawnData.DEFAULT;
                case "toString" -> "HorizonServerLevelData";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && args[0] == proxy;
                default -> {
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) yield false;
                    if (rt == int.class) yield 0;
                    if (rt == long.class) yield 0L;
                    if (rt == float.class) yield 0.0f;
                    if (rt == double.class) yield 0.0;
                    if (rt == String.class) yield "";
                    yield null;
                }
            }
        );
    }

    private volatile MinecraftServer serverProxy;
    private volatile RegistryAccess.Frozen cachedRegistryAccess;
    private volatile Path baseSavedDataDir = Path.of(".horizon-saved-data");
    private volatile Path savedDataDir = Path.of(".horizon-saved-data");
    private volatile SavedDataStorage savedDataStorage;
    private volatile net.minecraft.world.item.crafting.RecipeManager recipeManager;
    private volatile boolean worldSessionActive = false;

    public net.minecraft.world.item.crafting.RecipeManager recipeManager() {
        return recipeManager;
    }
    private volatile boolean recordingModRegistrations = false;
    private volatile String activeModId = "unknown";

    public Mc263RuntimeDelegate() {}

    public void bootVanilla263() {
        HorizonHollowHooks.setDelegate(this);
        // Allow vanilla Bootstrap to bind all intrusive holders cleanly, then unfreeze for mods.
        HorizonHollowHooks.setAllowRegistryFreeze(true);

        long t0 = System.nanoTime();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        unfreezeAllBuiltInRegistries();
        NativeBridge.logInfo(
            "Booted real Minecraft 26.3 BuiltInRegistries in " + ms + " ms"
                + " (blocks=" + BuiltInRegistries.BLOCK.size()
                + ", items=" + BuiltInRegistries.ITEM.size()
                + ", menus=" + BuiltInRegistries.MENU.size()
                + ", blockEntities=" + BuiltInRegistries.BLOCK_ENTITY_TYPE.size() + ")"
        );
        this.serverProxy = allocateProxy(DedicatedServer.class);
        HorizonHollowHooks.markHorizonLevel(this.serverProxy);
        setFieldSafe(MinecraftServer.class, this.serverProxy, "scoreboard", new ServerScoreboard(this.serverProxy));
        setFieldSafe(MinecraftServer.class, this.serverProxy, "tickRateManager", new net.minecraft.server.ServerTickRateManager(this.serverProxy));
        setFieldSafe(MinecraftServer.class, this.serverProxy, "effectiveRespawnData", net.minecraft.world.level.storage.LevelData.RespawnData.DEFAULT);
        try {
            DedicatedPlayerList pl = allocateProxy(DedicatedPlayerList.class);
            setFieldSafe(PlayerList.class, pl, "server", this.serverProxy);
            setFieldSafe(PlayerList.class, pl, "players", this.onlinePlayersList);
            setFieldSafe(PlayerList.class, pl, "playersView", Collections.unmodifiableList(this.onlinePlayersList));
            setFieldSafe(PlayerList.class, pl, "playersByUUID", this.playersByUuid);
            setFieldSafe(PlayerList.class, pl, "playerPermissions", new ConcurrentHashMap<>());
            net.minecraft.server.players.ServerOpList opList = allocateProxy(net.minecraft.server.players.ServerOpList.class);
            setFieldSafe(net.minecraft.server.players.StoredUserList.class, opList, "map", new HashMap<>());
            setFieldSafe(PlayerList.class, pl, "ops", opList);
            setFieldSafe(MinecraftServer.class, this.serverProxy, "playerList", pl);
        } catch (Throwable ignored) {}
    }

    public void unfreezeAllBuiltInRegistries() {
        try {
            Class<?> mappedCls = Class.forName("net.minecraft.core.MappedRegistry", false, BuiltInRegistries.class.getClassLoader());
            Field frozenField = mappedCls.getDeclaredField("frozen");
            frozenField.setAccessible(true);
            Field intrusiveField = mappedCls.getDeclaredField("unregisteredIntrusiveHolders");
            intrusiveField.setAccessible(true);

            // Registries that use intrusive holders in vanilla MC 26.3
            Set<Object> intrusiveRegistries = Collections.newSetFromMap(new IdentityHashMap<>());
            intrusiveRegistries.add(BuiltInRegistries.BLOCK);
            intrusiveRegistries.add(BuiltInRegistries.ITEM);
            intrusiveRegistries.add(BuiltInRegistries.ENTITY_TYPE);
            intrusiveRegistries.add(BuiltInRegistries.BLOCK_ENTITY_TYPE);
            intrusiveRegistries.add(BuiltInRegistries.FLUID);
            intrusiveRegistries.add(BuiltInRegistries.GAME_EVENT);

            int unfrozen = 0;
            for (Object reg : BuiltInRegistries.REGISTRY) {
                if (mappedCls.isInstance(reg)) {
                    frozenField.setBoolean(reg, false);
                    if (intrusiveRegistries.contains(reg) && intrusiveField.get(reg) == null) {
                        intrusiveField.set(reg, new IdentityHashMap<>());
                    }
                    unfrozen++;
                }
            }
            NativeBridge.logInfo("Unfroze " + unfrozen + " BuiltInRegistries for dynamic mod registration");
        } catch (Throwable t) {
            throw new RuntimeException("Failed unfreezing BuiltInRegistries", t);
        }
    }

    public void refreezeAllBuiltInRegistries() {
        refreezeAllBuiltInRegistries(List.of());
    }

    public void refreezeAllBuiltInRegistries(List<Path> modJars) {
        HorizonHollowHooks.setAllowRegistryFreeze(true);
        try {
            Class<?> mappedCls = Class.forName("net.minecraft.core.MappedRegistry", false, BuiltInRegistries.class.getClassLoader());
            Field frozenField = mappedCls.getDeclaredField("frozen");
            frozenField.setAccessible(true);
            Field intrusiveField = mappedCls.getDeclaredField("unregisteredIntrusiveHolders");
            intrusiveField.setAccessible(true);

            // Load real datapack tags (`data/<ns>/tags/<reg>/<path>.json`) BEFORE freezing so MappedRegistry.bindTags succeeds!
            List<Path> dataJars = collectAllDataJars(modJars);
            bindRealModTags(dataJars);

            for (Object reg : BuiltInRegistries.REGISTRY) {
                if (mappedCls.isInstance(reg)) {
                    frozenField.setBoolean(reg, true);
                    intrusiveField.set(reg, null);
                }
            }
            // Bind real MC 26.3 DataComponentInitializers for every newly registered mod item!
            var access = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            Field listField = BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.getClass().getDeclaredField("initializers");
            listField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var entries = (java.util.List<Object>) listField.get(BuiltInRegistries.DATA_COMPONENT_INITIALIZERS);
            var keyMethod = Class.forName("net.minecraft.core.component.DataComponentInitializers$InitializerEntry", false, BuiltInRegistries.class.getClassLoader()).getDeclaredMethod("key");
            keyMethod.setAccessible(true);
            var runMethod = Class.forName("net.minecraft.core.component.DataComponentInitializers$InitializerEntry", false, BuiltInRegistries.class.getClassLoader())
                .getDeclaredMethod("run", net.minecraft.core.component.DataComponentMap.Builder.class, net.minecraft.core.HolderLookup.Provider.class);
            runMethod.setAccessible(true);
            Map<net.minecraft.resources.ResourceKey<?>, net.minecraft.core.component.DataComponentMap.Builder> byKey = new java.util.LinkedHashMap<>();
            for (Object entry : entries) {
                var key = (net.minecraft.resources.ResourceKey<?>) keyMethod.invoke(entry);
                var builder = byKey.computeIfAbsent(key, k -> net.minecraft.core.component.DataComponentMap.builder());
                try {
                    runMethod.invoke(entry, builder, access);
                } catch (Throwable ignored) {}
            }
            int boundItems = 0;
            for (var e : byKey.entrySet()) {
                var key = e.getKey();
                if (Registries.ITEM.equals(key.registryKey())) {
                    @SuppressWarnings("unchecked")
                    var opt = BuiltInRegistries.ITEM.get((net.minecraft.resources.ResourceKey<net.minecraft.world.item.Item>) key);
                    if (opt.isPresent()) {
                        opt.get().bindComponents(e.getValue().build());
                        boundItems++;
                    }
                }
            }
            NativeBridge.logInfo("Bound MC 26.3 DataComponents for " + boundItems + " item(s)");

            // Load real datapack recipes from vanilla MC, NeoForge & all mod jars into MinecraftServer.RecipeManager!
            loadDatapackRecipes(dataJars);
            loadModTranslations(modJars);
        } catch (Throwable t) {
            NativeBridge.logWarn("Non-fatal refreeze/component-bind warning: " + t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void bindRealModTags(List<Path> modJars) {
        try {
            Map<String, ResourceKey<? extends Registry<?>>> dirToReg = Map.of(
                "block", Registries.BLOCK,
                "blocks", Registries.BLOCK,
                "item", Registries.ITEM,
                "items", Registries.ITEM,
                "entity_type", Registries.ENTITY_TYPE,
                "entity_types", Registries.ENTITY_TYPE,
                "fluid", Registries.FLUID,
                "fluids", Registries.FLUID,
                "game_event", Registries.GAME_EVENT,
                "game_events", Registries.GAME_EVENT
            );

            // regKey -> (tagId -> list of raw entries ("ns:id" or "#ns:tag"))
            Map<ResourceKey<? extends Registry<?>>, Map<Identifier, List<String>>> rawTags = new HashMap<>();
            int tagFileCount = 0;

            if (modJars != null) {
                for (Path jarPath : modJars) {
                    if (jarPath == null || !Files.isRegularFile(jarPath)) continue;
                    try (JarFile jar = new JarFile(jarPath.toFile())) {
                        Enumeration<JarEntry> entries = jar.entries();
                        while (entries.hasMoreElements()) {
                            JarEntry entry = entries.nextElement();
                            if (entry.isDirectory()) continue;
                            String name = entry.getName();
                            if (!name.startsWith("data/") || !name.endsWith(".json")) continue;
                            String[] parts = name.split("/", 5);
                            if (parts.length < 5 || !"tags".equals(parts[2])) continue;
                            String ns = parts[1];
                            ResourceKey<? extends Registry<?>> regKey = dirToReg.get(parts[3]);
                            if (regKey == null) continue;
                            String relPath = parts[4].substring(0, parts[4].length() - ".json".length());
                            Identifier tagId = Identifier.tryParse(ns + ":" + relPath);
                            if (tagId == null) continue;

                            String json = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                            Map<String, Object> obj = MiniJson.parseObject(json);
                            List<Object> values = MiniJson.arr(obj, "values");
                            if (values == null) continue;
                            boolean replace = Boolean.TRUE.equals(obj.get("replace"));
                            List<String> bucket = rawTags
                                .computeIfAbsent(regKey, k -> new HashMap<>())
                                .computeIfAbsent(tagId, k -> new ArrayList<>());
                            if (replace) bucket.clear();
                            for (Object v : values) {
                                if (v instanceof String s && !s.isBlank()) {
                                    bucket.add(s);
                                } else if (v instanceof Map<?, ?> m && m.get("id") instanceof String s && !s.isBlank()) {
                                    bucket.add(s);
                                }
                            }
                            tagFileCount++;
                        }
                        // Also scan nested Jar-in-Jar data tags (e.g. fabric-convention-tags-v2 inside fabric-api.jar)
                        Enumeration<JarEntry> nestedEntries = jar.entries();
                        while (nestedEntries.hasMoreElements()) {
                            JarEntry ne = nestedEntries.nextElement();
                            if (ne.isDirectory() || !ne.getName().startsWith("META-INF/jars/") || !ne.getName().endsWith(".jar")) continue;
                            try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(jar.getInputStream(ne))) {
                                java.util.zip.ZipEntry ze;
                                while ((ze = zis.getNextEntry()) != null) {
                                    if (ze.isDirectory()) continue;
                                    String zname = ze.getName();
                                    if (!zname.startsWith("data/") || !zname.endsWith(".json")) continue;
                                    String[] zparts = zname.split("/", 5);
                                    if (zparts.length < 5 || !"tags".equals(zparts[2])) continue;
                                    ResourceKey<? extends Registry<?>> zRegKey = dirToReg.get(zparts[3]);
                                    if (zRegKey == null) continue;
                                    String zRel = zparts[4].substring(0, zparts[4].length() - ".json".length());
                                    Identifier zTagId = Identifier.tryParse(zparts[1] + ":" + zRel);
                                    if (zTagId == null) continue;
                                    String zJson = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                                    Map<String, Object> zObj = MiniJson.parseObject(zJson);
                                    List<Object> zVals = MiniJson.arr(zObj, "values");
                                    if (zVals == null) continue;
                                    boolean zRep = Boolean.TRUE.equals(zObj.get("replace"));
                                    List<String> zBucket = rawTags
                                        .computeIfAbsent(zRegKey, k -> new HashMap<>())
                                        .computeIfAbsent(zTagId, k -> new ArrayList<>());
                                    if (zRep) zBucket.clear();
                                    for (Object v : zVals) {
                                        if (v instanceof String s && !s.isBlank()) zBucket.add(s);
                                        else if (v instanceof Map<?, ?> m && m.get("id") instanceof String s && !s.isBlank()) zBucket.add(s);
                                    }
                                    tagFileCount++;
                                }
                            } catch (Throwable ignored) {}
                        }
                    } catch (Throwable ignored) {}
                }
            }

            // Expand nested `#ns:tag` references per registry and bind via real MappedRegistry.bindTags(...)
            // so BOTH `registry.get(TagKey)` (used by Ingredient/Recipe.CODEC) AND `holder.is(TagKey)` work!
            Field frozenField = net.minecraft.core.MappedRegistry.class.getDeclaredField("frozen");
            frozenField.setAccessible(true);
            Method refreshTagsMethod = net.minecraft.core.MappedRegistry.class.getDeclaredMethod("refreshTagsInHolders");
            refreshTagsMethod.setAccessible(true);
            int boundHolders = 0;
            int boundTagSets = 0;
            for (Object regObj : BuiltInRegistries.REGISTRY) {
                if (!(regObj instanceof net.minecraft.core.MappedRegistry<?> reg)) continue;
                Map<Identifier, List<String>> tagMap = rawTags.get(reg.key());
                Map<TagKey<?>, List<Holder<?>>> tagToHolders = new LinkedHashMap<>();
                if (tagMap != null && !tagMap.isEmpty()) {
                    for (Identifier tagId : tagMap.keySet()) {
                        TagKey<?> tagKey = TagKey.create((ResourceKey) reg.key(), tagId);
                        Set<Identifier> members = new LinkedHashSet<>();
                        expandTagMembers(tagId, tagMap, new HashSet<>(), members);
                        List<Holder<?>> holders = new ArrayList<>();
                        for (Identifier memberId : members) {
                            reg.get(memberId).ifPresent(holders::add);
                        }
                        if (!holders.isEmpty()) {
                            tagToHolders.put(tagKey, holders);
                            boundTagSets++;
                        }
                    }
                }
                boolean wasFrozen = frozenField.getBoolean(reg);
                if (wasFrozen) frozenField.setBoolean(reg, false);
                try {
                    if (!tagToHolders.isEmpty()) {
                        ((net.minecraft.core.MappedRegistry) reg).bindTags((Map) tagToHolders);
                        refreshTagsMethod.invoke(reg);
                    } else {
                        reg.bindAllTagsToEmpty();
                    }
                } finally {
                    if (wasFrozen) frozenField.setBoolean(reg, true);
                }
                boundHolders += reg.size();
            }
            NativeBridge.logInfo(
                "Bound datapack tags for " + boundHolders + " registry holder(s) ("
                    + boundTagSets + " active tag sets from " + tagFileCount + " tag file(s))"
            );
        } catch (Throwable t) {
            NativeBridge.logWarn("bindRealModTags warning: " + t);
        }
    }

    private List<Path> collectAllDataJars(List<Path> modJars) {
        List<Path> out = new ArrayList<>();
        try {
            Path mcDir = dev.horizonjvm.core.McClasspathResolver.locateMinecraftDir();
            String mcVer = dev.horizonjvm.core.McClasspathResolver.targetMcVersion();
            var resolved = dev.horizonjvm.core.McClasspathResolver.resolve(mcDir, mcVer);
            if (resolved != null && resolved.clientJar() != null && Files.isRegularFile(resolved.clientJar())) {
                out.add(resolved.clientJar());
            }
            if (this.neoForgeSupport != null) {
                var nf = dev.horizonjvm.core.McClasspathResolver.resolveNeoForge(mcDir, mcVer);
                if (nf != null && nf.neoForgeUniversalJar() != null && Files.isRegularFile(nf.neoForgeUniversalJar())
                    && !out.contains(nf.neoForgeUniversalJar())) {
                    out.add(nf.neoForgeUniversalJar());
                }
            }
        } catch (Throwable ignored) {}
        try {
            String fapiEnv = System.getenv("HORIZON_FABRIC_API");
            if (fapiEnv != null && !fapiEnv.isBlank()) {
                Path fp = Path.of(fapiEnv);
                if (Files.isRegularFile(fp) && !out.contains(fp)) out.add(fp);
            }
        } catch (Throwable ignored) {}
        try {
            java.security.CodeSource cs = SharedConstants.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path p = Path.of(cs.getLocation().toURI());
                if (Files.isRegularFile(p) && !out.contains(p)) out.add(p);
            }
        } catch (Throwable ignored) {}
        if (modJars != null) {
            for (Path p : modJars) {
                if (p != null && Files.isRegularFile(p) && !out.contains(p)) out.add(p);
            }
        }
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void loadDatapackRecipes(List<Path> dataJars) {
        try {
            long t0 = System.currentTimeMillis();
            RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
            var jsonOps = regAccess.createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
            Map<ResourceKey<net.minecraft.world.item.crafting.Recipe<?>>, net.minecraft.world.item.crafting.RecipeHolder<?>> byKey =
                new LinkedHashMap<>();

            for (Path jarPath : dataJars) {
                try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath.toFile())) {
                    var entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        String name = entry.getName();
                        if (entry.isDirectory() || !name.startsWith("data/") || !name.endsWith(".json")) continue;
                        String rest = name.substring("data/".length());
                        int slash1 = rest.indexOf('/');
                        if (slash1 <= 0) continue;
                        String ns = rest.substring(0, slash1);
                        String afterNs = rest.substring(slash1 + 1);
                        String prefix = afterNs.startsWith("recipe/") ? "recipe/"
                            : (afterNs.startsWith("recipes/") ? "recipes/" : null);
                        if (prefix == null) continue;
                        String relPath = afterNs.substring(prefix.length(), afterNs.length() - ".json".length());
                        if (relPath.isEmpty()) continue;

                        Identifier recipeId = Identifier.tryBuild(ns, relPath);
                        if (recipeId == null) continue;
                        try (java.io.InputStream in = jar.getInputStream(entry)) {
                            String jsonText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                            com.google.gson.JsonElement el = com.google.gson.JsonParser.parseString(jsonText);
                            var parsed = net.minecraft.world.item.crafting.Recipe.CODEC.parse(jsonOps, el);
                            var resOpt = parsed.result();
                            if (resOpt.isPresent()) {
                                Object val = resOpt.get();
                                net.minecraft.world.item.crafting.Recipe<?> recipe =
                                    (val instanceof Holder<?> h && h.value() instanceof net.minecraft.world.item.crafting.Recipe<?> hr)
                                        ? hr
                                        : (val instanceof net.minecraft.world.item.crafting.Recipe<?> rr ? rr : null);
                                if (recipe != null) {
                                    ResourceKey<net.minecraft.world.item.crafting.Recipe<?>> rk =
                                        ResourceKey.create(Registries.RECIPE, recipeId);
                                    byKey.put(rk, new net.minecraft.world.item.crafting.RecipeHolder<>(rk, recipe));
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
            }

            List<net.minecraft.world.item.crafting.RecipeHolder<?>> holders = new ArrayList<>(byKey.values());
            com.google.common.collect.ImmutableMultimap.Builder<
                net.minecraft.world.item.crafting.RecipeType<?>,
                net.minecraft.world.item.crafting.RecipeHolder<?>
            > byTypeBuilder = com.google.common.collect.ImmutableMultimap.builder();
            com.google.common.collect.ImmutableMap.Builder<
                ResourceKey<net.minecraft.world.item.crafting.Recipe<?>>,
                net.minecraft.world.item.crafting.RecipeHolder<?>
            > byKeyBuilder = com.google.common.collect.ImmutableMap.builder();
            for (var h : holders) {
                byTypeBuilder.put(h.value().getType(), h);
                byKeyBuilder.put(h.id(), h);
            }
            var recipeMapCtor = net.minecraft.world.item.crafting.RecipeMap.class.getDeclaredConstructor(
                com.google.common.collect.Multimap.class, Map.class
            );
            recipeMapCtor.setAccessible(true);
            net.minecraft.world.item.crafting.RecipeMap recipeMap =
                recipeMapCtor.newInstance(byTypeBuilder.build(), byKeyBuilder.build());
            net.minecraft.world.item.crafting.RecipeManager rm =
                allocateProxy(net.minecraft.world.item.crafting.RecipeManager.class);
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "recipes", recipeMap);
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "propertySets", Map.of());
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "stonecutterRecipes",
                net.minecraft.world.item.crafting.SelectableRecipe.SingleInputSet.empty());
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "allDisplays", List.of());
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "recipeToDisplay", Map.of());
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "learnableRecipes", holders);
            setFieldSafe(net.minecraft.world.item.crafting.RecipeManager.class, rm, "recipePriorities",
                new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>());
            rm.finalizeRecipeLoading(net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS);
            this.recipeManager = rm;

            net.minecraft.server.ReloadableServerResources rsr =
                allocateProxy(net.minecraft.server.ReloadableServerResources.class);
            setFieldSafe(net.minecraft.server.ReloadableServerResources.class, rsr, "recipes", rm);
            var reloadResCtor = net.minecraft.server.MinecraftServer.ReloadableResources.class.getDeclaredConstructor(
                net.minecraft.server.packs.resources.CloseableResourceManager.class,
                net.minecraft.server.ReloadableServerResources.class
            );
            reloadResCtor.setAccessible(true);
            net.minecraft.server.MinecraftServer.ReloadableResources reloadRes =
                reloadResCtor.newInstance(null, rsr);
            setFieldSafe(MinecraftServer.class, serverProxy, "resources", reloadRes);

            NativeBridge.logInfo(
                "Loaded " + holders.size() + " datapack recipe(s) into MinecraftServer.RecipeManager in "
                    + (System.currentTimeMillis() - t0) + " ms"
            );
        } catch (Throwable t) {
            NativeBridge.logWarn("loadDatapackRecipes warning: " + t);
        }
    }

    private void loadModTranslations(List<Path> modJars) {
        if (modJars == null) return;
        int loadedKeys = 0;
        for (Path jarPath : modJars) {
            if (jarPath == null || !Files.isRegularFile(jarPath)) continue;
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    if (!name.startsWith("assets/") || !name.endsWith("/lang/en_us.json")) continue;
                    String json = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                    Map<String, Object> obj = MiniJson.parseObject(json);
                    for (var e : obj.entrySet()) {
                        if (e.getValue() instanceof String s) {
                            modTranslations.put(e.getKey(), s);
                            loadedKeys++;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (loadedKeys > 0) {
            NativeBridge.logInfo("Loaded " + loadedKeys + " mod lang translation key(s) from en_us.json");
        }
    }

    private String resolveComponentText(Object component) {
        if (component instanceof Component c) {
            StringBuilder sb = new StringBuilder();
            appendComponentContents(c, sb);
            for (Component sib : c.getSiblings()) {
                sb.append(resolveComponentText(sib));
            }
            String out = sb.toString();
            if (!out.isEmpty()) return out;
            String rendered = c.getString();
            return rendered != null ? modTranslations.getOrDefault(rendered, rendered) : "";
        }
        String s = String.valueOf(component);
        return modTranslations.getOrDefault(s, s);
    }

    private void appendComponentContents(Component c, StringBuilder sb) {
        try {
            if (c.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents tc) {
                String key = tc.getKey();
                String tmpl = modTranslations.get(key);
                if (tmpl == null) {
                    tmpl = net.minecraft.locale.Language.getInstance().getOrDefault(key, key);
                }
                Object[] rawArgs = tc.getArgs();
                if (rawArgs != null && rawArgs.length > 0 && tmpl != null
                    && (tmpl.contains("%d") || tmpl.contains("%f") || tmpl.contains("%s") || tmpl.contains("%1$"))) {
                    Object[] fmtArgs = new Object[rawArgs.length];
                    for (int i = 0; i < rawArgs.length; i++) {
                        Object a = rawArgs[i];
                        fmtArgs[i] = (a instanceof Number) ? a : resolveComponentText(a);
                    }
                    try {
                        sb.append(String.format(java.util.Locale.ROOT, tmpl, fmtArgs));
                        return;
                    } catch (Throwable ignored) {}
                }
                if (tmpl != null) {
                    sb.append(tmpl);
                    return;
                }
            }
            // Non-translatable contents (PlainTextContents, etc.): visit contents only (siblings handled by caller)
            c.getContents().visitUnbounded(str -> {
                sb.append(modTranslations.getOrDefault(str, str));
                return java.util.Optional.empty();
            });
        } catch (Throwable ignored) {
            String rendered = c.getString();
            if (rendered != null) sb.append(rendered);
        }
    }

    private static void expandTagMembers(
        Identifier tagId,
        Map<Identifier, List<String>> tagMap,
        Set<Identifier> visiting,
        Set<Identifier> outMembers
    ) {
        if (!visiting.add(tagId)) return;
        List<String> raw = tagMap.get(tagId);
        if (raw == null) return;
        for (String item : raw) {
            if (item.startsWith("#")) {
                Identifier childTag = Identifier.tryParse(item.substring(1));
                if (childTag != null) {
                    expandTagMembers(childTag, tagMap, visiting, outMembers);
                }
            } else {
                Identifier entryId = Identifier.tryParse(item);
                if (entryId != null) {
                    outMembers.add(entryId);
                }
            }
        }
    }

    public void setActiveModId(String modId) {
        this.activeModId = modId;
        this.recordingModRegistrations = (modId != null);
    }

    public MinecraftServer server() {
        return serverProxy;
    }

    public List<ServerPlayer> onlinePlayers() {
        return onlinePlayersList;
    }

    private final Map<Object, ServerLevel> chunkMapToLevel = Collections.synchronizedMap(new IdentityHashMap<>());

    public ServerLevel levelFor(String dimensionId) {
        String dim = (dimensionId == null || dimensionId.isBlank()) ? "minecraft:overworld" : dimensionId;
        return levelsByDim.computeIfAbsent(dim, id -> {
            ServerLevel lvl = allocateProxy(ServerLevel.class);
            Identifier ident = Identifier.parse(id);
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, ident);
            initLevelProxyFields(lvl, id, key, serverProxy);
            levelMeta.put(lvl, new LevelMeta(id, false, key));
            HorizonHollowHooks.markHorizonLevel(lvl);
            return lvl;
        });
    }

    private void initLevelProxyFields(ServerLevel lvl, String dimId, ResourceKey<Level> key, MinecraftServer server) {
        boolean isNether = "minecraft:the_nether".equals(dimId);
        boolean isEnd = "minecraft:the_end".equals(dimId);
        int minY = (isNether || isEnd) ? 0 : -64;
        int height = (isNether || isEnd) ? 256 : 384;
        int logicalHeight = isNether ? 128 : height;
        DimensionType dimType = new DimensionType(
            isNether || isEnd,
            !isNether && !isEnd,
            isNether,
            isEnd,
            isNether ? 8.0 : 1.0,
            minY,
            height,
            logicalHeight,
            HolderSet.empty(),
            isNether ? 0.1f : 0.0f,
            new DimensionType.MonsterSettings(UniformInt.of(0, 7), 0),
            isEnd ? DimensionType.Skybox.END : (isNether ? DimensionType.Skybox.NONE : DimensionType.Skybox.OVERWORLD),
            isNether ? CardinalLighting.Type.NETHER : CardinalLighting.Type.DEFAULT,
            EnvironmentAttributeMap.EMPTY,
            HolderSet.empty(),
            Optional.empty()
        );
        setFieldSafe(Level.class, lvl, "dimensionTypeRegistration", Holder.direct(dimType));
        setFieldSafe(Level.class, lvl, "dimension", key);
        setFieldSafe(Level.class, lvl, "random", RandomSource.create());
        setFieldSafe(Level.class, lvl, "soundSeedGenerator", RandomSource.create());
        setFieldSafe(Level.class, lvl, "thread", Thread.currentThread());
        setFieldSafe(Level.class, lvl, "isClientSide", false);
        setFieldSafe(Level.class, lvl, "biomeManager", createFallbackBiomeManager(dimId));
        setFieldSafe(Level.class, lvl, "capturedBlockSnapshots", new java.util.ArrayList<>());
        setFieldSafe(Level.class, lvl, "neighborUpdater", new net.minecraft.world.level.redstone.CollectingNeighborUpdater(lvl, 1024));
        try {
            Class<?> clhCls = Class.forName(
                "net.neoforged.neoforge.capabilities.CapabilityListenerHolder",
                true,
                lvl.getClass().getClassLoader()
            );
            var ctor = clhCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            setFieldSafe(ServerLevel.class, lvl, "capListenerHolder", ctor.newInstance());
        } catch (Throwable ignored) {}
        net.minecraft.world.level.storage.ServerLevelData sld = createServerLevelDataProxy();
        setFieldSafe(Level.class, lvl, "levelData", sld);
        setFieldSafe(ServerLevel.class, lvl, "serverLevelData", sld);
        setFieldSafe(ServerLevel.class, lvl, "server", server);
        setFieldSafe(ServerLevel.class, lvl, "players", this.onlinePlayersList);
        setFieldSafe(ServerLevel.class, lvl, "dragonParts", new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
        try {
            ServerChunkCache scc = allocateProxy(ServerChunkCache.class);
            HorizonHollowHooks.markHorizonLevel(scc);
            net.minecraft.server.level.ChunkMap cm = allocateProxy(net.minecraft.server.level.ChunkMap.class);
            HorizonHollowHooks.markHorizonLevel(cm);
            setFieldSafe(net.minecraft.server.level.ChunkMap.class, cm, "level", lvl);
            setFieldSafe(net.minecraft.server.level.ChunkMap.class, cm, "entityMap", new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
            setFieldSafe(ServerChunkCache.class, scc, "chunkMap", cm);
            setFieldSafe(ServerChunkCache.class, scc, "level", lvl);
            chunkMapToLevel.put(cm, lvl);
            setFieldSafe(ServerLevel.class, lvl, "chunkSource", scc);
        } catch (Throwable ignored) {}
    }

    @Override
    public List<?> chunkMapGetPlayers(Object chunkMap, Object chunkPos) {
        ServerLevel lvl = chunkMapToLevel.get(chunkMap);
        LevelMeta lm = lvl != null ? levelMeta.get(lvl) : null;
        String targetDim = lm != null ? lm.dimensionId() : null;
        List<ServerPlayer> out = new ArrayList<>();
        for (ServerPlayer sp : onlinePlayersList) {
            if (targetDim == null) {
                out.add(sp);
                continue;
            }
            EntityMeta em = entityMeta.get(sp);
            if (em == null || targetDim.equals(em.dimensionId())) {
                out.add(sp);
            }
        }
        return out;
    }

    private static net.minecraft.world.level.biome.BiomeManager createFallbackBiomeManager(String dimId) {
        ResourceKey<net.minecraft.world.level.biome.Biome> biomeKey =
            "minecraft:the_nether".equals(dimId) ? net.minecraft.world.level.biome.Biomes.NETHER_WASTES
            : "minecraft:the_end".equals(dimId) ? net.minecraft.world.level.biome.Biomes.THE_END
            : net.minecraft.world.level.biome.Biomes.PLAINS;
        Holder<net.minecraft.world.level.biome.Biome> holder;
        try {
            net.minecraft.world.level.biome.Biome biomeProxy = allocateProxy(net.minecraft.world.level.biome.Biome.class);
            Holder.Reference<net.minecraft.world.level.biome.Biome> ref = Holder.Reference.createStandAlone(null, biomeKey);
            Method bindVal = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
            bindVal.setAccessible(true);
            bindVal.invoke(ref, biomeProxy);
            holder = ref;
        } catch (Throwable ignored) {
            holder = Holder.direct(allocateProxy(net.minecraft.world.level.biome.Biome.class));
        }
        final Holder<net.minecraft.world.level.biome.Biome> resolved = holder;
        return new net.minecraft.world.level.biome.BiomeManager((x, y, z) -> resolved, 0L);
    }

    public ServerPlayer playerFor(String dimensionId, int entityId, long uuidHi, long uuidLo, String name) {
        UUID uuid = new UUID(uuidHi, uuidLo);
        String dim = (dimensionId != null && !dimensionId.isBlank()) ? dimensionId : "minecraft:overworld";
        String safeName = (name != null && !name.isBlank()) ? name : "Player";
        ServerLevel level = levelFor(dim);
        ServerPlayer player = playersByUuid.computeIfAbsent(uuid, u -> {
            ServerPlayer p = allocateProxy(ServerPlayer.class);
            initPlayerProxyFields(p, level, u, safeName);
            HorizonHollowHooks.markHorizonEntity(p);
            restorePlayerPersistentData(p, u);
            onlinePlayersList.add(p);
            return p;
        });
        setFieldSafe(Entity.class, player, "level", level);
        entityMeta.put(player, new EntityMeta(dim, entityId, uuid, safeName, 0.0, 64.0, 0.0));
        this.lastActivePlayer = player;
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null) {
            crt.syncLocalPlayerIdentity(dim, entityId, uuid, safeName);
        }
        syncPlayerVitals(player);
        return player;
    }

    private record VitalsSnapshot(
        int xpLevel,
        float xpProgress,
        int foodLevel,
        float saturation,
        float exhaustion
    ) {}

    private final Map<UUID, VitalsSnapshot> lastSyncedVitals = new ConcurrentHashMap<>();

    public void syncAllOnlinePlayersVitals() {
        for (ServerPlayer sp : onlinePlayersList) {
            syncPlayerVitals(sp);
        }
    }

    public void syncPlayerVitals(ServerPlayer player) {
        if (player == null) return;
        EntityMeta meta = entityMeta.get(player);
        if (meta == null) return;
        UUID uuid = meta.uuid();
        long hi = uuid.getMostSignificantBits();
        long lo = uuid.getLeastSignificantBits();
        NativeBridge.PlayerVitals v = NativeBridge.getPlayerVitals(hi, lo);
        if (v == null) {
            // Legacy fallback when only creative flag is available
            Boolean creative = NativeBridge.isPlayerCreative(hi, lo);
            if (creative != null) {
                applyPlayerCreativeMode(player, creative);
            }
            return;
        }
        try {
            player.experienceLevel = Math.max(0, v.xpLevel());
            player.experienceProgress = Math.max(0.0f, Math.min(1.0f, v.xpProgress()));
            player.totalExperience = Math.max(0, v.xpTotal());
            applyPlayerCreativeMode(player, v.creative());
            net.minecraft.world.food.FoodData fd = player.getFoodData();
            if (fd != null) {
                fd.setFoodLevel(v.foodLevel());
                fd.setSaturation(v.saturation());
                setFieldSafe(net.minecraft.world.food.FoodData.class, fd, "exhaustionLevel", v.exhaustion());
            }
            String liveDim = v.dimension();
            if (liveDim != null && !liveDim.isBlank() && !liveDim.equals(meta.dimensionId())) {
                ServerLevel newLevel = levelFor(liveDim);
                setFieldSafe(Entity.class, player, "level", newLevel);
                entityMeta.put(player, new EntityMeta(
                    liveDim, meta.entityId(), meta.uuid(), meta.name(), meta.x(), meta.y(), meta.z()
                ));
            }
            lastSyncedVitals.put(uuid, new VitalsSnapshot(
                player.experienceLevel,
                player.experienceProgress,
                v.foodLevel(),
                v.saturation(),
                v.exhaustion()
            ));
            if (player == this.lastActivePlayer && this.clientRuntime != null) {
                this.clientRuntime.syncLocalPlayerVitals(
                    player.experienceLevel,
                    player.experienceProgress,
                    player.totalExperience,
                    v.foodLevel(),
                    v.saturation(),
                    v.exhaustion(),
                    v.creative(),
                    liveDim
                );
            }
        } catch (Throwable ignored) {}
    }

    private static void applyPlayerCreativeMode(ServerPlayer player, boolean creative) {
        try {
            Abilities ab = player.getAbilities();
            if (ab != null) {
                ab.instabuild = creative;
                ab.mayBuild = true;
            }
            if (player.gameMode != null) {
                setFieldSafe(
                    net.minecraft.server.level.ServerPlayerGameMode.class,
                    player.gameMode,
                    "gameModeForPlayer",
                    creative ? net.minecraft.world.level.GameType.CREATIVE : net.minecraft.world.level.GameType.SURVIVAL
                );
            }
        } catch (Throwable ignored) {}
    }

    public void flushDirtyVitalsToHorizon(ServerPlayer player) {
        if (player == null) return;
        EntityMeta meta = entityMeta.get(player);
        if (meta == null) return;
        UUID uuid = meta.uuid();
        VitalsSnapshot prev = lastSyncedVitals.get(uuid);
        if (prev == null) return;
        long hi = uuid.getMostSignificantBits();
        long lo = uuid.getLeastSignificantBits();

        int curXpLevel = Math.max(0, player.experienceLevel);
        float curXpProgress = Math.max(0.0f, Math.min(1.0f, player.experienceProgress));
        int curFood = prev.foodLevel();
        float curSat = prev.saturation();
        float curExh = prev.exhaustion();
        try {
            net.minecraft.world.food.FoodData fd = player.getFoodData();
            if (fd != null) {
                curFood = fd.getFoodLevel();
                curSat = fd.getSaturationLevel();
                Field exhField = net.minecraft.world.food.FoodData.class.getDeclaredField("exhaustionLevel");
                exhField.setAccessible(true);
                curExh = exhField.getFloat(fd);
            }
        } catch (Throwable ignored) {}

        boolean xpChanged = curXpLevel != prev.xpLevel()
            || Math.abs(curXpProgress - prev.xpProgress()) > 1e-4f;
        boolean foodChanged = curFood != prev.foodLevel()
            || Math.abs(curSat - prev.saturation()) > 1e-4f
            || Math.abs(curExh - prev.exhaustion()) > 1e-4f;

        if (!xpChanged && !foodChanged) return;

        if (xpChanged) {
            int needed = Math.max(1, player.getXpNeededForNextLevel());
            int pointsInLevel = Math.max(0, Math.min(needed - 1, Math.round(curXpProgress * needed)));
            NativeBridge.setPlayerExperience(hi, lo, curXpLevel, pointsInLevel);
        }
        if (foodChanged) {
            NativeBridge.setPlayerFood(hi, lo, curFood, curSat, curExh);
        }
        lastSyncedVitals.put(uuid, new VitalsSnapshot(curXpLevel, curXpProgress, curFood, curSat, curExh));
        if (player == this.lastActivePlayer && this.clientRuntime != null) {
            boolean creative = player.hasInfiniteMaterials();
            this.clientRuntime.syncLocalPlayerVitals(
                curXpLevel, curXpProgress, player.totalExperience,
                curFood, curSat, curExh, creative, meta.dimensionId()
            );
        }
    }

    public void flushAllDirtyVitalsToHorizon() {
        for (ServerPlayer sp : onlinePlayersList) {
            flushDirtyVitalsToHorizon(sp);
        }
    }

    public void tickAllPlayerCooldowns() {
        for (ServerPlayer sp : playersByUuid.values()) {
            try {
                ItemCooldowns cd = sp.getCooldowns();
                if (cd != null) cd.tick();
            } catch (Throwable ignored) {}
        }
    }

    public void syncEntityPose(Entity entity, String dimension, double x, double y, double z, float yaw, float pitch) {
        if (entity == null) return;
        EntityMeta prev = entityMeta.get(entity);
        if (prev != null) {
            entityMeta.put(entity, new EntityMeta(
                dimension != null && !dimension.isBlank() ? dimension : prev.dimensionId(),
                prev.entityId(), prev.uuid(), prev.name(), x, y, z
            ));
        }
        setFieldSafe(Entity.class, entity, "position", new Vec3(x, y, z));
        setFieldSafe(Entity.class, entity, "blockPosition", BlockPos.containing(x, y, z));
        setFieldSafe(Entity.class, entity, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
        setFieldSafe(Entity.class, entity, "yRot", yaw);
        setFieldSafe(Entity.class, entity, "yRotO", yaw);
        setFieldSafe(Entity.class, entity, "xRot", pitch);
        setFieldSafe(Entity.class, entity, "xRotO", pitch);
        if (entity instanceof LivingEntity le) {
            setFieldSafe(LivingEntity.class, le, "yHeadRot", yaw);
            setFieldSafe(LivingEntity.class, le, "yHeadRotO", yaw);
            setFieldSafe(LivingEntity.class, le, "yBodyRot", yaw);
            setFieldSafe(LivingEntity.class, le, "yBodyRotO", yaw);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void setLivingUsingState(LivingEntity entity, InteractionHand hand, ItemStack stack, int remainingTicks) {
        if (entity == null) return;
        ItemStack safeStack = stack != null ? stack : ItemStack.EMPTY;
        // Only write the held item into the hand when starting/updating an active use.
        // Clearing useItem with (ItemStack.EMPTY, 0) after finishUsingItem MUST NOT wipe
        // the player's hand (otherwise Creative-mode items vanish on the next sync tick!).
        if (!safeStack.isEmpty() && remainingTicks > 0) {
            try {
                entity.setItemInHand(hand != null ? hand : InteractionHand.MAIN_HAND, safeStack);
            } catch (Throwable ignored) {}
        }
        setFieldSafe(LivingEntity.class, entity, "useItem", safeStack);
        setFieldSafe(LivingEntity.class, entity, "useItemRemaining", Math.max(0, remainingTicks));
        try {
            Field f = LivingEntity.class.getDeclaredField("DATA_LIVING_ENTITY_FLAGS");
            f.setAccessible(true);
            EntityDataAccessor acc = (EntityDataAccessor) f.get(null);
            if (acc != null) {
                SynchedEntityData data = entity.getEntityData();
                if (data != null) {
                    byte cur = (Byte) data.get(acc);
                    if (!safeStack.isEmpty() && remainingTicks > 0) {
                        cur = (byte) (cur | 1);
                        if (hand == InteractionHand.OFF_HAND) {
                            cur = (byte) (cur | 2);
                        } else {
                            cur = (byte) (cur & ~2);
                        }
                    } else {
                        cur = (byte) (cur & ~3);
                    }
                    data.set(acc, cur);
                }
            }
        } catch (Throwable ignored) {}
    }

    public LivingEntity livingFor(String dimensionId, int entityId, String kind) {
        ServerLevel level = levelFor(dimensionId);
        LivingEntity living = allocateProxy(ArmorStand.class);
        initLivingProxyFields(living, level, new UUID(0L, entityId));
        HorizonHollowHooks.markHorizonEntity(living);
        entityMeta.put(living, new EntityMeta(
            dimensionId != null ? dimensionId : "minecraft:overworld",
            entityId,
            new UUID(0L, entityId),
            kind != null ? kind : "minecraft:pig",
            0.0, 64.0, 0.0
        ));
        return living;
    }

    private static void initLivingProxyFields(LivingEntity entity, ServerLevel level, UUID uuid) {
        setFieldSafe(LivingEntity.class, entity, "equipment", new EntityEquipment());
        setFieldSafe(LivingEntity.class, entity, "useItem", ItemStack.EMPTY);
        setFieldSafe(LivingEntity.class, entity, "activeEffects", new java.util.HashMap<>());
        setFieldSafe(LivingEntity.class, entity, "attributes", new net.minecraft.world.entity.ai.attributes.AttributeMap(Player.createAttributes().build()));
        setFieldSafe(Entity.class, entity, "level", level);
        setFieldSafe(Entity.class, entity, "position", new Vec3(0.0, 64.0, 0.0));
        setFieldSafe(Entity.class, entity, "deltaMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, entity, "knownMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, entity, "passengers", com.google.common.collect.ImmutableList.of());
        setFieldSafe(Entity.class, entity, "dimensions", net.minecraft.world.entity.EntityDimensions.scalable(0.6f, 1.8f));
        setFieldSafe(Entity.class, entity, "eyeHeight", 1.62f);
        setFieldSafe(Entity.class, entity, "blockPosition", new BlockPos(0, 64, 0));
        setFieldSafe(Entity.class, entity, "bb", new AABB(-0.3, 64.0, -0.3, 0.3, 65.8, 0.3));
        setFieldSafe(Entity.class, entity, "random", RandomSource.create());
        setFieldSafe(Entity.class, entity, "uuid", uuid);
        setFieldSafe(Entity.class, entity, "stringUUID", uuid.toString());
        initEntitySynchedData(entity);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void initEntitySynchedData(Entity entity) {
        try {
            SynchedEntityData.Builder builder = new SynchedEntityData.Builder(entity);
            defineStaticEntityAccessor(builder, "DATA_SHARED_FLAGS_ID", (byte) 0);
            defineStaticEntityAccessor(builder, "DATA_AIR_SUPPLY_ID", 300);
            defineStaticEntityAccessor(builder, "DATA_CUSTOM_NAME_VISIBLE", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_CUSTOM_NAME", Optional.empty());
            defineStaticEntityAccessor(builder, "DATA_SILENT", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_NO_GRAVITY", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_POSE", Pose.STANDING);
            defineStaticEntityAccessor(builder, "DATA_TICKS_FROZEN", 0);
            Method def = Entity.class.getDeclaredMethod("defineSynchedData", SynchedEntityData.Builder.class);
            def.setAccessible(true);
            def.invoke(entity, builder);
            setFieldSafe(Entity.class, entity, "entityData", builder.build());
        } catch (Throwable t) {
            NativeBridge.logWarn("initEntitySynchedData warning for " + entity.getClass().getSimpleName() + ": " + t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void defineStaticEntityAccessor(SynchedEntityData.Builder builder, String fieldName, Object value) {
        try {
            Field f = Entity.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            EntityDataAccessor acc = (EntityDataAccessor) f.get(null);
            if (acc != null) {
                builder.define(acc, value);
            }
        } catch (Throwable ignored) {}
    }

    private static void initPlayerProxyFields(ServerPlayer player, ServerLevel level, UUID uuid, String name) {
        initLivingProxyFields(player, level, uuid);
        setFieldSafe(Player.class, player, "gameProfile", new GameProfile(uuid, name));
        Abilities abilities = new Abilities();
        abilities.instabuild = true;
        abilities.mayBuild = true;
        setFieldSafe(Player.class, player, "abilities", abilities);
        try {
            EntityEquipment eq = new EntityEquipment();
            setFieldSafe(LivingEntity.class, player, "equipment", eq);
            Inventory inv = new Inventory(player, eq);
            setFieldSafe(Player.class, player, "inventory", inv);
            net.minecraft.world.inventory.InventoryMenu invMenu =
                new net.minecraft.world.inventory.InventoryMenu(inv, true, player);
            setFieldSafe(Player.class, player, "inventoryMenu", invMenu);
            player.containerMenu = invMenu;
            setFieldSafe(Player.class, player, "cooldowns", new HorizonItemCooldowns(uuid));
            setFieldSafe(Player.class, player, "foodData", new net.minecraft.world.food.FoodData());
        } catch (Throwable ignored) {}
        try {
            net.minecraft.server.level.ServerPlayerGameMode gm = allocateProxy(net.minecraft.server.level.ServerPlayerGameMode.class);
            setFieldSafe(net.minecraft.server.level.ServerPlayerGameMode.class, gm, "player", player);
            setFieldSafe(net.minecraft.server.level.ServerPlayerGameMode.class, gm, "level", level);
            setFieldSafe(net.minecraft.server.level.ServerPlayerGameMode.class, gm, "gameModeForPlayer", net.minecraft.world.level.GameType.CREATIVE);
            setFieldSafe(ServerPlayer.class, player, "gameMode", gm);
        } catch (Throwable ignored) {}
        try {
            MinecraftServer srv = level != null ? level.getServer() : null;
            if (srv != null) {
                setFieldSafe(ServerPlayer.class, player, "server", srv);
            }
            net.minecraft.server.network.ServerGamePacketListenerImpl conn =
                allocateProxy(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
            if (srv != null) {
                setFieldSafe(net.minecraft.server.network.ServerCommonPacketListenerImpl.class, conn, "server", srv);
            }
            try {
                net.minecraft.network.Connection netConn = allocateProxy(net.minecraft.network.Connection.class);
                setFieldSafe(net.minecraft.network.Connection.class, netConn, "channel", new io.netty.channel.embedded.EmbeddedChannel());
                setFieldSafe(net.minecraft.server.network.ServerCommonPacketListenerImpl.class, conn, "connection", netConn);
            } catch (Throwable ignored) {}
            setFieldSafe(net.minecraft.server.network.ServerGamePacketListenerImpl.class, conn, "player", player);
            setFieldSafe(ServerPlayer.class, player, "connection", conn);
        } catch (Throwable ignored) {}
        try {
            net.minecraft.server.PlayerAdvancements adv = allocateProxy(net.minecraft.server.PlayerAdvancements.class);
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "player", player);
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "progress", new java.util.LinkedHashMap<>());
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "visible", new java.util.HashSet<>());
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "progressChanged", new java.util.HashSet<>());
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "rootsToUpdate", new java.util.HashSet<>());
            setFieldSafe(net.minecraft.server.PlayerAdvancements.class, adv, "activeTriggers", new java.util.IdentityHashMap<>());
            setFieldSafe(ServerPlayer.class, player, "advancements", adv);
        } catch (Throwable ignored) {}
        try {
            net.minecraft.stats.ServerStatsCounter stats = allocateProxy(net.minecraft.stats.ServerStatsCounter.class);
            setFieldSafe(net.minecraft.stats.StatsCounter.class, stats, "stats", new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>());
            setFieldSafe(net.minecraft.stats.ServerStatsCounter.class, stats, "dirty", new java.util.HashSet<>());
            setFieldSafe(ServerPlayer.class, player, "stats", stats);
        } catch (Throwable ignored) {}
    }

    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();

    private static void setFieldSafe(Class<?> owner, Object target, String fieldName, Object value) {
        try {
            String key = owner.getName() + "#" + fieldName;
            Field f = FIELD_CACHE.computeIfAbsent(key, k -> {
                try {
                    Field found = owner.getDeclaredField(fieldName);
                    found.setAccessible(true);
                    return found;
                } catch (Throwable ignored) {
                    return null;
                }
            });
            if (f != null) {
                f.set(target, value);
            }
        } catch (Throwable ignored) {}
    }

    public void removeBlockEntity(String dimension, BlockPos pos) {
        if (dimension == null || pos == null) return;
        Map<Long, BlockEntity> map = blockEntitiesByDim.get(dimension);
        if (map != null) map.remove(pos.asLong());
        Map<Long, CompoundTag> persisted = persistedBeTagsByDim.get(dimension);
        if (persisted != null) persisted.remove(pos.asLong());
    }

    private final Map<UUID, Map<String, ItemStack>> playerBoundItems = new ConcurrentHashMap<>();

    private static final class HorizonItemCooldowns extends ItemCooldowns {
        private final UUID playerUuid;

        HorizonItemCooldowns(UUID playerUuid) {
            this.playerUuid = playerUuid;
        }

        @Override
        protected void onCooldownStarted(Identifier group, int ticks) {
            super.onCooldownStarted(group, ticks);
            if (group != null && ticks > 0) {
                NativeBridge.setItemCooldown(
                    playerUuid.getMostSignificantBits(),
                    playerUuid.getLeastSignificantBits(),
                    group.toString(),
                    ticks
                );
            }
        }

        @Override
        protected void onCooldownEnded(Identifier group) {
            super.onCooldownEnded(group);
            if (group != null) {
                NativeBridge.removeItemCooldown(
                    playerUuid.getMostSignificantBits(),
                    playerUuid.getLeastSignificantBits(),
                    group.toString()
                );
            }
        }
    }

    public ItemStack itemStackForId(String itemId, int count) {
        if (itemId == null || itemId.isBlank() || count <= 0) return ItemStack.EMPTY;
        Identifier id = Identifier.tryParse(itemId);
        if (id == null) return ItemStack.EMPTY;
        Item item = BuiltInRegistries.ITEM.getValue(id);
        return item != null ? new ItemStack(item, count) : ItemStack.EMPTY;
    }

    /**
     * Universal 2-way MC 26.3 ItemStack reconstruction from Horizon ItemStack data
     * (itemId + count + damage + SNBT-encoded DataComponentPatch from minecraft:custom_data).
     */
    public ItemStack decodeItemStack(String itemId, int count, int damage, String patchSnbt) {
        ItemStack stack = itemStackForId(itemId, count);
        if (stack.isEmpty()) return ItemStack.EMPTY;
        if (damage > 0) {
            try {
                stack.setDamageValue(damage);
            } catch (Throwable ignored) {}
        }
        if (patchSnbt != null && !patchSnbt.isBlank()) {
            try {
                CompoundTag tag = TagParser.parseCompoundFully(patchSnbt);
                RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
                var parsed = DataComponentPatch.CODEC.parse(regAccess.createSerializationContext(NbtOps.INSTANCE), tag);
                parsed.result().ifPresent(stack::applyComponents);
            } catch (Throwable t) {
                NativeBridge.logWarn("[ItemSync] Failed decoding DataComponentPatch for " + itemId + ": " + t.getMessage());
            }
        }
        return stack;
    }

    /**
     * Universal MC 26.3 DataComponentPatch serializer to SNBT string for Horizon minecraft:custom_data.
     */
    public String encodeItemStackPatch(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "";
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return "";
        try {
            RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
            var encoded = DataComponentPatch.CODEC.encodeStart(regAccess.createSerializationContext(NbtOps.INSTANCE), patch);
            Optional<Tag> tag = encoded.result();
            if (tag.isPresent() && tag.get() instanceof CompoundTag ct && !ct.isEmpty()) {
                return ct.toString();
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[ItemSync] Failed encoding DataComponentPatch: " + t.getMessage());
        }
        return "";
    }

    public boolean isItemFoil(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        try {
            return stack.getItem().isFoil(stack);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public Map<String, Object> encodeItemStackMetaMap(ItemStack stack) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (stack == null || stack.isEmpty()) {
            map.put("empty", true);
            return map;
        }
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        map.put("empty", false);
        map.put("id", id != null ? id.toString() : "minecraft:air");
        map.put("count", stack.getCount());
        int dmg = 0;
        try {
            dmg = stack.getDamageValue();
        } catch (Throwable ignored) {}
        map.put("damage", dmg);
        map.put("patch", encodeItemStackPatch(stack));
        map.put("glint", isItemFoil(stack));
        return map;
    }

    public int extractComponentRgba(Component comp) {
        if (comp == null) return 0xFFFFFFFF;
        try {
            TextColor tc = comp.getStyle().getColor();
            if (tc != null) {
                return 0xFF000000 | (tc.getValue() & 0xFFFFFF);
            }
            for (Component sib : comp.getSiblings()) {
                TextColor stc = sib.getStyle().getColor();
                if (stc != null) {
                    return 0xFF000000 | (stc.getValue() & 0xFFFFFF);
                }
            }
        } catch (Throwable ignored) {}
        return 0xFFAAAAAA;
    }

    /**
     * Resolves an ItemStack for a player (backwards-compatible helper when no patchSnbt was provided).
     */
    public ItemStack resolvePlayerItemStack(ServerPlayer player, String itemId, int count) {
        if (itemId == null || itemId.isBlank() || count <= 0) return ItemStack.EMPTY;
        EntityMeta meta = entityMeta.get(player);
        if (meta != null) {
            Map<String, ItemStack> bound = playerBoundItems.get(meta.uuid());
            if (bound != null) {
                ItemStack saved = bound.get(itemId);
                if (saved != null && !saved.isEmpty()) {
                    ItemStack copy = saved.copy();
                    copy.setCount(count);
                    return copy;
                }
            }
        }
        return itemStackForId(itemId, count);
    }

    public ServerGamePacketListenerImpl packetListenerFor(ServerPlayer player) {
        ServerGamePacketListenerImpl listener = allocateProxy(ServerGamePacketListenerImpl.class);
        try {
            Field f = ServerGamePacketListenerImpl.class.getField("player");
            f.setAccessible(true);
            f.set(listener, player);
        } catch (Throwable ignored) {
            // Optional field binding if player field is named differently or restricted
        }
        return listener;
    }

    public BlockState parseBlockState(String spec) {
        if (spec == null || spec.isBlank()) {
            return Blocks.AIR.defaultBlockState();
        }
        return stateSpecCache.computeIfAbsent(spec, this::resolveBlockStateSlow);
    }

    private BlockState resolveBlockStateSlow(String spec) {
        String blockPart = spec;
        String propsPart = null;
        int br = spec.indexOf('[');
        if (br >= 0 && spec.endsWith("]")) {
            blockPart = spec.substring(0, br);
            propsPart = spec.substring(br + 1, spec.length() - 1);
        }
        Identifier id = Identifier.tryParse(blockPart);
        if (id == null) return Blocks.AIR.defaultBlockState();
        Block block = BuiltInRegistries.BLOCK.getValue(id);
        if (block == null) return Blocks.AIR.defaultBlockState();
        BlockState state = block.defaultBlockState();
        if (propsPart != null && !propsPart.isEmpty()) {
            StateDefinition<Block, BlockState> def = block.getStateDefinition();
            for (String pair : propsPart.split(",")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq).trim();
                String v = pair.substring(eq + 1).trim();
                Property<?> prop = def.getProperty(k);
                if (prop != null) {
                    state = applyProperty(state, prop, v);
                }
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState applyProperty(BlockState state, Property<T> prop, String val) {
        Optional<T> parsed = prop.getValue(val);
        return parsed.map(t -> state.setValue(prop, t)).orElse(state);
    }

    public String serializeBlockState(BlockState state) {
        if (state == null) return "minecraft:air";
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        var props = state.getProperties();
        if (props.isEmpty()) {
            return id.toString();
        }
        StringBuilder sb = new StringBuilder(id.toString()).append('[');
        int i = 0;
        for (Property<?> prop : props) {
            if (i++ > 0) sb.append(',');
            sb.append(prop.getName()).append('=').append(propertyValueName(prop, state.getValue(prop)));
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String propertyValueName(Property prop, Comparable val) {
        return prop.getName(val);
    }

    // ---- HorizonHollowHooks.RuntimeDelegate implementation ----

    private static volatile java.lang.reflect.Method holderBindValueMethod;
    private static volatile java.lang.reflect.Method holderIsBoundMethod;

    @Override
    public void onRegistryRegister(Object registry, Object resourceKey, Object value) {
        if (!recordingModRegistrations) return;
        recordReg(registry, resourceKey, value);
    }

    @Override
    public void onRegistryRegisterReturn(Object holder, Object registry, Object resourceKey, Object value) {
        // Match Fabric's fabric-registry-sync-v0 behavior: bind standalone Holder.Reference values
        // immediately on registration so mods can dereference newly registered holders during onInitialize().
        if (holder != null && value != null) {
            try {
                var isBound = holderIsBoundMethod;
                var bindVal = holderBindValueMethod;
                if (isBound == null || bindVal == null) {
                    Class<?> refCls = holder.getClass();
                    isBound = refCls.getMethod("isBound");
                    bindVal = refCls.getDeclaredMethod("bindValue", Object.class);
                    bindVal.setAccessible(true);
                    holderIsBoundMethod = isBound;
                    holderBindValueMethod = bindVal;
                }
                if (!Boolean.TRUE.equals(isBound.invoke(holder))) {
                    bindVal.invoke(holder, value);
                }
            } catch (Throwable ignored) {}
        }
        if (recordingModRegistrations) {
            recordReg(registry, resourceKey, value);
        }
    }

    private void recordReg(Object registry, Object resourceKey, Object value) {
        String regName = String.valueOf(registry);
        String entryId = String.valueOf(resourceKey);
        if (resourceKey instanceof ResourceKey<?> rk) {
            regName = rk.registry().toString();
            entryId = rk.identifier().toString();
        }
        HorizonHollowHooks.recordRegistration(regName, entryId, value, activeModId);
    }

    @Override
    public Object levelGetBlockState(Object level, Object blockPos) {
        LevelMeta meta = levelMeta.get(level);
        String dim = meta != null ? meta.dimensionId() : "minecraft:overworld";
        BlockPos pos = (BlockPos) blockPos;
        String spec = NativeBridge.getBlockStateSpecOrNull(dim, pos.getX(), pos.getY(), pos.getZ());
        if (spec != null) {
            return parseBlockState(spec);
        }
        // Unloaded chunk or unloaded dimension in Horizon: fall back to tracked or persisted
        // BlockEntity BlockState so cross-dimension & long-distance checks work seamlessly!
        Map<Long, BlockEntity> liveMap = blockEntitiesByDim.get(dim);
        if (liveMap != null) {
            BlockEntity be = liveMap.get(pos.asLong());
            if (be != null && !be.isRemoved()) {
                BlockState beState = be.getBlockState();
                if (beState != null && !beState.isAir()) {
                    return beState;
                }
            }
        }
        Map<Long, CompoundTag> persistedMap = persistedBeTagsByDim.get(dim);
        if (persistedMap != null) {
            CompoundTag tag = persistedMap.get(pos.asLong());
            if (tag != null) {
                String savedSpec = tag.getStringOr("horizon_block_state", "");
                if (!savedSpec.isEmpty()) {
                    return parseBlockState(savedSpec);
                }
            }
        }
        return Blocks.AIR.defaultBlockState();
    }

    @Override
    public Object levelGetFluidState(Object level, Object blockPos) {
        BlockState state = (BlockState) levelGetBlockState(level, blockPos);
        return state.getFluidState();
    }

    @Override
    public boolean levelSetBlock(Object level, Object blockPos, Object blockState, int flags, int maxDepth) {
        LevelMeta meta = levelMeta.get(level);
        String dim = meta != null ? meta.dimensionId() : "minecraft:overworld";
        BlockPos pos = (BlockPos) blockPos;
        BlockState newState = (BlockState) blockState;

        // Match vanilla MC 26.3 LevelChunk.setBlockState: when replacing a block with a different block
        // (e.g. WaystoneBlockBase.playerWillDestroy clearing the lower half when breaking upper half),
        // run BlockEntity.preRemoveSideEffects + setRemoved BEFORE removing it!
        try {
            BlockState oldState = (BlockState) levelGetBlockState(level, pos);
            if (oldState != null && !oldState.is(newState.getBlock())) {
                Object existingBeObj = levelGetBlockEntity(level, pos);
                if (existingBeObj instanceof BlockEntity oldBe) {
                    removeBlockEntity(dim, pos);
                    try {
                        oldBe.preRemoveSideEffects(pos, oldState);
                        oldBe.setRemoved();
                    } catch (Throwable t) {
                        NativeBridge.logWarn("[SetBlock] preRemoveSideEffects warning at " + pos + ": " + t);
                    }
                }
            }
        } catch (Throwable ignored) {}

        String spec = serializeBlockState(newState);
        boolean written = NativeBridge.setBlockStateSpec(dim, pos.getX(), pos.getY(), pos.getZ(), spec, flags);
        if (written && newState.getBlock() instanceof EntityBlock eb && level instanceof ServerLevel sl) {
            Map<Long, BlockEntity> map = blockEntitiesByDim.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
            BlockEntity existing = map.get(pos.asLong());
            if (existing != null) {
                try {
                    existing.setBlockState(newState);
                } catch (Throwable ignored) {}
            } else {
                try {
                    BlockEntity newBe = eb.newBlockEntity(pos, newState);
                    if (newBe != null) {
                        newBe.setLevel(sl);
                        map.put(pos.asLong(), newBe);
                    }
                } catch (Throwable t) {
                    NativeBridge.logWarn("[SetBlock] newBlockEntity warning at " + pos + ": " + t);
                }
            }
        }
        return written;
    }

    @Override
    public Object levelGetBlockEntity(Object level, Object blockPos) {
        LevelMeta meta = levelMeta.get(level);
        String dim = meta != null ? meta.dimensionId() : "minecraft:overworld";
        BlockPos pos = (BlockPos) blockPos;
        Map<Long, BlockEntity> map = blockEntitiesByDim.get(dim);
        BlockEntity live = map != null ? map.get(pos.asLong()) : null;
        if (live != null) return live;

        // Lazy-restore persisted BlockEntity from disk across restarts!
        Map<Long, CompoundTag> persistedMap = persistedBeTagsByDim.get(dim);
        if (persistedMap != null) {
            CompoundTag tag = persistedMap.get(pos.asLong());
            if (tag != null && level instanceof ServerLevel sl) {
                BlockState state = (BlockState) levelGetBlockState(level, pos);
                if (state.getBlock() instanceof EntityBlock eb) {
                    try {
                        BlockEntity be = eb.newBlockEntity(pos, state);
                        if (be != null) {
                            be.setLevel(sl);
                            RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
                            be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, regAccess, tag));
                            blockEntitiesByDim.computeIfAbsent(dim, k -> new ConcurrentHashMap<>()).put(pos.asLong(), be);
                            try {
                                Method onLoad = be.getClass().getMethod("onLoad");
                                onLoad.invoke(be);
                            } catch (Throwable ignored) {}
                            return be;
                        }
                    } catch (Throwable t) {
                        NativeBridge.logWarn("[Persistence] Failed restoring BlockEntity at " + pos + ": " + t);
                    }
                }
            }
        }
        return null;
    }

    @Override
    public void levelSetBlockEntity(Object level, Object blockEntity) {
        if (!(blockEntity instanceof BlockEntity be)) return;
        LevelMeta meta = levelMeta.get(level);
        String dim = meta != null ? meta.dimensionId() : "minecraft:overworld";
        blockEntitiesByDim
            .computeIfAbsent(dim, k -> new ConcurrentHashMap<>())
            .put(be.getBlockPos().asLong(), be);
    }

    @Override
    public void levelRemoveBlockEntity(Object level, Object blockPos) {
        if (!(blockPos instanceof BlockPos pos)) return;
        LevelMeta meta = levelMeta.get(level);
        String dim = meta != null ? meta.dimensionId() : "minecraft:overworld";
        removeBlockEntity(dim, pos);
    }

    @Override
    public boolean levelIsClientSide(Object level) {
        LevelMeta meta = levelMeta.get(level);
        return meta != null && meta.clientSide();
    }

    @Override
    public Object levelDimension(Object level) {
        LevelMeta meta = levelMeta.get(level);
        return meta != null ? meta.key() : Level.OVERWORLD;
    }

    private final Set<UUID> dirtyInventoryPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, ItemStack[]> lastSyncedInventories = new ConcurrentHashMap<>();

    private final Map<Entity, Integer> bridgedHorizonEntityIds =
        Collections.synchronizedMap(new IdentityHashMap<>());

    public ItemEntity createBridgedItemEntity(
        ServerLevel level, int entityId, double x, double y, double z,
        ItemStack stack, int pickupDelay, int age
    ) {
        ItemEntity ie = allocateProxy(ItemEntity.class);
        UUID uuid = new UUID(0x4954454DL, Integer.toUnsignedLong(entityId));
        setFieldSafe(Entity.class, ie, "id", entityId);
        setFieldSafe(Entity.class, ie, "type", BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("item")));
        setFieldSafe(Entity.class, ie, "tags", new HashSet<>());
        setFieldSafe(Entity.class, ie, "level", level);
        setFieldSafe(Entity.class, ie, "position", new Vec3(x, y, z));
        setFieldSafe(Entity.class, ie, "deltaMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, ie, "knownMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, ie, "passengers", com.google.common.collect.ImmutableList.of());
        setFieldSafe(Entity.class, ie, "dimensions", net.minecraft.world.entity.EntityDimensions.scalable(0.25f, 0.25f));
        setFieldSafe(Entity.class, ie, "blockPosition", BlockPos.containing(x, y, z));
        setFieldSafe(Entity.class, ie, "bb", new AABB(x - 0.125, y, z - 0.125, x + 0.125, y + 0.25, z + 0.125));
        setFieldSafe(Entity.class, ie, "random", RandomSource.create());
        setFieldSafe(Entity.class, ie, "uuid", uuid);
        setFieldSafe(Entity.class, ie, "stringUUID", uuid.toString());
        setFieldSafe(Entity.class, ie, "levelCallback", net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        setFieldSafe(ItemEntity.class, ie, "pickupDelay", pickupDelay);
        setFieldSafe(ItemEntity.class, ie, "age", age);
        setFieldSafe(ItemEntity.class, ie, "health", 5);
        initEntitySynchedDataWithExtra(ie, ItemEntity.class, "DATA_ITEM", stack != null ? stack : ItemStack.EMPTY);
        HorizonHollowHooks.markHorizonEntity(ie);
        entityMeta.put(ie, new EntityMeta(
            levelMeta.containsKey(level) ? levelMeta.get(level).dimensionId() : "minecraft:overworld",
            entityId, uuid, "item", x, y, z
        ));
        bridgedHorizonEntityIds.put(ie, entityId);
        return ie;
    }

    public net.minecraft.world.entity.ExperienceOrb createBridgedXpOrb(
        ServerLevel level, int entityId, double x, double y, double z, int value, int count
    ) {
        net.minecraft.world.entity.ExperienceOrb orb = allocateProxy(net.minecraft.world.entity.ExperienceOrb.class);
        UUID uuid = new UUID(0x58504F52L, Integer.toUnsignedLong(entityId));
        setFieldSafe(Entity.class, orb, "id", entityId);
        setFieldSafe(Entity.class, orb, "type", BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("experience_orb")));
        setFieldSafe(Entity.class, orb, "tags", new HashSet<>());
        setFieldSafe(Entity.class, orb, "level", level);
        setFieldSafe(Entity.class, orb, "position", new Vec3(x, y, z));
        setFieldSafe(Entity.class, orb, "deltaMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, orb, "knownMovement", Vec3.ZERO);
        setFieldSafe(Entity.class, orb, "passengers", com.google.common.collect.ImmutableList.of());
        setFieldSafe(Entity.class, orb, "dimensions", net.minecraft.world.entity.EntityDimensions.scalable(0.5f, 0.5f));
        setFieldSafe(Entity.class, orb, "blockPosition", BlockPos.containing(x, y, z));
        setFieldSafe(Entity.class, orb, "bb", new AABB(x - 0.25, y, z - 0.25, x + 0.25, y + 0.5, z + 0.25));
        setFieldSafe(Entity.class, orb, "random", RandomSource.create());
        setFieldSafe(Entity.class, orb, "uuid", uuid);
        setFieldSafe(Entity.class, orb, "stringUUID", uuid.toString());
        setFieldSafe(Entity.class, orb, "levelCallback", net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        setFieldSafe(net.minecraft.world.entity.ExperienceOrb.class, orb, "count", Math.max(1, count));
        initEntitySynchedDataWithExtra(orb, net.minecraft.world.entity.ExperienceOrb.class, "DATA_VALUE", value);
        HorizonHollowHooks.markHorizonEntity(orb);
        entityMeta.put(orb, new EntityMeta(
            levelMeta.containsKey(level) ? levelMeta.get(level).dimensionId() : "minecraft:overworld",
            entityId, uuid, "experience_orb", x, y, z
        ));
        bridgedHorizonEntityIds.put(orb, entityId);
        return orb;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void initEntitySynchedDataWithExtra(Entity entity, Class<?> owner, String fieldName, Object value) {
        try {
            SynchedEntityData.Builder builder = new SynchedEntityData.Builder(entity);
            defineStaticEntityAccessor(builder, "DATA_SHARED_FLAGS_ID", (byte) 0);
            defineStaticEntityAccessor(builder, "DATA_AIR_SUPPLY_ID", 300);
            defineStaticEntityAccessor(builder, "DATA_CUSTOM_NAME_VISIBLE", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_SILENT", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_NO_GRAVITY", Boolean.FALSE);
            defineStaticEntityAccessor(builder, "DATA_POSE", net.minecraft.world.entity.Pose.STANDING);
            defineStaticEntityAccessor(builder, "DATA_TICKS_FROZEN", 0);
            defineStaticEntityAccessor(builder, "DATA_CUSTOM_NAME", Optional.empty());
            try {
                Field f = owner.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object acc = f.get(null);
                if (acc instanceof net.minecraft.network.syncher.EntityDataAccessor eda) {
                    builder.define(eda, value);
                }
            } catch (Throwable ignored) {}
            setFieldSafe(Entity.class, entity, "entityData", builder.build());
        } catch (Throwable ignored) {}
    }

    @Override
    public void entityRemove(Object entityObj, Object reasonObj) {
        if (!(entityObj instanceof Entity e)) return;
        Integer horizonId = bridgedHorizonEntityIds.remove(e);
        if (horizonId != null && horizonId > 0) {
            NativeBridge.discardEntity(horizonId);
        }
    }

    @Override
    public void itemEntitySetItem(Object itemEntityObj, Object stackObj) {
        if (!(itemEntityObj instanceof ItemEntity ie)) return;
        Integer horizonId = bridgedHorizonEntityIds.get(ie);
        if (horizonId == null || horizonId <= 0) return;
        ItemStack stack = (stackObj instanceof ItemStack s) ? s : ItemStack.EMPTY;
        if (stack.isEmpty() || stack.getCount() <= 0) {
            bridgedHorizonEntityIds.remove(ie);
            NativeBridge.discardEntity(horizonId);
            return;
        }
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String itemId = id != null ? id.toString() : "minecraft:air";
        int dmg = 0;
        try { dmg = stack.getDamageValue(); } catch (Throwable ignored) {}
        NativeBridge.updateItemEntity(
            horizonId, itemId, stack.getCount(), dmg, encodeItemStackPatch(stack), isItemFoil(stack)
        );
    }

    @SuppressWarnings("unchecked")
    private List<ItemEntity> queryBridgedItemEntitiesIn(ServerLevel level, String dim, AABB aabb) {
        String raw = NativeBridge.queryItemEntitiesJson(dim, aabb.minX, aabb.minY, aabb.minZ, aabb.maxX, aabb.maxY, aabb.maxZ);
        if (raw == null || raw.isBlank() || "[]".equals(raw)) return List.of();
        try {
            Object parsed = MiniJson.parse(raw);
            if (!(parsed instanceof List<?> list) || list.isEmpty()) return List.of();
            List<ItemEntity> out = new ArrayList<>(list.size());
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> m)) continue;
                int id = m.get("id") instanceof Number n ? n.intValue() : 0;
                if (id <= 0) continue;
                double x = m.get("x") instanceof Number n ? n.doubleValue() : 0.0;
                double y = m.get("y") instanceof Number n ? n.doubleValue() : 0.0;
                double z = m.get("z") instanceof Number n ? n.doubleValue() : 0.0;
                String itemId = m.get("item") instanceof String s ? s : "minecraft:air";
                int count = m.get("count") instanceof Number n ? n.intValue() : 0;
                int damage = m.get("damage") instanceof Number n ? n.intValue() : 0;
                String patch = m.get("patch") instanceof String s ? s : "";
                int delay = m.get("delay") instanceof Number n ? n.intValue() : 0;
                int age = m.get("age") instanceof Number n ? n.intValue() : 0;
                if (count <= 0 || "minecraft:air".equals(itemId)) continue;
                ItemStack st = decodeItemStack(itemId, count, damage, patch);
                if (!st.isEmpty()) {
                    out.add(createBridgedItemEntity(level, id, x, y, z, st, delay, age));
                }
            }
            return out;
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private List<net.minecraft.world.entity.ExperienceOrb> queryBridgedXpOrbsIn(ServerLevel level, String dim, AABB aabb) {
        String raw = NativeBridge.queryXpOrbsJson(dim, aabb.minX, aabb.minY, aabb.minZ, aabb.maxX, aabb.maxY, aabb.maxZ);
        if (raw == null || raw.isBlank() || "[]".equals(raw)) return List.of();
        try {
            Object parsed = MiniJson.parse(raw);
            if (!(parsed instanceof List<?> list) || list.isEmpty()) return List.of();
            List<net.minecraft.world.entity.ExperienceOrb> out = new ArrayList<>(list.size());
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> m)) continue;
                int id = m.get("id") instanceof Number n ? n.intValue() : 0;
                if (id <= 0) continue;
                double x = m.get("x") instanceof Number n ? n.doubleValue() : 0.0;
                double y = m.get("y") instanceof Number n ? n.doubleValue() : 0.0;
                double z = m.get("z") instanceof Number n ? n.doubleValue() : 0.0;
                int value = m.get("value") instanceof Number n ? n.intValue() : 0;
                int count = m.get("count") instanceof Number n ? n.intValue() : 1;
                if (value > 0) {
                    out.add(createBridgedXpOrb(level, id, x, y, z, value, count));
                }
            }
            return out;
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private LevelEntityGetter<Entity> liveEntityGetterFor(Object levelObj) {
        LevelMeta lm = levelMeta.get(levelObj);
        String targetDim = lm != null ? lm.dimensionId() : null;
        ServerLevel srvLvl = (levelObj instanceof ServerLevel sl) ? sl : levelFor(targetDim != null ? targetDim : "minecraft:overworld");
        String queryDim = targetDim != null ? targetDim : "minecraft:overworld";
        return new LevelEntityGetter<>() {
            private List<ServerPlayer> matchingPlayers() {
                List<ServerPlayer> out = new ArrayList<>();
                for (ServerPlayer sp : onlinePlayersList) {
                    EntityMeta em = refreshPlayerPos(sp, entityMeta.get(sp));
                    if (targetDim == null || em == null || targetDim.equals(em.dimensionId())) {
                        out.add(sp);
                    }
                }
                return out;
            }

            private boolean intersectsPlayer(ServerPlayer sp, AABB aabb) {
                EntityMeta em = entityMeta.get(sp);
                double px = em != null ? em.x() : sp.getX();
                double py = em != null ? em.y() : sp.getY();
                double pz = em != null ? em.z() : sp.getZ();
                AABB box = new AABB(px - 0.3, py, pz - 0.3, px + 0.3, py + 1.8, pz + 0.3);
                return box.intersects(aabb);
            }

            @Override
            public Entity get(int id) {
                for (ServerPlayer sp : matchingPlayers()) {
                    EntityMeta em = entityMeta.get(sp);
                    if (em != null && em.entityId() == id) return sp;
                }
                return null;
            }

            @Override
            public Entity get(UUID uuid) {
                if (uuid == null) return null;
                ServerPlayer sp = playersByUuid.get(uuid);
                if (sp == null) return null;
                EntityMeta em = entityMeta.get(sp);
                if (targetDim != null && em != null && !targetDim.equals(em.dimensionId())) return null;
                return sp;
            }

            @Override
            public Iterable<Entity> getAll() {
                return new ArrayList<>(matchingPlayers());
            }

            @Override
            public <U extends Entity> void get(EntityTypeTest<Entity, U> test, AbortableIterationConsumer<U> consumer) {
                for (ServerPlayer sp : matchingPlayers()) {
                    U cast = test.tryCast(sp);
                    if (cast != null && consumer.accept(cast).shouldAbort()) {
                        return;
                    }
                }
            }

            @Override
            public void get(AABB aabb, java.util.function.Consumer<Entity> consumer) {
                for (ServerPlayer sp : matchingPlayers()) {
                    if (intersectsPlayer(sp, aabb)) {
                        consumer.accept(sp);
                    }
                }
                for (ItemEntity ie : queryBridgedItemEntitiesIn(srvLvl, queryDim, aabb)) {
                    consumer.accept(ie);
                }
                for (net.minecraft.world.entity.ExperienceOrb orb : queryBridgedXpOrbsIn(srvLvl, queryDim, aabb)) {
                    consumer.accept(orb);
                }
            }

            @Override
            public <U extends Entity> void get(EntityTypeTest<Entity, U> test, AABB aabb, AbortableIterationConsumer<U> consumer) {
                Class<?> base = test.getBaseClass();
                boolean wantsPlayers = base.isAssignableFrom(ServerPlayer.class) || ServerPlayer.class.isAssignableFrom(base);
                boolean wantsItems = base.isAssignableFrom(ItemEntity.class) || ItemEntity.class.isAssignableFrom(base);
                boolean wantsOrbs = base.isAssignableFrom(net.minecraft.world.entity.ExperienceOrb.class)
                    || net.minecraft.world.entity.ExperienceOrb.class.isAssignableFrom(base);

                if (wantsPlayers) {
                    for (ServerPlayer sp : matchingPlayers()) {
                        if (intersectsPlayer(sp, aabb)) {
                            U cast = test.tryCast(sp);
                            if (cast != null && consumer.accept(cast).shouldAbort()) {
                                return;
                            }
                        }
                    }
                }
                if (wantsItems) {
                    for (ItemEntity ie : queryBridgedItemEntitiesIn(srvLvl, queryDim, aabb)) {
                        U cast = test.tryCast(ie);
                        if (cast != null && consumer.accept(cast).shouldAbort()) {
                            return;
                        }
                    }
                }
                if (wantsOrbs) {
                    for (net.minecraft.world.entity.ExperienceOrb orb : queryBridgedXpOrbsIn(srvLvl, queryDim, aabb)) {
                        U cast = test.tryCast(orb);
                        if (cast != null && consumer.accept(cast).shouldAbort()) {
                            return;
                        }
                    }
                }
            }
        };
    }

    @Override
    public long levelGetSeed(Object level) {
        LevelMeta lm = levelMeta.get(level);
        String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
        return levelSeedsByDim.getOrDefault(dim, 0L);
    }

    @Override
    public int levelGetHeight(Object level, Object heightmapType, int x, int z) {
        LevelMeta lm = levelMeta.get(level);
        String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
        return NativeBridge.findSurface(dim, x, z).y();
    }

    // ---- Step 5: Universal Mod Worldgen Feature Loader & Chunk Placement ----

    private record LoadedModPlacedFeature(
        Identifier id,
        net.minecraft.world.level.levelgen.feature.Feature feature,
        List<net.minecraft.world.level.levelgen.placement.PlacementModifier> placements,
        Set<String> allowedBiomes,
        Set<String> allowedBiomeTags,
        boolean hasBiomeTagFilter
    ) {}

    private final List<LoadedModPlacedFeature> loadedModWorldgenFeatures = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Set<String> processedWorldgenChunks = ConcurrentHashMap.newKeySet();

    /**
     * Scans all loaded mod jars for standard MC 26.3 `data/<ns>/worldgen/feature/*.json`,
     * `data/<ns>/worldgen/placed_feature/*.json`, and `data/<ns>/tags/worldgen/biome/**`
     * and decodes them via REAL MC 26.3 Feature.DIRECT_CODEC + PlacementModifier.CODEC.
     */
    public void loadModWorldgenFeatures(List<Path> modJars) {
        loadedModWorldgenFeatures.clear();
        if (modJars == null || modJars.isEmpty()) return;

        RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
        var jsonOps = regAccess.createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);

        Map<Identifier, com.google.gson.JsonElement> featureJsons = new LinkedHashMap<>();
        Map<Identifier, com.google.gson.JsonElement> placedJsons = new LinkedHashMap<>();
        Map<Identifier, List<String>> rawBiomeTags = new LinkedHashMap<>();

        for (Path jarPath : modJars) {
            if (jarPath == null || !Files.isRegularFile(jarPath)) continue;
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    if (!name.startsWith("data/") || !name.endsWith(".json")) continue;
                    String[] parts = name.split("/", 4);
                    if (parts.length < 4) continue;
                    String ns = parts[1];
                    if ("minecraft".equals(ns) || "c".equals(ns) || "fabric".equals(ns)) continue;
                    String rest = parts[2] + "/" + parts[3];
                    try {
                        if (rest.startsWith("worldgen/feature/")) {
                            String rel = rest.substring("worldgen/feature/".length(), rest.length() - ".json".length());
                            Identifier id = Identifier.tryParse(ns + ":" + rel);
                            if (id != null) {
                                String text = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                                featureJsons.put(id, com.google.gson.JsonParser.parseString(text));
                            }
                        } else if (rest.startsWith("worldgen/placed_feature/")) {
                            String rel = rest.substring("worldgen/placed_feature/".length(), rest.length() - ".json".length());
                            Identifier id = Identifier.tryParse(ns + ":" + rel);
                            if (id != null) {
                                String text = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                                placedJsons.put(id, com.google.gson.JsonParser.parseString(text));
                            }
                        } else if (rest.startsWith("tags/worldgen/biome/")) {
                            String rel = rest.substring("tags/worldgen/biome/".length(), rest.length() - ".json".length());
                            Identifier tagId = Identifier.tryParse(ns + ":" + rel);
                            if (tagId != null) {
                                String text = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                                Map<String, Object> obj = MiniJson.parseObject(text);
                                List<Object> vals = MiniJson.arr(obj, "values");
                                if (vals != null) {
                                    List<String> list = rawBiomeTags.computeIfAbsent(tagId, k -> new ArrayList<>());
                                    for (Object v : vals) {
                                        if (v instanceof String s && !s.isBlank()) list.add(s);
                                        else if (v instanceof Map<?, ?> m && m.get("id") instanceof String s && !s.isBlank()) list.add(s);
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }

        // Decode configured Features via real MC 26.3 Feature.DIRECT_CODEC
        Map<Identifier, net.minecraft.world.level.levelgen.feature.Feature> decodedFeatures = new LinkedHashMap<>();
        for (var e : featureJsons.entrySet()) {
            try {
                var parsed = net.minecraft.world.level.levelgen.feature.Feature.DIRECT_CODEC.parse(jsonOps, e.getValue());
                parsed.result().ifPresent(f -> decodedFeatures.put(e.getKey(), f));
            } catch (Throwable t) {
                NativeBridge.logWarn("[Worldgen] Feature decode warning for " + e.getKey() + ": " + t.getMessage());
            }
        }

        // Decode PlacedFeatures + link matching biome tags
        for (var e : placedJsons.entrySet()) {
            try {
                if (!e.getValue().isJsonObject()) continue;
                var obj = e.getValue().getAsJsonObject();
                if (!obj.has("feature") || !obj.get("feature").isJsonPrimitive()) continue;
                Identifier featId = Identifier.tryParse(obj.get("feature").getAsString());
                if (featId == null) continue;
                net.minecraft.world.level.levelgen.feature.Feature feat = decodedFeatures.get(featId);
                if (feat == null) continue;

                List<net.minecraft.world.level.levelgen.placement.PlacementModifier> mods = new ArrayList<>();
                if (obj.has("placement") && obj.get("placement").isJsonArray()) {
                    for (var elem : obj.getAsJsonArray("placement")) {
                        var pm = net.minecraft.world.level.levelgen.placement.PlacementModifier.CODEC.parse(jsonOps, elem);
                        pm.result().ifPresent(mods::add);
                    }
                }

                Set<String> allowedBiomes = new LinkedHashSet<>();
                Set<String> allowedTags = new LinkedHashSet<>();
                Identifier matchingTag = Identifier.tryParse(e.getKey().getNamespace() + ":has_structure/" + e.getKey().getPath());
                boolean hasFilter = matchingTag != null && rawBiomeTags.containsKey(matchingTag);
                if (hasFilter) {
                    for (String entry : rawBiomeTags.get(matchingTag)) {
                        if (entry.startsWith("#")) allowedTags.add(entry.substring(1));
                        else allowedBiomes.add(entry);
                    }
                }
                loadedModWorldgenFeatures.add(new LoadedModPlacedFeature(e.getKey(), feat, mods, allowedBiomes, allowedTags, hasFilter));
            } catch (Throwable t) {
                NativeBridge.logWarn("[Worldgen] PlacedFeature decode warning for " + e.getKey() + ": " + t.getMessage());
            }
        }

        if (!loadedModWorldgenFeatures.isEmpty()) {
            NativeBridge.logInfo(
                "[Worldgen] Loaded " + loadedModWorldgenFeatures.size() + " mod worldgen placed feature(s) from datapacks"
            );
        }
    }

    public int getLoadedModWorldgenFeatureCount() {
        return loadedModWorldgenFeatures.size();
    }

    /**
     * Runs all matching mod worldgen PlacedFeatures on a newly generated Horizon chunk
     * using real MC 26.3 PlacementContext + PlacementModifier.modify + Feature.place!
     */
    public int onNewChunkGenerated(
        String dimension, int chunkX, int chunkZ, long worldSeed, int surfaceY, String biomeId
    ) {
        if (loadedModWorldgenFeatures.isEmpty()) return 0;
        String dim = (dimension != null && !dimension.isBlank()) ? dimension : "minecraft:overworld";
        levelSeedsByDim.put(dim, worldSeed);

        String chunkKey = dim + ":" + chunkX + "," + chunkZ;
        if (!processedWorldgenChunks.add(chunkKey)) return 0;
        if (processedWorldgenChunks.size() > 8192) {
            processedWorldgenChunks.clear();
            processedWorldgenChunks.add(chunkKey);
        }

        ServerLevel level = levelFor(dim);
        String biome = (biomeId != null && !biomeId.isBlank()) ? biomeId : "minecraft:plains";
        BlockPos chunkOrigin = new BlockPos(chunkX * 16 + 8, Math.max(level.getMinY(), surfaceY), chunkZ * 16 + 8);
        net.minecraft.world.level.chunk.ChunkGenerator gen = worldgenChunkGeneratorFor(dim, level);
        net.minecraft.world.level.levelgen.placement.PlacementContext ctx =
            new net.minecraft.world.level.levelgen.placement.PlacementContext(level, gen, Optional.empty());

        int placedCount = 0;
        for (LoadedModPlacedFeature lpf : loadedModWorldgenFeatures) {
            if (!matchesBiomeAndDimension(lpf, dim, biome)) continue;
            try {
                long featureSeed = worldSeed ^ (chunkX * 341873128712L) ^ (chunkZ * 132897987541L) ^ lpf.id().hashCode();
                RandomSource rand = RandomSource.create(featureSeed);
                List<BlockPos> candidates = new ArrayList<>();
                candidates.add(chunkOrigin);
                for (var pm : lpf.placements()) {
                    List<BlockPos> next = new ArrayList<>();
                    for (BlockPos p : candidates) {
                        pm.modify(ctx, rand, p, next::add);
                    }
                    candidates = next;
                    if (candidates.isEmpty()) break;
                }
                for (BlockPos targetPos : candidates) {
                    if (lpf.feature().place(level, gen, rand, targetPos)) {
                        placedCount++;
                        NativeBridge.logEvent(
                            "[Worldgen] Placed mod feature `" + lpf.id() + "` in " + dim
                                + " (" + biome + ") at (" + targetPos.getX() + "," + targetPos.getY() + "," + targetPos.getZ() + ")"
                        );
                        break; // At most 1 wild structure per chunk to avoid overlapping stacks
                    }
                }
                if (placedCount > 0) break;
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                NativeBridge.logWarn("[Worldgen] Feature `" + lpf.id() + "` chunk (" + chunkX + "," + chunkZ + ") warning: "
                    + root.getClass().getSimpleName() + ": " + root.getMessage());
            }
        }
        return placedCount;
    }

    private final Map<String, net.minecraft.world.level.chunk.ChunkGenerator> worldgenGeneratorsByDim = new ConcurrentHashMap<>();

    private net.minecraft.world.level.chunk.ChunkGenerator worldgenChunkGeneratorFor(String dim, ServerLevel level) {
        return worldgenGeneratorsByDim.computeIfAbsent(dim, d -> new net.minecraft.world.level.chunk.ChunkGenerator(null) {
            @Override
            protected com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.chunk.ChunkGenerator> codec() {
                return null;
            }
            @Override
            public void spawnOriginalMobs(net.minecraft.server.level.WorldGenRegion region) {}
            @Override
            public int getGenDepth() {
                return level.getHeight();
            }
            @Override
            public java.util.concurrent.CompletableFuture<net.minecraft.world.level.chunk.ChunkAccess> buildTerrain(
                net.minecraft.world.level.chunk.ChunkAccess chunk,
                net.minecraft.world.level.levelgen.blending.Blender blender,
                net.minecraft.world.level.levelgen.RandomState randomState,
                net.minecraft.world.level.StructureManager structures,
                net.minecraft.server.level.WorldGenRegion region,
                Set<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> targetBiomes
            ) {
                return java.util.concurrent.CompletableFuture.completedFuture(chunk);
            }
            @Override
            public int getSeaLevel() {
                return 63;
            }
            @Override
            public int getMinY() {
                return level.getMinY();
            }
            @Override
            public net.minecraft.world.level.levelgen.NoiseColumn getBaseColumn(
                int x, int z,
                net.minecraft.world.level.LevelHeightAccessor heightAccessor,
                net.minecraft.world.level.levelgen.RandomState randomState
            ) {
                return new net.minecraft.world.level.levelgen.NoiseColumn(level.getMinY(), 0);
            }
            @Override
            public void addDebugScreenInfo(
                java.util.function.BiConsumer<String, String> info,
                net.minecraft.world.level.levelgen.RandomState randomState,
                BlockPos pos,
                net.minecraft.world.level.levelgen.densityfunction.SamplerContext samplerContext
            ) {}
        });
    }

    private static boolean matchesBiomeAndDimension(LoadedModPlacedFeature lpf, String dim, String biome) {
        if (!lpf.hasBiomeTagFilter()) {
            return true;
        }
        if (lpf.allowedBiomes().isEmpty() && lpf.allowedBiomeTags().isEmpty()) {
            return false;
        }
        if (lpf.allowedBiomes().contains(biome)) return true;
        String b = biome.toLowerCase(java.util.Locale.ROOT);
        for (String tag : lpf.allowedBiomeTags()) {
            String t = tag.toLowerCase(java.util.Locale.ROOT);
            if ((t.contains("is_overworld") || t.contains("overworld")) && "minecraft:overworld".equals(dim)) {
                return true;
            }
            if ((t.contains("is_nether") || t.contains("nether")) && "minecraft:the_nether".equals(dim)) {
                return true;
            }
            if ((t.contains("is_end") || t.contains("end")) && "minecraft:the_end".equals(dim)) {
                return true;
            }
            if (t.contains("desert") && (b.contains("desert") || b.contains("badlands"))) return true;
            if (t.contains("jungle") && b.contains("jungle")) return true;
            if (t.contains("swamp") && (b.contains("swamp") || b.contains("mangrove"))) return true;
            if (t.contains("ocean") && b.contains("ocean")) return true;
            if (t.contains("forest") && (b.contains("forest") || b.contains("taiga") || b.contains("grove"))) return true;
            if (t.contains("plains") && (b.contains("plains") || b.contains("meadow") || b.contains("savanna"))) return true;
        }
        return false;
    }

    @Override
    public Object levelGetServer(Object level) {
        return serverProxy;
    }

    @Override
    public Object levelGetEntities(Object level) {
        return liveEntityGetterFor(level);
    }

    @Override
    public boolean levelAddFreshEntity(Object levelObj, Object entityObj) {
        if (entityObj instanceof ItemEntity ie) {
            ItemStack stack = ie.getItem();
            if (stack != null && !stack.isEmpty()) {
                LevelMeta lm = levelMeta.get(levelObj);
                String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
                Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                String itemId = id != null ? id.toString() : "minecraft:air";
                int count = Math.max(1, stack.getCount());
                int damage = 0;
                try {
                    damage = stack.getDamageValue();
                } catch (Throwable ignored) {}
                String patchSnbt = encodeItemStackPatch(stack);
                boolean glint = isItemFoil(stack);
                double x = ie.getX();
                double y = ie.getY();
                double z = ie.getZ();
                NativeBridge.logEvent(
                    "[EntityBridge] spawnItem " + itemId + " x" + count
                        + " at (" + String.format("%.2f, %.2f, %.2f", x, y, z) + ")"
                );
                NativeBridge.spawnItemEntity(dim, x, y, z, itemId, count, damage, patchSnbt, glint);
            }
            return true;
        }
        return true;
    }

    /**
     * Pulls the player's 36-slot main inventory (0..35) from Horizon into the hollowed ServerPlayer.Inventory,
     * snapshotting every slot so we only write back slots that actually changed.
     */
    @SuppressWarnings("unchecked")
    public void syncHorizonInventoryToPlayer(ServerPlayer player) {
        if (player == null) return;
        EntityMeta meta = entityMeta.get(player);
        if (meta == null) return;
        if (!NativeBridge.hasPlayerInventory(meta.uuid().getMostSignificantBits(), meta.uuid().getLeastSignificantBits())) return;
        String invJson = NativeBridge.getPlayerInventoryJson(
            meta.uuid().getMostSignificantBits(),
            meta.uuid().getLeastSignificantBits()
        );
        if (invJson == null || invJson.isBlank()) return;
        try {
            Object parsed = MiniJson.parse(invJson);
            if (!(parsed instanceof List<?> list)) return;
            Inventory inv = player.getInventory();
            ItemStack[] snapshot = new ItemStack[36];
            for (int i = 0; i < 36; i++) {
                inv.setItem(i, ItemStack.EMPTY);
                snapshot[i] = ItemStack.EMPTY;
            }
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> m)) continue;
                Object slotObj = m.get("slot");
                int slot = slotObj instanceof Number n ? n.intValue() : -1;
                if (slot < 0 || slot >= 36) continue;
                String id = m.get("id") instanceof String s ? s : "minecraft:air";
                int count = m.get("count") instanceof Number n ? n.intValue() : 0;
                int damage = m.get("damage") instanceof Number n ? n.intValue() : 0;
                String patch = m.get("patch") instanceof String s ? s : "";
                ItemStack decoded = (count > 0 && !"minecraft:air".equals(id))
                    ? decodeItemStack(id, count, damage, patch)
                    : ItemStack.EMPTY;
                inv.setItem(slot, decoded);
                snapshot[slot] = decoded.copy();
            }
            lastSyncedInventories.put(meta.uuid(), snapshot);
        } catch (Throwable t) {
            NativeBridge.logWarn("[InvSync] Failed syncing Horizon inventory: " + t);
        }
    }

    public void markPlayerInventoryDirty(ServerPlayer player) {
        if (player == null) return;
        EntityMeta meta = entityMeta.get(player);
        if (meta != null) {
            dirtyInventoryPlayers.add(meta.uuid());
        }
    }

    /**
     * Pushes any modified slots in dirty players' hollowed Inventory back to Horizon.
     */
    public void flushDirtyInventoriesToHorizon() {
        if (dirtyInventoryPlayers.isEmpty()) return;
        List<UUID> pending = new ArrayList<>(dirtyInventoryPlayers);
        dirtyInventoryPlayers.clear();
        for (UUID uuid : pending) {
            // When triggered from the client render/input thread (e.g. AbstractContainerScreen clicks),
            // ServerHost is not active on this thread yet — keep the player dirty for the next server tick!
            if (!NativeBridge.hasPlayerInventory(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits())) {
                dirtyInventoryPlayers.add(uuid);
                continue;
            }
            ServerPlayer sp = playersByUuid.get(uuid);
            if (sp == null) continue;
            Inventory inv = sp.getInventory();
            ItemStack[] snapshot = lastSyncedInventories.computeIfAbsent(uuid, k -> {
                ItemStack[] arr = new ItemStack[36];
                java.util.Arrays.fill(arr, ItemStack.EMPTY);
                return arr;
            });
            long hi = uuid.getMostSignificantBits();
            long lo = uuid.getLeastSignificantBits();
            boolean anyDeferred = false;
            for (int slot = 0; slot < 36; slot++) {
                ItemStack cur = inv.getItem(slot);
                if (cur == null) cur = ItemStack.EMPTY;
                ItemStack prev = snapshot[slot] != null ? snapshot[slot] : ItemStack.EMPTY;
                if (ItemStack.matches(prev, cur)) continue;
                if (cur.isEmpty()) {
                    if (NativeBridge.setInventorySlot(hi, lo, slot, "minecraft:air", 0, 0, "", false)) {
                        snapshot[slot] = ItemStack.EMPTY;
                    } else {
                        anyDeferred = true;
                    }
                } else {
                    Identifier id = BuiltInRegistries.ITEM.getKey(cur.getItem());
                    String itemId = id != null ? id.toString() : "minecraft:air";
                    int count = Math.max(1, cur.getCount());
                    int dmg = 0;
                    try {
                        dmg = cur.getDamageValue();
                    } catch (Throwable ignored) {}
                    String patch = encodeItemStackPatch(cur);
                    boolean glint = isItemFoil(cur);
                    if (NativeBridge.setInventorySlot(hi, lo, slot, itemId, count, dmg, patch, glint)) {
                        snapshot[slot] = cur.copy();
                    } else {
                        anyDeferred = true;
                    }
                }
            }
            if (anyDeferred) {
                dirtyInventoryPlayers.add(uuid);
            }
        }
    }

    @Override
    public void clientHandleContainerInput(
        Object gameMode, int containerId, int slotNum, int buttonNum, Object containerInputObj, Object playerObj
    ) {
        ServerPlayer sp = this.lastActivePlayer;
        if (sp == null || sp.containerMenu == null) return;
        ContainerInput ci = (containerInputObj instanceof ContainerInput c) ? c : ContainerInput.PICKUP;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            sp.containerMenu.clicked(slotNum, buttonNum, ci, sp);
            sp.containerMenu.broadcastChanges();
            EntityMeta meta = entityMeta.get(sp);
            if (meta != null) {
                dirtyInventoryPlayers.add(meta.uuid());
            }
            flushDirtyInventoriesToHorizon();
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[ContainerInput] clicked(" + slotNum + ", " + buttonNum + ", " + ci + ") error: " + root);
        }
    }

    @Override
    public void clientHandleInventoryButtonClick(Object gameMode, int containerId, int buttonId) {
        ServerPlayer sp = this.lastActivePlayer;
        if (sp == null || sp.containerMenu == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            sp.containerMenu.clickMenuButton(sp, buttonId);
            sp.containerMenu.broadcastChanges();
            EntityMeta meta = entityMeta.get(sp);
            if (meta != null) {
                dirtyInventoryPlayers.add(meta.uuid());
            }
            flushDirtyInventoriesToHorizon();
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[ContainerInput] clickMenuButton(" + buttonId + ") error: " + root);
        }
    }

    @Override
    public void clientSendPacket(Object listener, Object packet) {
        routeLoopbackPacket(packet, false);
    }

    @Override
    public void serverSendPacket(Object listener, Object packet) {
        routeLoopbackPacket(packet, true);
    }

    private final ThreadLocal<java.util.Set<Identifier>> inFlightLoopbackPayloads =
        ThreadLocal.withInitial(java.util.HashSet::new);

    private void routeLoopbackPacket(Object packet, boolean toClient) {
        if (packet == null) return;
        if (packet instanceof net.minecraft.network.protocol.BundlePacket<?> bundle) {
            for (Object sub : bundle.subPackets()) {
                routeLoopbackPacket(sub, toClient);
            }
            return;
        }
        // Handle vanilla container packets sent directly by mod screens (e.g. StorageScreenBase.handleInventoryMouseClick)
        if (!toClient && packet instanceof net.minecraft.network.protocol.game.ServerboundContainerClickPacket) {
            ServerPlayer sp = this.lastActivePlayer;
            if (sp != null) {
                try (var ignored = HorizonHollowHooks.enterServerSide()) {
                    if (sp.containerMenu != null) {
                        sp.containerMenu.broadcastChanges();
                    }
                    EntityMeta meta = entityMeta.get(sp);
                    if (meta != null) {
                        dirtyInventoryPlayers.add(meta.uuid());
                    }
                    flushDirtyInventoriesToHorizon();
                } catch (Throwable ignored2) {}
            }
            return;
        }
        if (!toClient && packet instanceof net.minecraft.network.protocol.game.ServerboundContainerButtonClickPacket bp) {
            ServerPlayer sp = this.lastActivePlayer;
            if (sp != null && sp.containerMenu != null) {
                try (var ignored = HorizonHollowHooks.enterServerSide()) {
                    sp.containerMenu.clickMenuButton(sp, bp.buttonId());
                    sp.containerMenu.broadcastChanges();
                    EntityMeta meta = entityMeta.get(sp);
                    if (meta != null) {
                        dirtyInventoryPlayers.add(meta.uuid());
                    }
                    flushDirtyInventoriesToHorizon();
                } catch (Throwable ignored2) {}
            }
            return;
        }
        net.minecraft.network.protocol.common.custom.CustomPacketPayload payload = null;
        if (!toClient && packet instanceof net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket scp) {
            payload = scp.payload();
        } else if (toClient && packet instanceof net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket ccp) {
            payload = ccp.payload();
        }
        if (payload == null) return;
        Object nf = this.neoForgeSupport;
        if (nf == null) return;
        Identifier payloadId = payload.type().id();
        java.util.Set<Identifier> inFlight = inFlightLoopbackPayloads.get();
        if (!inFlight.add(payloadId)) {
            return;
        }
        ServerPlayer sp = this.lastActivePlayer;
        try (var ignored = toClient ? HorizonHollowHooks.enterClientSide() : HorizonHollowHooks.enterServerSide()) {
            java.lang.reflect.Method m = nf.getClass().getMethod(
                "dispatchCustomPayload",
                net.minecraft.network.protocol.common.custom.CustomPacketPayload.class,
                boolean.class,
                ServerPlayer.class
            );
            Object handled = m.invoke(nf, payload, toClient, sp);
            if (!toClient && Boolean.TRUE.equals(handled) && sp != null) {
                EntityMeta meta = entityMeta.get(sp);
                if (meta != null) {
                    dirtyInventoryPlayers.add(meta.uuid());
                }
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[PacketLoopback] Error routing " + payloadId + ": " + root);
        } finally {
            inFlight.remove(payloadId);
        }
    }

    @Override
    public Object serverGetProfilePermissions(Object server, Object nameAndId) {
        ServerPlayer sp = this.lastActivePlayer;
        boolean creative = true;
        if (sp != null) {
            try {
                Abilities ab = sp.getAbilities();
                if (ab != null) creative = ab.instabuild;
            } catch (Throwable ignored) {}
        }
        return creative
            ? net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER
            : net.minecraft.server.permissions.LevelBasedPermissionSet.ALL;
    }

    private long internalTickSeq = 0L;

    @SuppressWarnings({"unchecked", "rawtypes"})
    public void tickBlockEntitiesAndEntityInside() {
        long tickNow = ++internalTickSeq;
        HollowClientRuntime crt = this.clientRuntime;
        net.minecraft.client.multiplayer.ClientLevel clientLvl = crt != null ? crt.clientLevel() : null;
        boolean runInvSync = (tickNow % 5L == 0L);
        RandomSource animateRand = clientLvl != null ? clientLvl.getRandom() : null;

        // 1. Tick all loaded mod BlockEntities via real MC 26.3 EntityBlock.getTicker
        //    + run authentic client Block.animateTick at EXACT vanilla MC ClientLevel.animateTick probability:
        //      667/33^3 + 667/65^3 (~2.10%/tick) within Chebyshev radius 16, and 667/65^3 (~0.24%/tick) within radius 32.
        for (var dimEntry : blockEntitiesByDim.entrySet()) {
            String dim = dimEntry.getKey();
            ServerLevel level = levelsByDim.get(dim);
            if (level == null) continue;
            Map<Long, BlockEntity> beMap = dimEntry.getValue();
            if (beMap == null || beMap.isEmpty()) continue;
            for (BlockEntity be : new ArrayList<>(beMap.values())) {
                if (be == null || be.isRemoved()) continue;
                try {
                    BlockPos pos = be.getBlockPos();
                    BlockState state = (BlockState) levelGetBlockState(level, pos);
                    Block block = state.getBlock();
                    if (block instanceof EntityBlock eb) {
                        BlockEntityTicker ticker = eb.getTicker(level, state, (BlockEntityType) be.getType());
                        if (ticker != null) {
                            ticker.tick(level, pos, state, be);
                        }
                    }
                    if (animateRand != null && !state.isAir()) {
                        double animProb = 0.0;
                        for (ServerPlayer sp : onlinePlayersList) {
                            EntityMeta pm = entityMeta.get(sp);
                            if (pm != null && dim.equals(pm.dimensionId())) {
                                double md = Math.max(
                                    Math.abs((pos.getX() + 0.5) - pm.x()),
                                    Math.max(Math.abs((pos.getY() + 0.5) - pm.y()), Math.abs((pos.getZ() + 0.5) - pm.z()))
                                );
                                if (md <= 16.0) {
                                    animProb = (667.0 / 35937.0) + (667.0 / 274625.0);
                                    break;
                                } else if (md <= 32.0) {
                                    animProb = Math.max(animProb, 667.0 / 274625.0);
                                }
                            }
                        }
                        if (animProb > 0.0 && animateRand.nextDouble() < animProb) {
                            try {
                                block.animateTick(state, clientLvl, pos, animateRand);
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    Throwable root = t;
                    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                    NativeBridge.logWarn("[BETick] " + be.getClass().getSimpleName() + " tick warning: " + root);
                }
            }
        }

        // 2. Run universal woven @Inject(tick) Mixin hooks on online players,
        //    increment Entity.tickCount, tick mod Item.inventoryTick, and fire BlockState.entityInside!
        dev.horizonjvm.mixin.MixinEngine me = this.mixinEngine;
        List<dev.horizonjvm.mixin.MixinEngine.TickInjectSpec> tickSpecs =
            me != null ? me.getEntityTickWeaves() : List.of();
        boolean runPosSync = (tickNow % 2L == 0L);
        for (ServerPlayer sp : onlinePlayersList) {
            try {
                sp.tickCount++;
                EntityMeta meta = runPosSync ? refreshPlayerPos(sp, entityMeta.get(sp)) : entityMeta.get(sp);
                if (meta == null) continue;
                ServerLevel level = levelFor(meta.dimensionId());
                if (!tickSpecs.isEmpty()) {
                    org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci =
                        new org.spongepowered.asm.mixin.injection.callback.CallbackInfo("tick", false);
                    for (var spec : tickSpecs) {
                        try {
                            Method m = cachedTickMethods.computeIfAbsent(spec.wovenMethodName(), name -> {
                                try {
                                    Method found = sp.getClass().getMethod(
                                        name,
                                        org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class
                                    );
                                    found.setAccessible(true);
                                    return found;
                                } catch (Throwable ignored) {
                                    return null;
                                }
                            });
                            if (m != null) {
                                m.invoke(sp, ci);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                tickPlayerModInventoryItems(sp, level, runInvSync);
                BlockPos feet = BlockPos.containing(meta.x(), meta.y(), meta.z());
                fireEntityInsideIfModBlock(level, feet, sp);
                BlockPos slightlyBelow = BlockPos.containing(meta.x(), meta.y() - 0.05, meta.z());
                if (!slightlyBelow.equals(feet)) {
                    fireEntityInsideIfModBlock(level, slightlyBelow, sp);
                }
                BlockPos body = BlockPos.containing(meta.x(), meta.y() + 0.5, meta.z());
                if (!body.equals(feet) && !body.equals(slightlyBelow)) {
                    fireEntityInsideIfModBlock(level, body, sp);
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Syncs the player's live Horizon inventory and selects the hotbar slot (0..8) matching
     * the item currently being used in MAIN_HAND so mods that read `player.getInventory().getSelectedSlot()`
     * (e.g. backpacks, handheld storage, pouches, wands) always target the exact held item stack.
     */
    public void alignPlayerSelectedHotbarSlot(
        ServerPlayer player, InteractionHand hand, String itemId, int count, String patchSnbt
    ) {
        if (player == null) return;
        flushDirtyInventoriesToHorizon();
        syncHorizonInventoryToPlayer(player);
        if (hand != InteractionHand.MAIN_HAND || itemId == null || itemId.isBlank()) return;
        Inventory inv = player.getInventory();
        if (inv == null) return;

        int exactMatch = -1;
        int idCountMatch = -1;
        int idMatch = -1;
        String wantedPatch = patchSnbt != null ? patchSnbt.trim() : "";

        for (int slot = 0; slot < 9; slot++) {
            ItemStack st = inv.getItem(slot);
            if (st == null || st.isEmpty()) continue;
            Identifier iid = BuiltInRegistries.ITEM.getKey(st.getItem());
            if (iid == null || !itemId.equals(iid.toString())) continue;
            if (idMatch < 0) idMatch = slot;
            if (st.getCount() == count && idCountMatch < 0) idCountMatch = slot;
            if (!wantedPatch.isEmpty()) {
                String slotPatch = encodeItemStackPatch(st);
                if (wantedPatch.equals(slotPatch)) {
                    exactMatch = slot;
                    break;
                }
            } else if (st.getCount() == count) {
                String slotPatch = encodeItemStackPatch(st);
                if (slotPatch == null || slotPatch.isEmpty()) {
                    exactMatch = slot;
                    break;
                }
            }
        }
        int chosen = exactMatch >= 0 ? exactMatch : (idCountMatch >= 0 ? idCountMatch : idMatch);
        if (chosen >= 0) {
            try {
                inv.setSelectedSlot(chosen);
            } catch (Throwable ignored) {}
        }
    }

    private void tickPlayerModInventoryItems(ServerPlayer player, ServerLevel level, boolean syncFromHorizon) {
        if (player == null || level == null) return;
        // Pull fresh Horizon inventory periodically when no mod container screen is actively editing it
        if (syncFromHorizon && (player.containerMenu == null || player.containerMenu == player.inventoryMenu)) {
            syncHorizonInventoryToPlayer(player);
        }
        Inventory inv = player.getInventory();
        if (inv == null) return;
        int selected = 0;
        try {
            selected = inv.getSelectedSlot();
        } catch (Throwable ignored) {}
        boolean mutated = false;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st == null || st.isEmpty()) continue;
            Identifier iid = BuiltInRegistries.ITEM.getKey(st.getItem());
            if (iid == null || "minecraft".equals(iid.getNamespace())) continue;
            String beforePatch = encodeItemStackPatch(st);
            int beforeCount = st.getCount();
            try {
                net.minecraft.world.entity.EquipmentSlot eqSlot =
                    (i == selected) ? net.minecraft.world.entity.EquipmentSlot.MAINHAND : null;
                st.getItem().inventoryTick(st, level, player, eqSlot);
            } catch (Throwable ignored) {}
            if (st.getCount() != beforeCount || !beforePatch.equals(encodeItemStackPatch(st))) {
                mutated = true;
            }
        }
        if (mutated) {
            EntityMeta meta = entityMeta.get(player);
            if (meta != null) {
                dirtyInventoryPlayers.add(meta.uuid());
            }
            flushDirtyInventoriesToHorizon();
        }
    }

    private void fireEntityInsideIfModBlock(ServerLevel level, BlockPos pos, ServerPlayer player) {
        BlockState state = (BlockState) levelGetBlockState(level, pos);
        if (state == null || state.isAir()) return;
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (blockId == null || "minecraft".equals(blockId.getNamespace())) return;
        try {
            state.entityInside(level, pos, player, InsideBlockEffectApplier.NOOP, false);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[EntityInside] " + blockId + " @ " + pos + " warning: " + root);
        }
    }

    @Override
    public int entityGetId(Object entity) {
        EntityMeta meta = entityMeta.get(entity);
        return meta != null ? meta.entityId() : 0;
    }

    @Override
    public UUID entityGetUuid(Object entity) {
        EntityMeta meta = entityMeta.get(entity);
        return meta != null ? meta.uuid() : new UUID(0L, 0L);
    }

    public EntityMeta refreshPlayerPos(Object entity, EntityMeta meta) {
        if (meta == null) return null;
        double[] live = NativeBridge.getPlayerPos(
            meta.uuid().getMostSignificantBits(),
            meta.uuid().getLeastSignificantBits()
        );
        if (live != null && live.length >= 3) {
            EntityMeta updated = new EntityMeta(
                meta.dimensionId(), meta.entityId(), meta.uuid(), meta.name(), live[0], live[1], live[2]
            );
            entityMeta.put(entity, updated);
            if (entity instanceof Entity e) {
                setFieldSafe(Entity.class, e, "position", new Vec3(live[0], live[1], live[2]));
                setFieldSafe(Entity.class, e, "blockPosition", BlockPos.containing(live[0], live[1], live[2]));
                setFieldSafe(Entity.class, e, "bb", new AABB(live[0] - 0.3, live[1], live[2] - 0.3, live[0] + 0.3, live[1] + 1.8, live[2] + 0.3));
                if (live.length >= 5) {
                    float yaw = (float) live[3];
                    float pitch = (float) live[4];
                    setFieldSafe(Entity.class, e, "yRot", yaw);
                    setFieldSafe(Entity.class, e, "yRotO", yaw);
                    setFieldSafe(Entity.class, e, "xRot", pitch);
                    setFieldSafe(Entity.class, e, "xRotO", pitch);
                    if (e instanceof LivingEntity le) {
                        setFieldSafe(LivingEntity.class, le, "yHeadRot", yaw);
                        setFieldSafe(LivingEntity.class, le, "yHeadRotO", yaw);
                        setFieldSafe(LivingEntity.class, le, "yBodyRot", yaw);
                        setFieldSafe(LivingEntity.class, le, "yBodyRotO", yaw);
                    }
                }
            }
            if (entity == this.lastActivePlayer && this.clientRuntime != null && this.clientRuntime.localPlayer() != null && entity != this.clientRuntime.localPlayer()) {
                float yaw = live.length >= 5 ? (float) live[3] : 0.0f;
                float pitch = live.length >= 5 ? (float) live[4] : 0.0f;
                syncEntityPose(this.clientRuntime.localPlayer(), updated.dimensionId(), live[0], live[1], live[2], yaw, pitch);
            }
            return updated;
        }
        return meta;
    }

    public void syncEntityPos(Entity entity) {
        if (entity != null) {
            refreshPlayerPos(entity, entityMeta.get(entity));
        }
    }

    @Override
    public double entityGetX(Object entity) {
        EntityMeta meta = refreshPlayerPos(entity, entityMeta.get(entity));
        return meta != null ? meta.x() : 0.0;
    }

    @Override
    public double entityGetY(Object entity) {
        EntityMeta meta = refreshPlayerPos(entity, entityMeta.get(entity));
        return meta != null ? meta.y() : 64.0;
    }

    @Override
    public double entityGetZ(Object entity) {
        EntityMeta meta = refreshPlayerPos(entity, entityMeta.get(entity));
        return meta != null ? meta.z() : 0.0;
    }

    @Override
    public float livingGetHealth(Object living) {
        EntityMeta meta = entityMeta.get(living);
        if (meta == null) return 20.0f;
        return NativeBridge.livingGetHealth(meta.dimensionId(), meta.entityId());
    }

    @Override
    public void livingSetHealth(Object living, float health) {
        EntityMeta meta = entityMeta.get(living);
        if (meta != null) {
            NativeBridge.livingSetHealth(meta.dimensionId(), meta.entityId(), health);
        }
    }

    @Override
    public void playerSendMessage(Object player, Object component, boolean overlay) {
        EntityMeta meta = entityMeta.get(player);
        String text = resolveComponentText(component);
        if (meta != null) {
            NativeBridge.playerTell(
                meta.uuid().getMostSignificantBits(),
                meta.uuid().getLeastSignificantBits(),
                text,
                overlay
            );
        } else {
            NativeBridge.serverBroadcast(text);
        }
    }

    @Override
    public boolean playerAddItem(Object player, Object itemStackObj) {
        if (!(itemStackObj instanceof ItemStack stack) || stack.isEmpty()) return false;
        EntityMeta meta = entityMeta.get(player);
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String itemId = id != null ? id.toString() : "minecraft:air";
        int count = Math.max(1, stack.getCount());
        if (meta != null) {
            // Keep latest stack copy for headless/legacy fallback too
            playerBoundItems
                .computeIfAbsent(meta.uuid(), u -> new ConcurrentHashMap<>())
                .put(itemId, stack.copy());

            int damage = 0;
            try {
                damage = stack.getDamageValue();
            } catch (Throwable ignored) {}
            boolean glint = isItemFoil(stack);
            String patchSnbt = encodeItemStackPatch(stack);

            NativeBridge.logEvent(
                "playerAddItem " + itemId + " x" + count
                    + " (dmg=" + damage + ", glint=" + glint + ", patchLen=" + patchSnbt.length() + ")"
            );
            NativeBridge.giveItemFull(
                meta.uuid().getMostSignificantBits(),
                meta.uuid().getLeastSignificantBits(),
                itemId,
                count,
                damage,
                patchSnbt,
                glint
            );
        }
        return true;
    }

    @Override
    public void levelPlaySound(Object level, double x, double y, double z, Object soundHolder, float volume, float pitch) {
        String soundId = resolveSoundHolderId(soundHolder);
        if (soundId == null || soundId.isBlank()) return;
        LevelMeta lm = levelMeta.get(level);
        String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
        NativeBridge.playSound(dim, soundId, x, y, z, volume, pitch);
    }

    @Override
    public void levelPlayEntitySound(Object level, Object targetEntity, Object soundHolder, float volume, float pitch) {
        String soundId = resolveSoundHolderId(soundHolder);
        if (soundId == null || soundId.isBlank()) return;
        LevelMeta lm = levelMeta.get(level);
        String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
        double x = 0.0, y = 64.0, z = 0.0;
        if (targetEntity instanceof Entity e) {
            EntityMeta em = refreshPlayerPos(e, entityMeta.get(e));
            if (em != null) {
                dim = em.dimensionId();
                x = em.x();
                y = em.y();
                z = em.z();
            } else {
                x = e.getX();
                y = e.getY();
                z = e.getZ();
            }
        }
        NativeBridge.playSound(dim, soundId, x, y, z, volume, pitch);
    }

    private static String resolveSoundHolderId(Object soundHolder) {
        if (soundHolder == null) return null;
        try {
            if (soundHolder instanceof Holder<?> h) {
                var key = h.unwrapKey();
                if (key.isPresent()) return key.get().identifier().toString();
                if (h.value() instanceof SoundEvent se) return se.location().toString();
            } else if (soundHolder instanceof SoundEvent se) {
                return se.location().toString();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Override
    public OptionalInt playerOpenMenu(Object playerObj, Object menuProvider) {
        if (!(playerObj instanceof ServerPlayer player) || !(menuProvider instanceof MenuProvider mp)) {
            return OptionalInt.empty();
        }
        String title = "Mod Menu";
        try {
            Component disp = mp.getDisplayName();
            if (disp != null && !disp.getString().isBlank()) title = disp.getString();
        } catch (Throwable ignored) {}

        // Pull the player's live 36-slot inventory & survival vitals from Horizon BEFORE constructing the menu/screen!
        syncPlayerVitals(player);
        syncHorizonInventoryToPlayer(player);

        int windowId = menuCounter.getAndIncrement();
        AbstractContainerMenu menu = null;
        try {
            menu = mp.createMenu(windowId, player.getInventory(), player);
        } catch (Throwable t) {
            NativeBridge.logWarn("[MenuBridge] createMenu error for `" + title + "`: " + t);
        }

        // Always bind ServerPlayer.containerMenu just like vanilla MC 26.3 ServerPlayer.openMenu!
        // Mods' C2S packet handlers (e.g. ServerboundSelectWaystonePacket) verify player.containerMenu!
        if (menu != null) {
            player.containerMenu = menu;
        }

        // Phase 3: Prefer the REAL Fabric 26.3 Client Screen registered in MenuScreens.SCREENS!
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null && menu != null) {
            Component dispComp = Component.translatable(title);
            try {
                Component realDisp = mp.getDisplayName();
                if (realDisp != null) dispComp = realDisp;
            } catch (Throwable ignored) {}
            if (crt.tryOpenMenuScreen(menu, dispComp)) {
                return OptionalInt.of(windowId);
            }
        }

        EntityMeta meta = entityMeta.get(player);
        long uuidHi = meta != null ? meta.uuid().getMostSignificantBits() : 0L;
        long uuidLo = meta != null ? meta.uuid().getLeastSignificantBits() : 0L;
        UUID playerUuid = meta != null ? meta.uuid() : new UUID(uuidHi, uuidLo);

        Map<Integer, MenuDestination> destinations = new LinkedHashMap<>();
        List<Map<String, Object>> slotDescriptors = new ArrayList<>();

        // 1. Generic destination-menu reflection: find any Collection of objects with (getPos, getDimension, getEffectiveName/getName)
        if (menu != null) {
            collectDestinationEntries(menu, destinations, slotDescriptors);
        }

        // 2. Fallback: mirror real AbstractContainerMenu item slots (backpacks, chests, machines)
        if (slotDescriptors.isEmpty() && menu != null && menu.slots != null && !menu.slots.isEmpty()) {
            int maxSlots = Math.min(menu.slots.size(), 54);
            for (int i = 0; i < maxSlots; i++) {
                Slot s = menu.slots.get(i);
                ItemStack st = s != null ? s.getItem() : ItemStack.EMPTY;
                if (st != null && !st.isEmpty()) {
                    Identifier itemId = BuiltInRegistries.ITEM.getKey(st.getItem());
                    Map<String, Object> desc = new LinkedHashMap<>();
                    desc.put("slot", i);
                    desc.put("item", itemId.toString());
                    desc.put("count", st.getCount());
                    desc.put("name", st.getHoverName().getString());
                    slotDescriptors.add(desc);
                }
            }
        }

        if (destinations.isEmpty() && slotDescriptors.isEmpty() && (menu == null || menu.slots == null || menu.slots.isEmpty())) {
            NativeBridge.logEvent("[MenuBridge] Skipping slotless screen `" + title + "` (no slots or destinations)");
            boolean openedEdit = handleSlotlessEditMenu(menu, title, player, playerUuid, uuidHi, uuidLo);
            if (!openedEdit && title.toLowerCase(java.util.Locale.ROOT).contains("selection")) {
                NativeBridge.playerTell(
                    uuidHi, uuidLo,
                    "[Waystones] No matching waystones activated yet for this item/block!",
                    false
                );
            }
            return OptionalInt.of(windowId);
        }

        String displayTitle = modTranslations.getOrDefault(title, humanizeTranslationKey(title));
        activeMenus.put(playerUuid, new ActiveMenuSession(player, menu, destinations));

        // Destination-based screens (Waystones, Sharestones, Warp Stone, Warp Scroll, etc.) render
        // using Horizon's native Selection Screen (with live search & real distances) matching MC 26.3!
        if (!destinations.isEmpty()) {
            EntityMeta liveMeta = refreshPlayerPos(player, meta);
            double px = liveMeta != null ? liveMeta.x() : 0.0;
            double py = liveMeta != null ? liveMeta.y() : 64.0;
            double pz = liveMeta != null ? liveMeta.z() : 0.0;
            String pDim = liveMeta != null ? liveMeta.dimensionId() : "minecraft:overworld";

            // Detect current location Waystone if opened from a Waystone block (e.g., menu.getWaystoneFrom())
            Object fromObj = menu != null ? invokeNoArg(menu, "getWaystoneFrom") : null;
            if (fromObj == null && menu != null) {
                fromObj = invokeNoArg(menu, "getFromWaystone");
            }
            BlockPos fromPos = fromObj != null && invokeNoArg(fromObj, "getPos") instanceof BlockPos bp ? bp : null;
            String fromDim = pDim;
            if (fromObj != null && invokeNoArg(fromObj, "getDimension") instanceof ResourceKey<?> rk) {
                fromDim = rk.identifier().toString();
            }
            String fromName = fromObj != null ? extractReadableName(fromObj) : "";
            String subtitle = !fromName.isBlank() ? ("Current Location: " + fromName) : "";

            List<Map<String, Object>> selectEntries = new ArrayList<>();
            for (var entry : destinations.entrySet()) {
                int slotIdx = entry.getKey();
                MenuDestination d = entry.getValue();
                boolean isCurrent = fromPos != null
                    && fromPos.getX() == d.x()
                    && fromPos.getY() == d.y()
                    && fromPos.getZ() == d.z()
                    && fromDim.equals(d.dimension());
                String distText;
                if (pDim.equals(d.dimension())) {
                    long meters = Math.round(Math.sqrt(
                        Math.pow(d.x() + 0.5 - px, 2)
                            + Math.pow(d.y() - py, 2)
                            + Math.pow(d.z() + 0.5 - pz, 2)
                    ));
                    distText = meters + "m";
                } else {
                    distText = d.dimension().contains("nether") ? "Nether"
                        : d.dimension().contains("end") ? "End" : d.dimension();
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("slot", slotIdx);
                item.put("name", d.name());
                item.put("distance", distText);
                item.put("current", isCurrent);
                selectEntries.add(item);
            }

            NativeBridge.logEvent(
                "[MenuBridge] Opening native selection screen `" + displayTitle + "` (destinations="
                    + destinations.size() + ", subtitle=\"" + subtitle + "\")"
            );
            NativeBridge.openSelectionScreen(
                uuidHi, uuidLo, displayTitle, subtitle, MiniJson.stringify(selectEntries)
            );
            return OptionalInt.of(windowId);
        }

        int containerSlots = 0;
        if (menu != null && menu.slots != null) {
            for (Slot s : menu.slots) {
                if (s != null && !(s.container instanceof net.minecraft.world.entity.player.Inventory)) {
                    containerSlots++;
                }
            }
            if (containerSlots == 0 && menu.slots.size() > 36) {
                containerSlots = menu.slots.size() - 36;
            }
        }
        int effectiveSlots = Math.max(containerSlots, slotDescriptors.size());
        int rows = Math.clamp((effectiveSlots + 8) / 9, 1, 6);
        String slotsJson = MiniJson.stringify(slotDescriptors);
        NativeBridge.logEvent(
            "[MenuBridge] Opening `" + displayTitle + "` (rows=" + rows
                + ", containerSlots=" + containerSlots + ", nonEmpty=" + slotDescriptors.size() + ")"
        );
        int opened = NativeBridge.openChestMenu(uuidHi, uuidLo, rows, displayTitle, slotsJson);
        return OptionalInt.of(opened > 0 ? opened : windowId);
    }

    private static String humanizeTranslationKey(String raw) {
        if (raw == null || raw.isBlank()) return "Mod Menu";
        if (!raw.contains(".") || raw.contains(" ")) return raw;
        String tail = raw.substring(raw.lastIndexOf('.') + 1);
        String[] parts = tail.split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return sb.isEmpty() ? raw : sb.toString();
    }

    private void collectDestinationEntries(
        AbstractContainerMenu menu,
        Map<Integer, MenuDestination> outDestinations,
        List<Map<String, Object>> outSlots
    ) {
        Class<?> cls = menu.getClass();
        while (cls != null && cls != AbstractContainerMenu.class && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object val = f.get(menu);
                    if (!(val instanceof Collection<?> col) || col.isEmpty()) continue;
                    int slotIdx = 0;
                    for (Object elem : col) {
                        if (elem == null || slotIdx >= 54) break;
                        MenuDestination dest = tryExtractDestination(elem);
                        if (dest != null) {
                            outDestinations.put(slotIdx, dest);
                            Map<String, Object> desc = new LinkedHashMap<>();
                            desc.put("slot", slotIdx);
                            desc.put("item", dest.iconItem());
                            desc.put("count", 1);
                            desc.put("name", dest.name());
                            desc.put("lore", List.of(
                                "Dimension: " + dest.dimension(),
                                "Coords: " + dest.x() + ", " + dest.y() + ", " + dest.z(),
                                "Click to teleport!"
                            ));
                            outSlots.add(desc);
                            slotIdx++;
                        }
                    }
                    if (!outDestinations.isEmpty()) return;
                } catch (Throwable ignored) {}
            }
            cls = cls.getSuperclass();
        }
    }

    private MenuDestination tryExtractDestination(Object elem) {
        try {
            Object posObj = invokeNoArg(elem, "getPos");
            Object dimObj = invokeNoArg(elem, "getDimension");
            if (!(posObj instanceof BlockPos pos)) return null;
            String dim = "minecraft:overworld";
            if (dimObj instanceof ResourceKey<?> rk) {
                dim = rk.identifier().toString();
            } else if (dimObj != null) {
                dim = dimObj.toString();
            }
            String name = extractReadableName(elem);
            if (name.isBlank()) {
                name = "Waystone (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")";
            }
            // Pick the real block's item icon at pos if available, else sensible default
            String icon = "minecraft:lodestone";
            try {
                String spec = NativeBridge.getBlockStateSpec(dim, pos.getX(), pos.getY(), pos.getZ());
                int br = spec.indexOf('[');
                String blockId = br >= 0 ? spec.substring(0, br) : spec;
                Identifier parsed = Identifier.tryParse(blockId);
                if (parsed != null && !"minecraft:air".equals(blockId) && BuiltInRegistries.ITEM.containsKey(parsed)) {
                    icon = blockId;
                } else {
                    Identifier fallbackWs = Identifier.tryParse("waystones:andesite_waystone");
                    if (fallbackWs != null && BuiltInRegistries.ITEM.containsKey(fallbackWs)) {
                        icon = "waystones:andesite_waystone";
                    }
                }
            } catch (Throwable ignored) {}
            return new MenuDestination(name, dim, pos.getX(), pos.getY(), pos.getZ(), icon, elem);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractReadableName(Object elem) {
        if (elem == null) return "";
        Object nameObj = invokeNoArg(elem, "getEffectiveName");
        String s = componentToString(nameObj);
        if (s.isBlank() || s.startsWith("gui.") || s.startsWith("waystones.")) {
            String raw = componentToString(invokeNoArg(elem, "getName"));
            if (!raw.isBlank() && !raw.startsWith("gui.")) s = raw;
        }
        return s.startsWith("gui.") ? "" : s;
    }

    private static String componentToString(Object obj) {
        if (obj instanceof Component c) {
            String s = c.getString();
            return s != null ? s.trim() : "";
        }
        return obj != null ? obj.toString().trim() : "";
    }

    private boolean handleSlotlessEditMenu(
        AbstractContainerMenu menu, String rawTitle, ServerPlayer player, UUID playerUuid, long uuidHi, long uuidLo
    ) {
        if (menu == null) return false;
        Object rawTarget = invokeNoArg(menu, "getWaystone");
        if (rawTarget == null) {
            for (Field f : menu.getClass().getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(menu);
                    if (v != null && invokeNoArg(v, "getPos") instanceof BlockPos) {
                        rawTarget = v;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        Object editable = unwrapMutableNamed(rawTarget);
        if (editable == null) return false;

        // Pre-generate random name candidates using the mod's own name generator (e.g., Waystones NameGeneratorManager)
        List<String> candidates = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        for (int i = 0; i < 8; i++) {
            String gen = tryGenerateModName(player, editable);
            if (gen != null && !gen.isBlank() && seenNames.add(gen)) {
                candidates.add(gen);
            }
        }
        if (candidates.isEmpty()) {
            candidates.add("Waystone #" + unnamedCounter.get());
            candidates.add("Outpost #" + (unnamedCounter.get() + 1));
            candidates.add("Sanctuary #" + (unnamedCounter.get() + 2));
        }

        String currentName = extractReadableName(editable);
        if (currentName.isBlank()) {
            String initialDefault = candidates.getFirst();
            if (applyObjectName(editable, initialDefault)) {
                currentName = initialDefault;
                unnamedCounter.incrementAndGet();
            }
        }

        String screenTitle = humanizeTranslationKey(rawTitle);
        if (screenTitle.toLowerCase(java.util.Locale.ROOT).contains("settings")) {
            screenTitle = "Edit Waystone";
        }
        String subtitle = "Visible upon Activation";
        Object posObj = invokeNoArg(editable, "getPos");
        if (posObj instanceof BlockPos bp) {
            subtitle = "Visible upon Activation  |  (" + bp.getX() + ", " + bp.getY() + ", " + bp.getZ() + ")";
        }

        // Keep rename target active for both the native GUI dialog AND chat fallback
        pendingRenames.put(playerUuid, new PendingRename(editable, System.currentTimeMillis() + 120_000L));
        NativeBridge.openEditScreen(uuidHi, uuidLo, screenTitle, currentName, subtitle, MiniJson.stringify(candidates));
        saveAllModPersistence();
        return true;
    }

    private static Object unwrapMutableNamed(Object obj) {
        Object cur = obj;
        for (int depth = 0; depth < 4 && cur != null; depth++) {
            try {
                cur.getClass().getMethod("setName", Component.class);
                return cur;
            } catch (NoSuchMethodException ignored) {}
            Object backing = invokeNoArg(cur, "getBackingWaystone");
            if (backing == null || backing == cur) break;
            cur = backing;
        }
        return null;
    }

    private static boolean applyObjectName(Object editable, String newName) {
        try {
            Method setName = editable.getClass().getMethod("setName", Component.class);
            setName.invoke(editable, Component.literal(newName));
            return true;
        } catch (Throwable t) {
            NativeBridge.logWarn("[Rename] setName warning: " + t);
            return false;
        }
    }

    private String tryGenerateModName(ServerPlayer player, Object target) {
        try {
            ClassLoader cl = target.getClass().getClassLoader();
            Class<?> mgrCls = Class.forName("net.blay09.mods.waystones.worldgen.namegen.NameGeneratorManager", false, cl);
            Class<?> modeCls = Class.forName("net.blay09.mods.waystones.worldgen.namegen.NameGenerationMode", false, cl);
            Class<?> wsApiCls = Class.forName("net.blay09.mods.waystones.api.Waystone", false, cl);
            Object mgr = mgrCls.getMethod("get", MinecraftServer.class).invoke(null, serverProxy);
            Object mode = modeCls.getEnumConstants()[0];
            for (Object c : modeCls.getEnumConstants()) {
                if ("RANDOM_ONLY".equals(c.toString()) || "PRESET_FIRST".equals(c.toString())) {
                    mode = c;
                    break;
                }
            }
            Method getName = mgrCls.getMethod(
                "getName",
                net.minecraft.world.level.LevelAccessor.class,
                wsApiCls,
                RandomSource.class,
                modeCls
            );
            Object comp = getName.invoke(mgr, player.level(), target, RandomSource.create(), mode);
            String s = componentToString(comp);
            if (!s.isBlank()) return s;
        } catch (Throwable ignored) {}
        return null;
    }

    public boolean applyPendingRename(long uuidHi, long uuidLo, String rawText) {
        if (rawText == null) return false;
        String trimmed = rawText.trim();
        if (trimmed.isEmpty() || trimmed.length() > 40) return false;
        UUID uuid = new UUID(uuidHi, uuidLo);
        PendingRename pending = pendingRenames.remove(uuid);
        if (pending == null) return false;
        if (applyObjectName(pending.targetObj(), trimmed)) {
            NativeBridge.logEvent("[EditScreen] Saved name `" + trimmed + "`");
            NativeBridge.playerTell(uuidHi, uuidLo, "[Waystone] Saved name: \"" + trimmed + "\"", false);
            saveAllModPersistence();
            return true;
        }
        return false;
    }

    public boolean tryHandlePendingRename(long uuidHi, long uuidLo, String rawText) {
        if (rawText == null) return false;
        String trimmed = rawText.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.length() > 40) return false;
        UUID uuid = new UUID(uuidHi, uuidLo);
        PendingRename pending = pendingRenames.get(uuid);
        if (pending == null) return false;
        if (System.currentTimeMillis() > pending.expiresAtMs()) {
            pendingRenames.remove(uuid);
            return false;
        }
        pendingRenames.remove(uuid);
        if (applyObjectName(pending.targetObj(), trimmed)) {
            NativeBridge.logEvent("[Rename] Renamed target to `" + trimmed + "`");
            NativeBridge.playerTell(uuidHi, uuidLo, "[Waystone] Renamed to \"" + trimmed + "\"!", false);
            saveAllModPersistence();
            return true;
        }
        return false;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void handleMenuClick(long uuidHi, long uuidLo, int window, int slot, int button, int mode) {
        UUID uuid = new UUID(uuidHi, uuidLo);
        ActiveMenuSession session = activeMenus.get(uuid);
        if (session == null) return;
        MenuDestination dest = session.destinations().get(slot);
        if (dest != null) {
            NativeBridge.logEvent(
                "[MenuBridge] Player clicked destination `" + dest.name() + "` -> "
                    + dest.dimension() + " (" + dest.x() + ", " + dest.y() + ", " + dest.z() + ")"
            );
            activeMenus.remove(uuid);
            NativeBridge.closeMenu(uuidHi, uuidLo);

            double tx = dest.x() + 0.5;
            double ty = dest.y();
            double tz = dest.z() + 0.5;
            float yaw = 0.0f;
            boolean resolved = false;

            // 1. Prefer the mod's own safe destination resolver (e.g., Waystone.resolveDestination(ServerLevel))
            if (dest.targetObj() != null) {
                try {
                    ServerLevel targetLvl = levelFor(dest.dimension());
                    Method resMethod = dest.targetObj().getClass().getMethod("resolveDestination", ServerLevel.class);
                    Object optObj = resMethod.invoke(dest.targetObj(), targetLvl);
                    if (optObj instanceof Optional<?> opt && opt.isPresent()) {
                        Object td = opt.get();
                        Object locObj = invokeNoArg(td, "location");
                        Object dirObj = invokeNoArg(td, "direction");
                        if (locObj instanceof Vec3 loc) {
                            tx = loc.x;
                            ty = loc.y;
                            tz = loc.z;
                            resolved = true;
                        }
                        if (dirObj instanceof Direction dir) {
                            yaw = dir.toYRot();
                        }
                    }
                } catch (Throwable ignored) {}
            }

            // 2. Fallback: step 1 block in front of the destination block's facing so player never spawns inside it
            if (!resolved) {
                String spec = NativeBridge.getBlockStateSpec(dest.dimension(), dest.x(), dest.y(), dest.z());
                Direction front = Direction.NORTH;
                if (spec.contains("facing=south")) front = Direction.SOUTH;
                else if (spec.contains("facing=east")) front = Direction.EAST;
                else if (spec.contains("facing=west")) front = Direction.WEST;
                tx = dest.x() + front.getStepX() + 0.5;
                ty = dest.y();
                tz = dest.z() + front.getStepZ() + 0.5;
                yaw = front.getOpposite().toYRot();
            }

            NativeBridge.teleportEntity(uuidHi, uuidLo, dest.dimension(), tx, ty, tz, yaw, 0.0f);
            NativeBridge.playerTell(uuidHi, uuidLo, "Teleported to " + dest.name() + "!", false);
            return;
        }
        if (session.menu() != null && slot >= 0 && slot < session.menu().slots.size()) {
            try {
                session.menu().clicked(slot, button, ContainerInput.PICKUP, session.player());
            } catch (Throwable t) {
                NativeBridge.logWarn("[MenuBridge] menu.clicked error: " + t);
            }
        }
    }

    public void handleMenuClosed(long uuidHi, long uuidLo, int window) {
        UUID uuid = new UUID(uuidHi, uuidLo);
        ActiveMenuSession removed = activeMenus.remove(uuid);
        if (removed != null && removed.menu() != null) {
            try {
                removed.menu().removed(removed.player());
            } catch (Throwable ignored) {}
        }
    }

    public CommandSourceStack commandSourceFor(String dimensionId, int playerId, long uuidHi, long uuidLo, String senderName) {
        String dim = (dimensionId != null && !dimensionId.isBlank()) ? dimensionId : "minecraft:overworld";
        ServerPlayer player = null;
        if (uuidHi != 0L || uuidLo != 0L) {
            NativeBridge.PlayerVitals v = NativeBridge.getPlayerVitals(uuidHi, uuidLo);
            if (v != null && v.dimension() != null && !v.dimension().isBlank()) {
                dim = v.dimension();
            }
            player = playerFor(dim, playerId, uuidHi, uuidLo, senderName);
            syncEntityPos(player);
            syncPlayerVitals(player);
        }
        ServerLevel level = levelFor(dim);
        String safeName = (senderName != null && !senderName.isBlank()) ? senderName : "Server";
        Vec3 pos = player != null ? player.position() : new Vec3(0.0, 64.0, 0.0);
        net.minecraft.world.phys.Vec2 rot = player != null
            ? new net.minecraft.world.phys.Vec2(player.getXRot(), player.getYRot())
            : net.minecraft.world.phys.Vec2.ZERO;

        CommandSourceStack source;
        try {
            source = (player != null)
                ? new CommandSourceStack(
                    net.minecraft.commands.CommandSource.NULL,
                    pos,
                    rot,
                    level,
                    net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
                    serverProxy,
                    player
                )
                : new CommandSourceStack(
                    net.minecraft.commands.CommandSource.NULL,
                    pos,
                    rot,
                    level,
                    net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS,
                    Component.literal(safeName),
                    serverProxy
                );
        } catch (Throwable ignored) {
            source = allocateProxy(CommandSourceStack.class);
            setFieldSafe(CommandSourceStack.class, source, "source", net.minecraft.commands.CommandSource.NULL);
            setFieldSafe(CommandSourceStack.class, source, "worldPosition", pos);
            setFieldSafe(CommandSourceStack.class, source, "rotation", rot);
            setFieldSafe(CommandSourceStack.class, source, "level", level);
            setFieldSafe(CommandSourceStack.class, source, "permissions", net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS);
            setFieldSafe(CommandSourceStack.class, source, "server", serverProxy);
            setFieldSafe(CommandSourceStack.class, source, "entity", player);
            setFieldSafe(CommandSourceStack.class, source, "anchor", net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.FEET);
            setFieldSafe(CommandSourceStack.class, source, "resultCallback", net.minecraft.commands.CommandResultCallback.EMPTY);
        }
        HorizonHollowHooks.markHorizonCommandSource(source);
        commandSourceMeta.put(source, new CommandSourceMeta(player, level, safeName));
        return source;
    }

    @Override
    public void commandSourceSendSuccess(Object source, Object componentSupplier, boolean broadcast) {
        Object comp = (componentSupplier instanceof java.util.function.Supplier<?> s) ? s.get() : componentSupplier;
        commandSourceSendSystemMessage(source, comp);
    }

    @Override
    public void commandSourceSendFailure(Object source, Object component) {
        commandSourceSendSystemMessage(source, component);
    }

    @Override
    public void commandSourceSendSystemMessage(Object source, Object component) {
        CommandSourceMeta meta = commandSourceMeta.get(source);
        if (meta != null && meta.player() != null) {
            playerSendMessage(meta.player(), component, false);
        } else {
            String text = (component instanceof Component c) ? c.getString() : String.valueOf(component);
            NativeBridge.serverBroadcast(text);
        }
    }

    @Override
    public Object commandSourceGetPlayer(Object source) {
        CommandSourceMeta meta = commandSourceMeta.get(source);
        return meta != null ? meta.player() : null;
    }

    @Override
    public Object commandSourceGetLevel(Object source) {
        CommandSourceMeta meta = commandSourceMeta.get(source);
        return meta != null ? meta.level() : levelFor("minecraft:overworld");
    }

    @Override
    public Object commandSourceGetServer(Object source) {
        return serverProxy;
    }

    @Override
    public String commandSourceGetTextName(Object source) {
        CommandSourceMeta meta = commandSourceMeta.get(source);
        return meta != null ? meta.textName() : "Server";
    }

    public void setSavedDataDir(Path dir) {
        if (dir != null) {
            this.baseSavedDataDir = dir;
            this.savedDataDir = dir;
        }
    }

    /**
     * Isolates all mod SavedData, BlockEntity NBT, and player NBT to the currently open world.
     * Detects the active singleplayer world via Horizon's `saves/<world>/session.lock` OS lock
     * (storing mod data directly inside `<world>/data/horizon_jvm/`), falling back to a seed-keyed
     * folder under `baseSavedDataDir` for dedicated servers or headless tests.
     */
    public synchronized void beginWorldSession() {
        if (worldSessionActive) return;
        resetWorldRuntimeState();
        this.savedDataDir = resolvePerWorldSavedDataDir();
        this.worldSessionActive = true;
        NativeBridge.logInfo("[Persistence] Bound per-world mod storage -> " + this.savedDataDir);
        loadAllModPersistence();
    }

    /** Clears all per-world in-memory state after saving so data never leaks between worlds. */
    public synchronized void endWorldSession() {
        resetWorldRuntimeState();
        this.worldSessionActive = false;
    }

    private void resetWorldRuntimeState() {
        this.savedDataStorage = null;
        blockEntitiesByDim.clear();
        persistedBeTagsByDim.clear();
        persistedPlayerData.clear();
        for (ServerPlayer sp : playersByUuid.values()) {
            entityMeta.remove(sp);
        }
        playersByUuid.clear();
        onlinePlayersList.clear();
        this.lastActivePlayer = null;
        activeMenus.clear();
        pendingRenames.clear();
        dirtyInventoryPlayers.clear();
        lastSyncedVitals.clear();
        levelSeedsByDim.clear();
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null) {
            crt.setActiveScreen(null);
        }
    }

    private Path resolvePerWorldSavedDataDir() {
        // 1. Detect active singleplayer save via OS lock on `<instanceDir>/saves/<world>/session.lock`
        //    (or most recently touched `session.lock` within the last 15 seconds if OS lock isn't exclusive)
        try {
            Path stagingDir = baseSavedDataDir.getParent();
            Path instanceDir = stagingDir != null ? stagingDir.getParent() : null;
            Path savesDir = instanceDir != null ? instanceDir.resolve("saves") : null;
            if (savesDir != null && Files.isDirectory(savesDir)) {
                List<Path> lockedWorlds = new ArrayList<>();
                Path newestRecentWorld = null;
                long newestMillis = 0L;
                long cutoff = System.currentTimeMillis() - 15_000L;
                try (var stream = Files.list(savesDir)) {
                    for (Path worldDir : stream.toList()) {
                        if (!Files.isDirectory(worldDir)) continue;
                        Path lockFile = worldDir.resolve("session.lock");
                        if (!Files.isRegularFile(lockFile)) continue;
                        if (isSessionLockHeld(lockFile)) {
                            lockedWorlds.add(worldDir);
                        }
                        try {
                            long mtime = Files.getLastModifiedTime(lockFile).toMillis();
                            if (mtime >= cutoff && mtime > newestMillis) {
                                newestMillis = mtime;
                                newestRecentWorld = worldDir;
                            }
                        } catch (java.io.IOException ignored) {}
                    }
                }
                if (lockedWorlds.size() == 1) {
                    return lockedWorlds.get(0).resolve("data").resolve("horizon_jvm");
                }
                if (newestRecentWorld != null) {
                    return newestRecentWorld.resolve("data").resolve("horizon_jvm");
                }
            }
        } catch (Throwable ignored) {}

        return baseSavedDataDir.resolve("default");
    }

    private static boolean isSessionLockHeld(Path lockFile) {
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
            lockFile,
            java.nio.file.StandardOpenOption.WRITE
        )) {
            java.nio.channels.FileLock lock = ch.tryLock();
            if (lock == null) {
                return true;
            }
            lock.release();
            return false;
        } catch (java.nio.channels.OverlappingFileLockException e) {
            return true;
        } catch (java.io.IOException e) {
            // On Windows, opening a file locked by another handle / process throws IOException
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private final Map<ResourceKey<? extends Registry<?>>, Registry<?>> dynamicFallbackRegistries = new ConcurrentHashMap<>();
    private final Map<String, Long> levelSeedsByDim = new ConcurrentHashMap<>();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void seedWorldgenFallbackRegistry(ResourceKey<?> key, MappedRegistry reg) {
        try {
            if (Registries.PROCESSOR_LIST.equals(key)) {
                ResourceKey emptyKey = ResourceKey.create((ResourceKey) key, Identifier.withDefaultNamespace("empty"));
                reg.register(
                    emptyKey,
                    new net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorList(List.of()),
                    net.minecraft.core.RegistrationInfo.BUILT_IN
                );
            } else if (Registries.TEMPLATE_POOL.equals(key)) {
                ResourceKey emptyKey = ResourceKey.create((ResourceKey) key, Identifier.withDefaultNamespace("empty"));
                var emptyPool = new net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool(
                    Holder.direct(null),
                    List.of()
                );
                Holder emptyHolder = reg.register(emptyKey, emptyPool, net.minecraft.core.RegistrationInfo.BUILT_IN);
                for (String poolPath : List.of(
                    "village/plains/houses", "village/plains/zombie/houses",
                    "village/desert/houses", "village/desert/zombie/houses",
                    "village/savanna/houses", "village/savanna/zombie/houses",
                    "village/snowy/houses", "village/snowy/zombie/houses",
                    "village/taiga/houses", "village/taiga/zombie/houses"
                )) {
                    ResourceKey pk = ResourceKey.create((ResourceKey) key, Identifier.withDefaultNamespace(poolPath));
                    reg.register(
                        pk,
                        new net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool(emptyHolder, List.of()),
                        net.minecraft.core.RegistrationInfo.BUILT_IN
                    );
                }
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[RegistrySeed] Warning seeding " + key + ": " + t.getMessage());
        }
    }

    @Override
    public Object serverRegistryAccess(Object server) {
        RegistryAccess.Frozen acc = cachedRegistryAccess;
        if (acc == null) {
            RegistryAccess.Frozen base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            acc = new RegistryAccess.Frozen() {
                @Override
                @SuppressWarnings("unchecked")
                public <E> Optional<Registry<E>> lookup(ResourceKey<? extends Registry<? extends E>> key) {
                    Optional<Registry<E>> found = base.lookup(key);
                    if (found.isPresent()) return found;
                    Registry<?> fallback = dynamicFallbackRegistries.computeIfAbsent(key, k -> {
                        @SuppressWarnings("rawtypes")
                        MappedRegistry reg = new MappedRegistry((ResourceKey) k, Lifecycle.stable());
                        seedWorldgenFallbackRegistry(k, reg);
                        reg.bindAllTagsToEmpty();
                        reg.freeze();
                        return reg;
                    });
                    return Optional.of((Registry<E>) fallback);
                }

                @Override
                public Stream<RegistryEntry<?>> registries() {
                    return base.registries();
                }
            };
            cachedRegistryAccess = acc;
        }
        return acc;
    }

    @Override
    public Object serverOverworld(Object server) {
        return levelFor("minecraft:overworld");
    }

    @Override
    public Object serverGetLevel(Object server, Object dimensionKey) {
        if (dimensionKey instanceof ResourceKey<?> rk) {
            return levelFor(rk.identifier().toString());
        }
        return levelFor("minecraft:overworld");
    }

    @Override
    public Object serverGetAllLevels(Object server) {
        levelFor("minecraft:overworld");
        levelFor("minecraft:the_nether");
        levelFor("minecraft:the_end");
        return List.copyOf(levelsByDim.values());
    }

    @Override
    public Object entityTeleportTransition(Object entity, Object transitionObj) {
        if (transitionObj instanceof TeleportTransition tt) {
            ServerLevel targetLevel = tt.newLevel();
            Vec3 pos = tt.position();
            entityTeleportTo(entity, targetLevel, pos.x, pos.y, pos.z, tt.yRot(), tt.xRot());
        }
        return entity;
    }

    @Override
    public boolean entityTeleportTo(Object entity, Object targetLevel, double x, double y, double z, float yaw, float pitch) {
        EntityMeta meta = refreshPlayerPos(entity, entityMeta.get(entity));
        String dim = "minecraft:overworld";
        ServerLevel resolvedTarget = null;
        if (targetLevel instanceof ServerLevel sl) {
            resolvedTarget = sl;
            LevelMeta lm = levelMeta.get(sl);
            if (lm != null) dim = lm.dimensionId();
        } else if (targetLevel != null) {
            LevelMeta lm = levelMeta.get(targetLevel);
            if (lm != null) dim = lm.dimensionId();
            resolvedTarget = levelFor(dim);
        } else if (meta != null) {
            dim = meta.dimensionId();
            resolvedTarget = levelFor(dim);
        }
        long uuidHi = meta != null ? meta.uuid().getMostSignificantBits() : 0L;
        long uuidLo = meta != null ? meta.uuid().getLeastSignificantBits() : 0L;
        if (meta != null) {
            entityMeta.put(entity, new EntityMeta(dim, meta.entityId(), meta.uuid(), meta.name(), x, y, z));
        }
        if (entity instanceof Entity ent) {
            if (resolvedTarget != null) {
                setFieldSafe(Entity.class, ent, "level", resolvedTarget);
            }
            setFieldSafe(Entity.class, ent, "position", new Vec3(x, y, z));
            setFieldSafe(Entity.class, ent, "blockPosition", BlockPos.containing(x, y, z));
            setFieldSafe(Entity.class, ent, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
        }
        if (entity == this.lastActivePlayer && this.clientRuntime != null && meta != null) {
            this.clientRuntime.syncLocalPlayerIdentity(dim, meta.entityId(), meta.uuid(), meta.name());
            if (this.clientRuntime.localPlayer() != null) {
                syncEntityPose(this.clientRuntime.localPlayer(), dim, x, y, z, yaw, pitch);
            }
        }
        return NativeBridge.teleportEntity(uuidHi, uuidLo, dim, x, y, z, yaw, pitch);
    }

    @Override
    public void playerCloseContainer(Object playerObj) {
        if (playerObj instanceof ServerPlayer sp) {
            try (var ignored = HorizonHollowHooks.enterServerSide()) {
                AbstractContainerMenu cm = sp.containerMenu;
                sp.containerMenu = sp.inventoryMenu;
                if (cm != null && cm != sp.inventoryMenu) {
                    try {
                        cm.removed(sp);
                    } catch (Throwable ignored2) {}
                }
                EntityMeta meta = entityMeta.get(sp);
                if (meta != null) {
                    dirtyInventoryPlayers.add(meta.uuid());
                }
                flushDirtyInventoriesToHorizon();
                if (savedDataStorage != null) {
                    try {
                        savedDataStorage.saveAndJoin();
                    } catch (Throwable ignored2) {}
                }
            }
        }
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null && crt.hasActiveScreen()) {
            crt.setActiveScreen(null);
        }
    }

    @Override
    public int levelSendParticles(
        Object levelObj, Object particleOptionsObj, double x, double y, double z,
        int count, double dx, double dy, double dz, double speed
    ) {
        if (!(particleOptionsObj instanceof net.minecraft.core.particles.ParticleOptions po)) {
            return 0;
        }
        try {
            Identifier id = BuiltInRegistries.PARTICLE_TYPE.getKey(po.getType());
            if (id == null) return 0;
            LevelMeta lm = levelMeta.get(levelObj);
            String dim = lm != null ? lm.dimensionId() : "minecraft:overworld";
            NativeBridge.spawnParticles(dim, id.toString(), x, y, z, dx, dy, dz, speed, Math.max(1, count));
            return Math.max(1, count);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    @Override
    public void clientAddParticle(Object levelObj, Object particleOptionsObj, double x, double y, double z, double dx, double dy, double dz) {
        if (!(particleOptionsObj instanceof net.minecraft.core.particles.ParticleOptions po)) {
            return;
        }
        try {
            Identifier id = BuiltInRegistries.PARTICLE_TYPE.getKey(po.getType());
            if (id == null) return;
            String dim = "minecraft:overworld";
            if (levelObj instanceof Level lvl && lvl.dimension() != null) {
                dim = lvl.dimension().identifier().toString();
            }
            NativeBridge.spawnParticles(dim, id.toString(), x, y, z, dx, dy, dz, 0.0, 1);
        } catch (Throwable ignored) {}
    }

    @Override
    public void clientSetScreen(Object guiOrMc, Object screen) {
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null) {
            crt.setActiveScreen(screen instanceof net.minecraft.client.gui.screens.Screen s ? s : null);
        }
    }

    @Override
    public Object clientPlaySound(Object soundManager, Object soundInstance) {
        HollowClientRuntime crt = this.clientRuntime;
        return crt != null ? crt.handleClientPlaySound(soundInstance) : null;
    }

    @Override
    public void clientBlurBackground(Object guiGraphics) {
        HollowClientRuntime crt = this.clientRuntime;
        if (crt != null) {
            crt.handleBlurBackground(guiGraphics);
        }
    }

    @Override
    public synchronized Object serverGetDataStorage(Object serverOrLevel) {
        if (savedDataStorage == null) {
            try {
                Files.createDirectories(savedDataDir);
                savedDataStorage = new SavedDataStorage(
                    savedDataDir,
                    DataFixers.getDataFixer(),
                    (RegistryAccess.Frozen) serverRegistryAccess(serverProxy)
                );
            } catch (Throwable t) {
                NativeBridge.logWarn("[SavedDataStorage] Failed creating SavedDataStorage: " + t);
            }
        }
        return savedDataStorage;
    }

    public void loadAllModPersistence() {
        try {
            Files.createDirectories(savedDataDir);
            Path bePath = savedDataDir.resolve("horizon-block-entities.nbt");
            if (Files.isRegularFile(bePath)) {
                CompoundTag root = NbtIo.readCompressed(bePath, NbtAccounter.unlimitedHeap());
                int loaded = 0;
                for (String dim : root.keySet()) {
                    Optional<CompoundTag> dimOpt = root.getCompound(dim);
                    if (dimOpt.isEmpty()) continue;
                    CompoundTag dimTag = dimOpt.get();
                    Map<Long, CompoundTag> dimMap = persistedBeTagsByDim.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
                    for (String posKey : dimTag.keySet()) {
                        Optional<CompoundTag> beOpt = dimTag.getCompound(posKey);
                        if (beOpt.isPresent()) {
                            try {
                                dimMap.put(Long.parseLong(posKey), beOpt.get());
                                loaded++;
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                }
                if (loaded > 0) {
                    NativeBridge.logInfo("[Persistence] Loaded " + loaded + " saved BlockEntity NBT record(s)");
                }
            }
            Path plPath = savedDataDir.resolve("horizon-player-data.nbt");
            if (Files.isRegularFile(plPath)) {
                CompoundTag root = NbtIo.readCompressed(plPath, NbtAccounter.unlimitedHeap());
                int loaded = 0;
                for (String uuidStr : root.keySet()) {
                    Optional<CompoundTag> tagOpt = root.getCompound(uuidStr);
                    if (tagOpt.isPresent()) {
                        try {
                            persistedPlayerData.put(UUID.fromString(uuidStr), tagOpt.get());
                            loaded++;
                        } catch (IllegalArgumentException ignored) {}
                    }
                }
                if (loaded > 0) {
                    NativeBridge.logInfo("[Persistence] Loaded " + loaded + " saved player persistent NBT record(s)");
                }
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[Persistence] Load warning: " + t);
        }
    }

    public void saveAllModPersistence() {
        try {
            Files.createDirectories(savedDataDir);
            if (savedDataStorage != null) {
                savedDataStorage.saveAndJoin();
            }
            RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) serverRegistryAccess(serverProxy);
            CompoundTag beRoot = new CompoundTag();
            Set<String> allDims = new LinkedHashSet<>();
            allDims.addAll(persistedBeTagsByDim.keySet());
            allDims.addAll(blockEntitiesByDim.keySet());
            for (String dim : allDims) {
                CompoundTag dimTag = new CompoundTag();
                Map<Long, CompoundTag> persisted = persistedBeTagsByDim.get(dim);
                if (persisted != null) {
                    for (var e : persisted.entrySet()) {
                        dimTag.put(Long.toString(e.getKey()), e.getValue().copy());
                    }
                }
                Map<Long, BlockEntity> live = blockEntitiesByDim.get(dim);
                if (live != null) {
                    for (var e : live.entrySet()) {
                        try {
                            BlockEntity be = e.getValue();
                            CompoundTag tag = be.saveWithFullMetadata(regAccess);
                            BlockState bs = be.getBlockState();
                            if (bs != null && !bs.isAir()) {
                                tag.putString("horizon_block_state", serializeBlockState(bs));
                            }
                            dimTag.put(Long.toString(e.getKey()), tag);
                        } catch (Throwable ignored) {}
                    }
                }
                if (!dimTag.isEmpty()) {
                    beRoot.put(dim, dimTag);
                }
            }
            NbtIo.writeCompressed(beRoot, savedDataDir.resolve("horizon-block-entities.nbt"));

            CompoundTag plRoot = new CompoundTag();
            for (var e : persistedPlayerData.entrySet()) {
                plRoot.put(e.getKey().toString(), e.getValue().copy());
            }
            for (var e : playersByUuid.entrySet()) {
                CompoundTag custom = capturePlayerPersistentData(e.getValue());
                if (custom != null && !custom.isEmpty()) {
                    plRoot.put(e.getKey().toString(), custom);
                    persistedPlayerData.put(e.getKey(), custom.copy());
                }
            }
            if (!plRoot.isEmpty()) {
                NbtIo.writeCompressed(plRoot, savedDataDir.resolve("horizon-player-data.nbt"));
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[Persistence] Save warning: " + t);
        }
    }

    private CompoundTag capturePlayerPersistentData(ServerPlayer player) {
        try {
            Method getter = player.getClass().getMethod("balm$getFabricBalmData");
            Object val = getter.invoke(player);
            if (val instanceof CompoundTag ct) return ct.copy();
        } catch (Throwable ignored) {}
        return null;
    }

    private void restorePlayerPersistentData(ServerPlayer player, UUID uuid) {
        CompoundTag saved = persistedPlayerData.get(uuid);
        if (saved == null || saved.isEmpty()) return;
        try {
            Method setter = player.getClass().getMethod("balm$setFabricBalmData", CompoundTag.class);
            setter.invoke(player, saved.copy());
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    public static <T> T allocateProxy(Class<T> clazz) {
        try {
            return (T) UNSAFE.allocateInstance(clazz);
        } catch (InstantiationException e) {
            throw new RuntimeException("Failed allocating hollowed proxy for " + clazz.getName(), e);
        }
    }

    private static Unsafe acquireUnsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot access sun.misc.Unsafe for hollowed MC proxy allocation", t);
        }
    }
}
