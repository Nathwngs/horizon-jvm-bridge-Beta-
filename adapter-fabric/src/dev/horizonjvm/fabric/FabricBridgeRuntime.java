package dev.horizonjvm.fabric;

import com.mojang.brigadier.CommandDispatcher;
import dev.horizonjvm.core.MiniJson;
import dev.horizonjvm.core.NativeBridge;
import dev.horizonjvm.hollow.AccessWidenerTable;
import dev.horizonjvm.hollow.HollowClassLoader;
import dev.horizonjvm.mixin.MixinEngine;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.Version;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Orchestrates Fabric 26.3 mod discovery, Jar-in-Jar extraction, AccessWidener loading,
 * Mixin inspection/routing, real MC 26.3 bootstrap, ModInitializer execution,
 * automatic Horizon content harvesting, and runtime Horizon hook dispatch.
 */
public final class FabricBridgeRuntime {
    private record DiscoveredMod(
        String id,
        String name,
        String version,
        String description,
        List<String> authors,
        Path jarPath,
        List<String> mainEntrypoints,
        List<String> clientEntrypoints,
        String accessWidener,
        List<String> mixinConfigs,
        Set<String> assetNamespaces,
        List<String> depends,
        boolean isFabricApiModule
    ) {}

    private final HollowClassLoader loader;
    private final MixinEngine mixinEngine;
    private final Mc263RuntimeDelegate mc;
    private final CommandDispatcher<CommandSourceStack> commandDispatcher;
    private final List<String> registeredCommandUsages;
    private static final class TrackedHandStack {
        final ServerPlayer player;
        final InteractionHand hand;
        final ItemStack stackRef;
        final long uuidHi;
        final long uuidLo;
        final String origId;
        final int origCount;
        final int origDamage;
        final String origPatch;
        int ticksRemaining;

        TrackedHandStack(
            ServerPlayer player, InteractionHand hand, ItemStack stackRef,
            long uuidHi, long uuidLo, String origId, int origCount, int origDamage, String origPatch
        ) {
            this.player = player;
            this.hand = hand;
            this.stackRef = stackRef;
            this.uuidHi = uuidHi;
            this.uuidLo = uuidLo;
            this.origId = origId;
            this.origCount = origCount;
            this.origDamage = origDamage;
            this.origPatch = origPatch;
            this.ticksRemaining = 2400; // track up to 2 minutes while a GUI/async callback may consume it
        }
    }

    private final Map<java.util.UUID, TrackedHandStack> trackedHandStacks = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<DiscoveredMod> loadedMods = new ArrayList<>();
    private final List<String> failedMods = new ArrayList<>();
    private final AutoContentHarvester.HarvestResult harvest;
    private final Object neoForgeSupport; // optional dev.horizonjvm.neoforge.NeoForgeBridgeSupport
    private final String summaryJson;

    private FabricBridgeRuntime(
        HollowClassLoader loader,
        MixinEngine mixinEngine,
        Mc263RuntimeDelegate mc,
        CommandDispatcher<CommandSourceStack> dispatcher,
        AutoContentHarvester.HarvestResult harvest,
        List<DiscoveredMod> loadedMods,
        List<String> failedMods,
        Object neoForgeSupport
    ) {
        this.loader = loader;
        this.mixinEngine = mixinEngine;
        this.mc = mc;
        this.commandDispatcher = dispatcher;
        this.registeredCommandUsages = collectCommandUsages(dispatcher);
        this.harvest = harvest;
        this.neoForgeSupport = neoForgeSupport;
        this.loadedMods.addAll(loadedMods);
        this.failedMods.addAll(failedMods);
        this.summaryJson = buildSummaryJson();
    }

    public static FabricBridgeRuntime bootstrap(
        HollowClassLoader loader,
        AccessWidenerTable awTable,
        MixinEngine mixinEngine,
        Path modsDir,
        Path stagingDir,
        Path jarsStoreDir
    ) throws Exception {
        Files.createDirectories(modsDir);
        Files.createDirectories(stagingDir);
        Files.createDirectories(jarsStoreDir);

        // Initialize dedicated live bridge log file at <game_dir>/logs/horizon-jvm-bridge.log
        Path gameDirGuess = stagingDir.getParent() != null ? stagingDir.getParent() : stagingDir;
        NativeBridge.initLogFile(gameDirGuess.resolve("logs").resolve("horizon-jvm-bridge.log"));
        NativeBridge.logInfo("Bootstrapping Fabric 26.3 Bridge (modsDir=" + modsDir + ")");

        Path nestedJarsDir = stagingDir.resolve("_nested_jars");
        Files.createDirectories(nestedJarsDir);

        // Phase A: Scan every .jar in modsDir (+ nested META-INF/jars/*.jar)
        List<Path> jarPaths = new ArrayList<>();
        try (var stream = Files.list(modsDir)) {
            stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                .sorted()
                .forEach(jarPaths::add);
        }

        // Phase A0: Optional Fabric API runtime jar (HORIZON_FABRIC_API) mounted behind adapter-fabric
        // so all 47 real Apache-2.0 Fabric API modules + transitive access wideners are available automatically!
        String fapiEnv = System.getenv("HORIZON_FABRIC_API");
        if (fapiEnv != null && !fapiEnv.isBlank()) {
            Path fapiPath = Path.of(fapiEnv);
            if (Files.isRegularFile(fapiPath)) {
                jarPaths.add(0, fapiPath);
            }
        }

        List<DiscoveredMod> discovered = new ArrayList<>();
        Map<String, AutoContentHarvester.ModJarInfo> harvestInfo = new LinkedHashMap<>();

        for (Path jarPath : jarPaths) {
            scanModJar(jarPath, nestedJarsDir, loader, awTable, mixinEngine, discovered, harvestInfo);
        }

        // Phase A2: Optional NeoForge 26.4.1 adapter discovery (META-INF/neoforge.mods.toml)
        Path configDir = gameDirGuess.resolve("config");
        Files.createDirectories(configDir);
        Object neoForgeSupport = tryCreateNeoForgeSupport(loader, gameDirGuess, configDir);
        if (neoForgeSupport != null) {
            invokeNeoForge(neoForgeSupport, "discoverMods",
                new Class<?>[] { Path.class, Path.class, Map.class },
                modsDir, nestedJarsDir, harvestInfo);
        }

        List<DiscoveredMod> orderedMods = topoSortMods(discovered);
        long realModCount = orderedMods.stream().filter(m -> !m.isFabricApiModule()).count();
        long fapiModuleCount = orderedMods.size() - realModCount;

        NativeBridge.logInfo(
            "Discovered " + realModCount + " Fabric mod(s) (+ " + fapiModuleCount + " Fabric API module(s)), "
                + awTable.ruleCount() + " AccessWidener rule(s), "
                + mixinEngine.report().routed().size() + " routed Mixin injection(s)"
        );

        // Phase B: Configure FabricLoader & boot REAL Minecraft 26.4.1 registries (unfrozen!)
        // Place config directory in `<game_dir>/config` (standard MC/Fabric layout) so players can edit mod configs directly.
        FabricLoader.Impl.INSTANCE.configurePaths(gameDirGuess, configDir, EnvType.CLIENT);
        for (DiscoveredMod m : orderedMods) {
            FabricLoader.Impl.INSTANCE.registerMod(toContainer(m));
        }

        // Always initialize FML environment before vanilla bootstrap when NeoForge patched MC is mounted
        if (neoForgeSupport != null) {
            invokeNeoForge(neoForgeSupport, "prepareEnvironment", new Class<?>[0]);
        }

        Mc263RuntimeDelegate mc = new Mc263RuntimeDelegate();
        mc.setMixinEngine(mixinEngine);
        mc.setSavedDataDir(stagingDir.resolve("saved_data"));
        mc.bootVanilla263();
        AutoContentHarvester.VanillaSnapshot baseline = AutoContentHarvester.captureVanillaSnapshot();

        // Phase C: Run every user mod's main ModInitializer in dependency order against REAL MC 26.3 registries!
        List<DiscoveredMod> succeeded = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (DiscoveredMod mod : orderedMods) {
            if (mod.isFabricApiModule()) continue;
            mc.setActiveModId(mod.id());
            boolean ok = true;
            for (String epClass : mod.mainEntrypoints()) {
                try {
                    Class<?> cls = loader.loadClass(epClass);
                    Object inst = cls.getDeclaredConstructor().newInstance();
                    if (inst instanceof ModInitializer init) {
                        init.onInitialize();
                        NativeBridge.logInfo("[FabricBootstrap] Initialized mod `" + mod.id() + "` (" + epClass + ")");
                    }
                } catch (Throwable t) {
                    ok = false;
                    Throwable root = t;
                    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                    String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
                    String msg = mod.id() + " (" + epClass + "): " + root.getClass().getSimpleName() + ": " + root.getMessage() + where;
                    failed.add(msg);
                    NativeBridge.logError("[FabricBootstrap] Failed initializing " + msg);
                }
            }
            if (ok) succeeded.add(mod);
        }
        mc.setActiveModId(null);

        // Phase C-NF: Run NeoForge 26.4.1 mods (@Mod + RegisterEvent + ModConfig + FMLCommonSetupEvent + NetworkRegistry)
        if (neoForgeSupport != null && Boolean.TRUE.equals(invokeNeoForge(neoForgeSupport, "hasMods", new Class<?>[0]))) {
            mc.setNeoForgeSupport(neoForgeSupport);
            invokeNeoForge(neoForgeSupport, "initializeCommon", new Class<?>[] { Mc263RuntimeDelegate.class }, mc);
            @SuppressWarnings("unchecked")
            List<String> nfFailed = (List<String>) invokeNeoForge(neoForgeSupport, "getFailedMods", new Class<?>[0]);
            if (nfFailed != null) failed.addAll(nfFailed);
        }

        List<Path> allDiscoveredJars = new ArrayList<>(orderedMods.stream().map(DiscoveredMod::jarPath).distinct().toList());
        if (neoForgeSupport != null) {
            @SuppressWarnings("unchecked")
            List<Path> nfJars = (List<Path>) invokeNeoForge(neoForgeSupport, "getModJars", new Class<?>[0]);
            if (nfJars != null) {
                for (Path p : nfJars) if (!allDiscoveredJars.contains(p)) allDiscoveredJars.add(p);
            }
        }
        mc.refreezeAllBuiltInRegistries(allDiscoveredJars);
        mc.loadModWorldgenFeatures(allDiscoveredJars);

        // Phase C2: Boot Hollowed-Out Real MC 26.4.1 Client Runtime + S2C/C2S Packet Loopback + ClientModInitializers!
        HollowClientRuntime clientRuntime = new HollowClientRuntime(mc);
        mc.setClientRuntime(clientRuntime);
        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.bindLoopbackSuppliers(mc::server, mc::getLastActivePlayer);
        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.setPostDeliverCallback(mc::flushAllDirtyVitalsToHorizon);
        clientRuntime.initialize(mc.getModTranslations());
        for (DiscoveredMod mod : succeeded) {
            for (String clientEp : mod.clientEntrypoints()) {
                clientRuntime.runClientEntrypoint(loader, mod.id(), clientEp);
            }
        }
        if (neoForgeSupport != null && Boolean.TRUE.equals(invokeNeoForge(neoForgeSupport, "hasMods", new Class<?>[0]))) {
            invokeNeoForge(neoForgeSupport, "initializeClient",
                new Class<?>[] { Mc263RuntimeDelegate.class, HollowClientRuntime.class },
                mc, clientRuntime);
        }
        clientRuntime.fireClientStarted();

        // Phase D: Run CommandRegistrationCallback + NeoForge RegisterCommandsEvent
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        net.minecraft.commands.CommandBuildContext buildCtx =
            net.minecraft.commands.CommandBuildContext.simple(net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        if (CommandRegistrationCallback.EVENT.hasListeners()) {
            try {
                CommandRegistrationCallback.EVENT.invoker().register(dispatcher, buildCtx, Commands.CommandSelection.ALL);
            } catch (Throwable t) {
                NativeBridge.logWarn("[FabricBootstrap] CommandRegistrationCallback error: " + t);
            }
        }
        if (neoForgeSupport != null && Boolean.TRUE.equals(invokeNeoForge(neoForgeSupport, "hasMods", new Class<?>[0]))) {
            invokeNeoForge(neoForgeSupport, "registerCommands",
                new Class<?>[] { CommandDispatcher.class, net.minecraft.commands.CommandBuildContext.class },
                dispatcher, buildCtx);
        }
        if (!dispatcher.getRoot().getChildren().isEmpty()) {
            NativeBridge.logInfo(
                "[BridgeBootstrap] Registered " + dispatcher.getRoot().getChildren().size() + " Brigadier root command(s): "
                    + dispatcher.getRoot().getChildren().stream().map(com.mojang.brigadier.tree.CommandNode::getName).toList()
            );
        }

        // Phase E: Auto-harvest ALL registered Blocks, Items, Menus, Effects, BlockEntities & jar assets!
        AutoContentHarvester.HarvestResult harvest = AutoContentHarvester.harvestAll(
            baseline,
            harvestInfo,
            stagingDir.resolve("packages"),
            jarsStoreDir
        );

        return new FabricBridgeRuntime(loader, mixinEngine, mc, dispatcher, harvest, succeeded, failed, neoForgeSupport);
    }

    private static Object tryCreateNeoForgeSupport(HollowClassLoader loader, Path gameDir, Path configDir) {
        try {
            Class<?> cls = loader.loadClass("dev.horizonjvm.neoforge.NeoForgeBridgeSupport");
            return cls.getConstructor(Path.class, Path.class, HollowClassLoader.class)
                .newInstance(gameDir, configDir, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeNeoForge(Object target, String method, Class<?>[] paramTypes, Object... args) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(method, paramTypes);
            return m.invoke(target, args);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[NeoForgeDispatch] " + method + " error: " + root);
            return null;
        }
    }

    private static List<String> collectCommandUsages(CommandDispatcher<CommandSourceStack> dispatcher) {
        List<String> usages = new ArrayList<>();
        if (dispatcher == null) return usages;
        for (var node : dispatcher.getRoot().getChildren()) {
            String root = node.getName();
            if (root == null || root.isBlank()) continue;
            if (node.getCommand() != null || node.getChildren().isEmpty()) {
                usages.add(root);
            }
            if (!node.getChildren().isEmpty()) {
                usages.add(root + " <args:text>");
            }
        }
        return usages;
    }

    private static void scanModJar(
        Path jarPath,
        Path nestedJarsDir,
        HollowClassLoader loader,
        AccessWidenerTable awTable,
        MixinEngine mixinEngine,
        List<DiscoveredMod> discovered,
        Map<String, AutoContentHarvester.ModJarInfo> harvestInfo
    ) throws IOException {
        loader.addJar(jarPath);
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            // Collect asset/data namespaces present in jar
            Set<String> assetNamespaces = new LinkedHashSet<>();
            List<JarEntry> nestedJars = new ArrayList<>();
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("assets/") || name.startsWith("data/")) {
                    String[] parts = name.split("/");
                    if (parts.length >= 3 && !parts[1].isEmpty()) {
                        assetNamespaces.add(parts[1]);
                    }
                } else if (name.startsWith("META-INF/jars/") && name.endsWith(".jar") && !e.isDirectory()) {
                    nestedJars.add(e);
                }
            }

            // Extract Jar-in-Jar dependencies automatically
            for (JarEntry nested : nestedJars) {
                String fileName = Path.of(nested.getName()).getFileName().toString();
                Path extracted = nestedJarsDir.resolve(fileName);
                try (InputStream in = jar.getInputStream(nested)) {
                    Files.write(extracted, in.readAllBytes());
                }
                scanModJar(extracted, nestedJarsDir, loader, awTable, mixinEngine, discovered, harvestInfo);
            }

            JarEntry fmjEntry = jar.getJarEntry("fabric.mod.json");
            if (fmjEntry == null) return;

            String jsonText;
            try (InputStream in = jar.getInputStream(fmjEntry)) {
                jsonText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Map<String, Object> fmj = MiniJson.parseObject(jsonText);
            String id = MiniJson.str(fmj, "id", "");
            if (id.isEmpty()) return;
            String name = MiniJson.str(fmj, "name", id);
            String version = MiniJson.str(fmj, "version", "1.0.0");
            String desc = MiniJson.str(fmj, "description", "");

            List<String> authors = new ArrayList<>();
            List<Object> rawAuthors = MiniJson.arr(fmj, "authors");
            if (rawAuthors != null) {
                for (Object a : rawAuthors) {
                    if (a instanceof String s) authors.add(s);
                    else if (a instanceof Map<?, ?> m && m.get("name") instanceof String s) authors.add(s);
                }
            }

            List<String> mainEps = new ArrayList<>();
            List<String> clientEps = new ArrayList<>();
            Map<String, Object> entrypoints = MiniJson.obj(fmj, "entrypoints");
            if (entrypoints != null) {
                extractEntrypoints(MiniJson.arr(entrypoints, "main"), mainEps);
                extractEntrypoints(MiniJson.arr(entrypoints, "client"), clientEps);
            }

            String awPath = MiniJson.str(fmj, "accessWidener", null);
            if (awPath != null && !awPath.isBlank()) {
                JarEntry awEntry = jar.getJarEntry(awPath);
                if (awEntry != null) {
                    try (InputStream in = jar.getInputStream(awEntry)) {
                        awTable.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }

            boolean isFabricApi = "fabric-api".equals(id) || "fabric".equals(id) || id.startsWith("fabric-");

            List<String> depends = new ArrayList<>();
            Map<String, Object> rawDepends = MiniJson.obj(fmj, "depends");
            if (rawDepends != null) {
                depends.addAll(rawDepends.keySet());
            }

            List<String> mixins = new ArrayList<>();
            if (!isFabricApi) {
                List<Object> rawMixins = MiniJson.arr(fmj, "mixins");
                if (rawMixins != null) {
                    for (Object mx : rawMixins) {
                        String cfg = null;
                        if (mx instanceof String s) cfg = s;
                        else if (mx instanceof Map<?, ?> m && m.get("config") instanceof String s) cfg = s;
                        if (cfg != null && !cfg.isBlank()) {
                            mixins.add(cfg);
                            mixinEngine.scanJarMixinConfig(id, jar, cfg);
                        }
                    }
                }
            }

            DiscoveredMod mod = new DiscoveredMod(
                id, name, version, desc, authors, jarPath, mainEps, clientEps, awPath, mixins, assetNamespaces, depends, isFabricApi
            );
            discovered.add(mod);
            if (!isFabricApi || "fabric-convention-tags-v2".equals(id)) {
                harvestInfo.put(id, new AutoContentHarvester.ModJarInfo(id, name, version, desc, jarPath, assetNamespaces));
            }
        }
    }

    private static List<DiscoveredMod> topoSortMods(List<DiscoveredMod> mods) {
        Map<String, DiscoveredMod> byId = new LinkedHashMap<>();
        for (DiscoveredMod m : mods) byId.putIfAbsent(m.id(), m);
        List<DiscoveredMod> result = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        Set<String> visiting = new LinkedHashSet<>();
        for (DiscoveredMod m : mods) {
            topoVisit(m, byId, visited, visiting, result);
        }
        return result;
    }

    private static void topoVisit(
        DiscoveredMod mod,
        Map<String, DiscoveredMod> byId,
        Set<String> visited,
        Set<String> visiting,
        List<DiscoveredMod> out
    ) {
        if (visited.contains(mod.id()) || visiting.contains(mod.id())) return;
        visiting.add(mod.id());
        for (String dep : mod.depends()) {
            DiscoveredMod depMod = byId.get(dep);
            if (depMod != null) {
                topoVisit(depMod, byId, visited, visiting, out);
            }
        }
        visiting.remove(mod.id());
        visited.add(mod.id());
        out.add(mod);
    }

    private static void extractEntrypoints(List<Object> raw, List<String> out) {
        if (raw == null) return;
        for (Object o : raw) {
            if (o instanceof String s) out.add(s);
            else if (o instanceof Map<?, ?> m && m.get("value") instanceof String s) out.add(s);
        }
    }

    private static ModContainer toContainer(DiscoveredMod mod) {
        ModMetadata meta = new ModMetadata() {
            @Override public String getId() { return mod.id(); }
            @Override public Version getVersion() { return Version.parse(mod.version()); }
            @Override public String getName() { return mod.name(); }
            @Override public String getDescription() { return mod.description(); }
            @Override public Collection<String> getAuthors() { return mod.authors(); }
        };
        return new ModContainer() {
            @Override public ModMetadata getMetadata() { return meta; }
            @Override public List<Path> getRootPaths() { return List.of(mod.jarPath()); }
        };
    }

    public String getSummaryJson() {
        return summaryJson;
    }

    public String getSubscribedHooksCsv() {
        Set<String> hooks = new LinkedHashSet<>();
        if (ServerLifecycleEvents.SERVER_STARTING.hasListeners()) hooks.add("server_starting");
        if (ServerLifecycleEvents.SERVER_STARTED.hasListeners()) hooks.add("server_started");
        if (ServerLifecycleEvents.SERVER_STOPPING.hasListeners()) hooks.add("server_stopping");
        if (ServerLifecycleEvents.SERVER_STOPPED.hasListeners()) hooks.add("server_stopped");
        if (ServerTickEvents.START_SERVER_TICK.hasListeners() || ServerTickEvents.END_SERVER_TICK.hasListeners()) {
            hooks.add("server_tick");
        }
        if (ServerMessageEvents.ALLOW_CHAT_MESSAGE.hasListeners() || ServerMessageEvents.CHAT_MESSAGE.hasListeners()) {
            hooks.add("server_chat");
        }
        if (PlayerBlockBreakEvents.BEFORE.hasListeners() || PlayerBlockBreakEvents.AFTER.hasListeners()) {
            hooks.add("break_block");
        }
        if (UseBlockCallback.EVENT.hasListeners() || AttackBlockCallback.EVENT.hasListeners()) {
            hooks.add("right_click_block");
        }
        if (UseItemCallback.EVENT.hasListeners()) {
            hooks.add("right_click_item");
        }
        if (ServerLivingEntityEvents.ALLOW_DEATH.hasListeners() || ServerLivingEntityEvents.AFTER_DEATH.hasListeners()) {
            hooks.add("living_death");
        }
        if (ServerPlayConnectionEvents.JOIN.hasListeners()) hooks.add("player_logged_in");
        if (ServerPlayConnectionEvents.DISCONNECT.hasListeners()) hooks.add("player_logged_out");
        if (!registeredCommandUsages.isEmpty()) {
            hooks.add("register_commands");
            hooks.add("run_mod_command");
        }
        // Whenever any mod registered blocks, items, or menus, subscribe core gameplay hooks
        // so Java Block/Item overrides (setPlacedBy, useWithoutItem, playerWillDestroy, Item.use)
        // and interactive menus work generically for every mod!
        if (!harvest.harvestedBlocks().isEmpty() || !harvest.harvestedItems().isEmpty() || !harvest.harvestedMenus().isEmpty()) {
            hooks.add("server_started");
            hooks.add("server_stopping");
            hooks.add("server_tick");
            hooks.add("server_chat");
            hooks.add("break_block");
            hooks.add("right_click_block");
            hooks.add("right_click_item");
            hooks.add("living_death");
            hooks.add("menu_clicked");
            hooks.add("menu_closed");
        }
        for (MixinEngine.RoutedInjection ri : mixinEngine.report().routed()) {
            hooks.add(ri.horizonHook());
        }
        return String.join(",", hooks);
    }

    // ---- Runtime Hook Dispatchers (invoked synchronously by Rust horizon-mod-jvm) ----

    private long tickCounter = 0L;

    public void onServerLifecycle(String phase, boolean dedicated) {
        MinecraftServer server = mc.server();
        try {
            switch (phase) {
                case "starting" -> {
                    mc.beginWorldSession();
                    ServerLifecycleEvents.SERVER_STARTING.invoker().onServerStarting(server);
                }
                case "started" -> {
                    mc.beginWorldSession();
                    ServerLifecycleEvents.SERVER_STARTED.invoker().onServerStarted(server);
                }
                case "stopping" -> {
                    mc.saveAllModPersistence();
                    ServerLifecycleEvents.SERVER_STOPPING.invoker().onServerStopping(server);
                }
                case "stopped" -> {
                    mc.saveAllModPersistence();
                    ServerLifecycleEvents.SERVER_STOPPED.invoker().onServerStopped(server);
                    mc.endWorldSession();
                }
                default -> {}
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[Lifecycle] " + phase + " listener warning: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    public void onServerTick(boolean post) {
        MinecraftServer server = mc.server();
        if (!post) {
            mc.advanceWorldTime();
            if ((tickCounter & 3L) == 0L) {
                mc.syncAllOnlinePlayersVitals();
            }
            mc.tickAllPlayerCooldowns();
            mc.flushDirtyInventoriesToHorizon();
            net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.drainPendingClientPackets();
            mc.flushAllDirtyVitalsToHorizon();
            syncTrackedHandStacks();
            mc.tickBlockEntitiesAndEntityInside();
            mc.flushAllDirtyVitalsToHorizon();
            ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(server);
            if (neoForgeSupport != null) {
                invokeNeoForge(neoForgeSupport, "fireServerTickPre", new Class<?>[] { MinecraftServer.class }, server);
            }
        } else {
            ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server);
            if (neoForgeSupport != null) {
                invokeNeoForge(neoForgeSupport, "fireServerTickPost", new Class<?>[] { MinecraftServer.class }, server);
            }
            if (++tickCounter % 1200L == 0L) {
                mc.saveAllModPersistence();
            }
        }
    }

    private void syncTrackedHandStacks() {
        if (trackedHandStacks.isEmpty()) return;
        for (var it = trackedHandStacks.entrySet().iterator(); it.hasNext(); ) {
            TrackedHandStack th = it.next().getValue();
            if (--th.ticksRemaining <= 0) {
                it.remove();
                continue;
            }
            ItemStack cur = th.stackRef;
            // Also check if the player's hand slot itself was replaced
            try {
                ItemStack inHand = th.player.getItemInHand(th.hand);
                if (inHand != null && inHand != th.stackRef) {
                    cur = inHand;
                }
            } catch (Throwable ignored) {}
            if (hasStackChanged(cur, th.origId, th.origCount, th.origDamage, th.origPatch)) {
                it.remove();
                String curId = cur == null || cur.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(cur.getItem()).toString();
                int curCount = cur == null || cur.isEmpty() ? 0 : cur.getCount();
                int curDmg = 0;
                if (cur != null && !cur.isEmpty()) {
                    try { curDmg = cur.getDamageValue(); } catch (Throwable ignored) {}
                }
                String curPatch = mc.encodeItemStackPatch(cur);
                boolean curGlint = mc.isItemFoil(cur);
                NativeBridge.setHandItem(
                    th.uuidHi, th.uuidLo,
                    th.hand == InteractionHand.OFF_HAND ? 1 : 0,
                    curId, curCount, curDmg, curPatch, curGlint
                );
            }
        }
    }

    private boolean hasStackChanged(ItemStack cur, String origId, int origCount, int origDamage, String origPatch) {
        if (cur == null || cur.isEmpty()) {
            return origCount > 0 && origId != null && !origId.isBlank() && !"minecraft:air".equals(origId);
        }
        String curId = BuiltInRegistries.ITEM.getKey(cur.getItem()).toString();
        if (!curId.equals(origId)) return true;
        if (cur.getCount() != origCount) return true;
        int curDmg = 0;
        try { curDmg = cur.getDamageValue(); } catch (Throwable ignored) {}
        if (curDmg != origDamage) return true;
        String curPatch = mc.encodeItemStackPatch(cur);
        return !curPatch.equals(origPatch != null ? origPatch : "");
    }

    public boolean onServerChat(int playerId, long uuidHi, long uuidLo, String username, String rawText) {
        if (mc.tryHandlePendingRename(uuidHi, uuidLo, rawText)) {
            return true;
        }
        if (!ServerMessageEvents.ALLOW_CHAT_MESSAGE.hasListeners() && !ServerMessageEvents.CHAT_MESSAGE.hasListeners()) {
            return false;
        }
        ServerPlayer player = mc.playerFor("minecraft:overworld", playerId, uuidHi, uuidLo, username);
        PlayerChatMessage msg = PlayerChatMessage.system(rawText != null ? rawText : "");
        boolean allowed = ServerMessageEvents.ALLOW_CHAT_MESSAGE.invoker().allowChatMessage(msg, player, null);
        if (!allowed) return true; // cancel in Horizon
        ServerMessageEvents.CHAT_MESSAGE.invoker().onChatMessage(msg, player, null);
        return false;
    }

    public void onPlaceBlock(
        String dimension, int x, int y, int z, String stateSpec, String itemId,
        int playerId, long uuidHi, long uuidLo
    ) {
        NativeBridge.logEvent("onPlaceBlock " + stateSpec + " at (" + x + "," + y + "," + z + ") item=" + itemId);
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = mc.parseBlockState(stateSpec);
        Block block = state.getBlock();
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
        if ("minecraft".equals(blockId.getNamespace())) return;

        try {
            if (block instanceof EntityBlock eb) {
                BlockEntity be = eb.newBlockEntity(pos, state);
                if (be != null) {
                    be.setLevel(level);
                    level.setBlockEntity(be);
                }
            }
            ItemStack stack = mc.itemStackForId(itemId != null && !itemId.isBlank() ? itemId : blockId.toString(), 1);
            block.setPlacedBy(level, pos, state, player, stack);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[PlaceBlock] " + blockId + ".setPlacedBy warning: " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        }
    }

    public boolean onBreakBlock(
        String dimension, int x, int y, int z, String stateSpec,
        int playerId, long uuidHi, long uuidLo
    ) {
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = mc.parseBlockState(stateSpec);
        BlockEntity be = level.getBlockEntity(pos);
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        boolean isModBlock = !"minecraft".equals(blockId.getNamespace());
        if (isModBlock) {
            NativeBridge.logEvent("onBreakBlock " + stateSpec + " at (" + x + "," + y + "," + z + ")");
        }

        if (PlayerBlockBreakEvents.BEFORE.hasListeners()) {
            boolean allow = PlayerBlockBreakEvents.BEFORE.invoker().beforeBlockBreak(level, player, pos, state, be);
            if (!allow) {
                PlayerBlockBreakEvents.CANCELED.invoker().onBlockBreakCanceled(level, player, pos, state, be);
                return true; // cancel
            }
        }
        if (neoForgeSupport != null) {
            Object canceled = invokeNeoForge(neoForgeSupport, "fireBlockBreak",
                new Class<?>[] { ServerLevel.class, BlockPos.class, BlockState.class, ServerPlayer.class },
                level, pos, state, player);
            if (Boolean.TRUE.equals(canceled)) return true;
        }
        if (isModBlock) {
            try {
                state.getBlock().playerWillDestroy(level, pos, state, player);
            } catch (Throwable t) {
                NativeBridge.logWarn("[BreakBlock] " + blockId + ".playerWillDestroy warning: " + t);
            }
            if (be != null) {
                try {
                    be.preRemoveSideEffects(pos, state);
                    be.setRemoved();
                } catch (Throwable t) {
                    NativeBridge.logWarn("[BreakBlock] " + blockId + ".preRemoveSideEffects warning: " + t);
                }
            }
            // Universally clear the partner half of any 2-block-tall mod block (e.g. Waystones, doors, tall blocks)
            if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
                DoubleBlockHalf half = state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF);
                BlockPos partnerPos = (half == DoubleBlockHalf.LOWER) ? pos.above() : pos.below();
                BlockState partner = level.getBlockState(partnerPos);
                if (partner.is(state.getBlock())
                    && partner.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    && partner.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) != half) {
                    BlockEntity partnerBe = level.getBlockEntity(partnerPos);
                    if (partnerBe != null) {
                        try {
                            partnerBe.preRemoveSideEffects(partnerPos, partner);
                            partnerBe.setRemoved();
                        } catch (Throwable ignored) {}
                    }
                    level.setBlock(partnerPos, Blocks.AIR.defaultBlockState(), 35);
                    mc.removeBlockEntity(dimension, partnerPos);
                }
            }
            mc.removeBlockEntity(dimension, pos);
        }
        if (PlayerBlockBreakEvents.AFTER.hasListeners()) {
            PlayerBlockBreakEvents.AFTER.invoker().afterBlockBreak(level, player, pos, state, be);
        }
        return false;
    }

    public String onUseBlock(
        String dimension, int x, int y, int z, int faceOrdinal, String stateSpec,
        int handOrdinal, int playerId, long uuidHi, long uuidLo
    ) {
        String json = onUseBlockEx(dimension, x, y, z, faceOrdinal, stateSpec, 1, 0, "", handOrdinal, playerId, uuidHi, uuidLo);
        try {
            Map<String, Object> obj = MiniJson.parseObject(json);
            return MiniJson.str(obj, "result", "PASS");
        } catch (Throwable ignored) {
            return "PASS";
        }
    }

    public String onUseBlockEx(
        String dimension, int x, int y, int z, int faceOrdinal,
        String itemId, int count, int damage, String patchSnbt,
        int handOrdinal, int playerId, long uuidHi, long uuidLo
    ) {
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        BlockPos pos = new BlockPos(x, y, z);
        Direction[] dirs = Direction.values();
        Direction face = (faceOrdinal >= 0 && faceOrdinal < dirs.length) ? dirs[faceOrdinal] : Direction.UP;
        boolean sneaking = (handOrdinal & 2) != 0;
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        try {
            player.setShiftKeyDown(sneaking);
        } catch (Throwable ignored) {}
        mc.alignPlayerSelectedHotbarSlot(player, hand, itemId, Math.max(0, count), patchSnbt);
        BlockHitResult hit = new BlockHitResult(new Vec3(x + 0.5, y + 0.5, z + 0.5), face, pos, false);

        ItemStack held = (patchSnbt != null && !patchSnbt.isBlank()) || damage > 0
            ? mc.decodeItemStack(itemId, Math.max(0, count), damage, patchSnbt)
            : (count > 0 && itemId != null && !itemId.isBlank() ? mc.resolvePlayerItemStack(player, itemId, count) : ItemStack.EMPTY);
        String origId = held.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
        int origCount = held.isEmpty() ? 0 : held.getCount();
        int origDmg = 0;
        if (!held.isEmpty()) {
            try { origDmg = held.getDamageValue(); } catch (Throwable ignored) {}
        }
        String origPatch = mc.encodeItemStackPatch(held);

        try {
            player.setItemInHand(hand, held);
        } catch (Throwable ignored) {}

        String resultStr = "PASS";
        if (UseBlockCallback.EVENT.hasListeners()) {
            InteractionResult cbRes = UseBlockCallback.EVENT.invoker().interact(player, level, hand, hit);
            if (cbRes != null && cbRes != InteractionResult.PASS) {
                resultStr = classifyInteractionResult(cbRes);
                return buildUseResultJson(resultStr, player, hand, held, origId, origCount, origDmg, origPatch);
            }
        }
        if (neoForgeSupport != null) {
            Object nfRes = invokeNeoForge(neoForgeSupport, "fireRightClickBlock",
                new Class<?>[] { ServerPlayer.class, InteractionHand.class, BlockPos.class, BlockHitResult.class },
                player, hand, pos, hit);
            if (nfRes instanceof InteractionResult r && r != InteractionResult.PASS) {
                return buildUseResultJson(classifyInteractionResult(r), player, hand, held, origId, origCount, origDmg, origPatch);
            }
        }

        BlockState state = level.getBlockState(pos);
        // For 2-block-tall mod blocks whose primary BlockEntity lives on the LOWER half,
        // redirect clicks on the UPPER half cleanly if UPPER has no BlockEntity but LOWER does.
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
            && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER
            && level.getBlockEntity(pos) == null) {
            BlockPos lowerPos = pos.below();
            BlockState lowerState = level.getBlockState(lowerPos);
            if (lowerState.is(state.getBlock()) && level.getBlockEntity(lowerPos) != null) {
                pos = lowerPos;
                state = lowerState;
                hit = new BlockHitResult(new Vec3(lowerPos.getX() + 0.5, lowerPos.getY() + 0.5, lowerPos.getZ() + 0.5), face, lowerPos, false);
            }
        }
        Block block = state.getBlock();
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
        boolean isModBlock = !"minecraft".equals(blockId.getNamespace());
        boolean isModItem = !held.isEmpty() && !BuiltInRegistries.ITEM.getKey(held.getItem()).getNamespace().equals("minecraft");

        if (isModBlock || isModItem) {
            NativeBridge.logEvent("onUseBlock block=" + blockId + " held=" + (held.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(held.getItem())) + " at (" + x + "," + y + "," + z + ")");
            try {
                boolean bypassBlock = sneaking && !held.isEmpty();
                if (isModBlock && !bypassBlock) {
                    if (block instanceof EntityBlock eb && level.getBlockEntity(pos) == null) {
                        BlockEntity be = eb.newBlockEntity(pos, state);
                        if (be != null) {
                            be.setLevel(level);
                            level.setBlockEntity(be);
                        }
                    }
                    InteractionResult r = held.isEmpty()
                        ? state.useWithoutItem(level, player, hit)
                        : state.useItemOn(held, level, player, hand, hit);
                    if (r instanceof InteractionResult.TryEmptyHandInteraction) {
                        if (!held.isEmpty()) {
                            r = state.useWithoutItem(level, player, hit);
                        }
                    }
                    if (r != null && r != InteractionResult.PASS) {
                        resultStr = classifyInteractionResult(r);
                        return buildUseResultJson(resultStr, player, hand, held, origId, origCount, origDmg, origPatch);
                    }
                }
                if (isModItem && !(held.getItem() instanceof BlockItem)) {
                    InteractionResult itemRes = held.useOn(new UseOnContext(player, hand, hit));
                    if (itemRes != null && itemRes != InteractionResult.PASS) {
                        resultStr = classifyInteractionResult(itemRes);
                        return buildUseResultJson(resultStr, player, hand, held, origId, origCount, origDmg, origPatch);
                    }
                }
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
                NativeBridge.logWarn("[UseBlock] " + blockId + " interaction warning: " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            }
        }
        return buildUseResultJson(resultStr, player, hand, held, origId, origCount, origDmg, origPatch);
    }

    private String buildUseResultJson(
        String resultStr, ServerPlayer player, InteractionHand hand, ItemStack originalRef,
        String origId, int origCount, int origDmg, String origPatch
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", resultStr);
        ItemStack after = originalRef;
        try {
            ItemStack inHand = player.getItemInHand(hand);
            if (inHand != null && inHand != originalRef) {
                after = inHand;
            }
        } catch (Throwable ignored) {}
        boolean changed = hasStackChanged(after, origId, origCount, origDmg, origPatch);
        out.put("handChanged", changed);
        if (changed) {
            out.put("hand", mc.encodeItemStackMetaMap(after));
        }
        mc.flushDirtyVitalsToHorizon(player);
        return MiniJson.stringify(out);
    }

    public String onUseItem(
        String dimension, int handOrdinal, String itemId, int count,
        int playerId, long uuidHi, long uuidLo
    ) {
        String json = onUseItemEx(dimension, handOrdinal, itemId, count, 0, "", playerId, uuidHi, uuidLo);
        try {
            Map<String, Object> obj = MiniJson.parseObject(json);
            return MiniJson.str(obj, "result", "PASS");
        } catch (Throwable ignored) {
            return "PASS";
        }
    }

    public String onUseItemEx(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) {
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        boolean sneaking = (handOrdinal & 2) != 0;
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        try {
            player.setShiftKeyDown(sneaking);
        } catch (Throwable ignored) {}
        mc.alignPlayerSelectedHotbarSlot(player, hand, itemId, Math.max(1, count), patchSnbt);
        ItemStack held = (patchSnbt != null && !patchSnbt.isBlank()) || damage > 0
            ? mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt)
            : mc.resolvePlayerItemStack(player, itemId, Math.max(1, count));
        String origId = held.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
        int origCount = held.isEmpty() ? 0 : held.getCount();
        int origDmg = 0;
        if (!held.isEmpty()) {
            try { origDmg = held.getDamageValue(); } catch (Throwable ignored) {}
        }
        String origPatch = mc.encodeItemStackPatch(held);

        try {
            player.setItemInHand(hand, held);
        } catch (Throwable ignored) {}

        if (UseItemCallback.EVENT.hasListeners()) {
            InteractionResult res = UseItemCallback.EVENT.invoker().interact(player, level, hand);
            if (res != null && res != InteractionResult.PASS) {
                return buildUseResultJson(classifyInteractionResult(res), player, hand, held, origId, origCount, origDmg, origPatch);
            }
        }
        if (neoForgeSupport != null) {
            Object nfRes = invokeNeoForge(neoForgeSupport, "fireRightClickItem",
                new Class<?>[] { ServerPlayer.class, InteractionHand.class },
                player, hand);
            if (nfRes instanceof InteractionResult r && r != InteractionResult.PASS) {
                return buildUseResultJson(classifyInteractionResult(r), player, hand, held, origId, origCount, origDmg, origPatch);
            }
        }
        if (itemId != null && !itemId.isBlank() && !itemId.startsWith("minecraft:") && !held.isEmpty()) {
            NativeBridge.logEvent("onUseItem " + itemId + " (count=" + count + ")");
            try {
                Item item = held.getItem();
                InteractionResult r = item.use(level, player, hand);
                if (r != null && r != InteractionResult.PASS) {
                    int duration = item.getUseDuration(held, player);
                    // In headless/mock CLI tests (outside Horizon's native hold-to-use engine), run finishUsingItem immediately
                    if (duration > 0 && !NativeBridge.isNativeConnected()) {
                        Mc263RuntimeDelegate.setLivingUsingState(player, hand, held, 1);
                        ItemStack resStack = item.finishUsingItem(held, level, player);
                        if (resStack != null && resStack != held) {
                            player.setItemInHand(hand, resStack);
                        }
                    }
                    return buildUseResultJson(classifyInteractionResult(r), player, hand, held, origId, origCount, origDmg, origPatch);
                }
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
                NativeBridge.logWarn("[UseItem] " + itemId + ".use warning: " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            }
        }
        return buildUseResultJson("PASS", player, hand, held, origId, origCount, origDmg, origPatch);
    }

    public int getItemUseDuration(String itemId, int count, int damage, String patchSnbt) {
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) return 0;
        try {
            ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
            if (stack.isEmpty()) return 0;
            ServerPlayer sp = mc.getLastActivePlayer();
            return Math.max(0, stack.getItem().getUseDuration(stack, sp));
        } catch (Throwable t) {
            return 0;
        }
    }

    public int getItemUseAnimation(String itemId, int count, int damage, String patchSnbt) {
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) return 0;
        try {
            ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
            if (stack.isEmpty()) return 0;
            ItemUseAnimation anim = stack.getItem().getUseAnimation(stack);
            return anim != null ? anim.getId() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    public String onItemUseStart(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cancel", false);
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) {
            return MiniJson.stringify(out);
        }
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        mc.syncEntityPos(player);
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        boolean sneaking = (handOrdinal & 2) != 0;
        try {
            player.setShiftKeyDown(sneaking);
        } catch (Throwable ignored) {}

        ItemStack held = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
        if (held.isEmpty()) return MiniJson.stringify(out);

        String origId = BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
        int origCount = held.getCount();
        int origDmg = 0;
        try { origDmg = held.getDamageValue(); } catch (Throwable ignored) {}
        String origPatch = mc.encodeItemStackPatch(held);

        // Clear any stale using state before invoking real Item.use (which checks !player.isUsingItem())
        Mc263RuntimeDelegate.setLivingUsingState(player, hand, ItemStack.EMPTY, 0);
        try {
            player.setItemInHand(hand, held);
            InteractionResult r = held.getItem().use(level, player, hand);
            NativeBridge.logEvent("onItemUseStart " + itemId + " -> " + classifyInteractionResult(r));
            if (r == null || r == InteractionResult.PASS || r instanceof InteractionResult.Fail) {
                out.put("cancel", true);
            } else {
                int dur = held.getItem().getUseDuration(held, player);
                if (dur > 0) {
                    out.put("duration", dur);
                    Mc263RuntimeDelegate.setLivingUsingState(player, hand, held, dur);
                }
            }
            ItemStack after = player.getItemInHand(hand);
            if (after == null) after = held;
            if (hasStackChanged(after, origId, origCount, origDmg, origPatch)) {
                out.put("handChanged", true);
                out.put("hand", mc.encodeItemStackMetaMap(after));
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[UseItemStart] " + itemId + " warning: " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        mc.flushDirtyVitalsToHorizon(player);
        return MiniJson.stringify(out);
    }

    public void onItemUseTick(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int remaining, int playerId, long uuidHi, long uuidLo,
        double px, double py, double pz, float yaw, float pitch
    ) {
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) return;
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        mc.syncEntityPos(player);
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
        if (stack.isEmpty()) return;

        mc.syncEntityPose(player, dimension, px, py, pz, yaw, pitch);
        String origId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        int origCount = stack.getCount();
        int origDmg = 0;
        try { origDmg = stack.getDamageValue(); } catch (Throwable ignored) {}
        String origPatch = mc.encodeItemStackPatch(stack);

        Mc263RuntimeDelegate.setLivingUsingState(player, hand, stack, remaining);
        // Snapshot other online players' active useItem references + patches so cooperative 2-player items
        // (e.g. TwinboundFeather calling becomeBesties + stopUsingItem) sync mutations back to BOTH players!
        Map<ServerPlayer, ItemStack> otherUseStacks = null;
        Map<ServerPlayer, String> otherUseBefore = null;
        Map<ServerPlayer, Integer> otherUseHands = null;
        List<ServerPlayer> allOnline = mc.onlinePlayers();
        if (allOnline.size() > 1) {
            otherUseStacks = new java.util.IdentityHashMap<>();
            otherUseBefore = new java.util.IdentityHashMap<>();
            otherUseHands = new java.util.IdentityHashMap<>();
            for (ServerPlayer other : allOnline) {
                if (other == player) continue;
                ItemStack oUse = other.getUseItem();
                if (oUse != null && !oUse.isEmpty()) {
                    otherUseStacks.put(other, oUse);
                    otherUseBefore.put(other, mc.encodeItemStackPatch(oUse));
                    otherUseHands.put(other, other.getUsedItemHand() == InteractionHand.OFF_HAND ? 1 : 0);
                }
            }
        }
        try {
            stack.getItem().onUseTick(level, player, stack, remaining);
        } catch (Throwable t) {
            NativeBridge.logWarn("[UseItemTick/Server] " + itemId + " warning: " + t.getMessage());
        }
        // If server-side onUseTick mutated the held stack (e.g. TwinboundFeather linking components),
        // push the updated stack back to Horizon immediately!
        if (hasStackChanged(stack, origId, origCount, origDmg, origPatch)) {
            String curId = stack.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            int curCount = stack.isEmpty() ? 0 : stack.getCount();
            int curDmg = 0;
            if (!stack.isEmpty()) {
                try { curDmg = stack.getDamageValue(); } catch (Throwable ignored) {}
            }
            NativeBridge.setHandItem(
                uuidHi, uuidLo, handOrdinal & 1,
                curId, curCount, curDmg, mc.encodeItemStackPatch(stack), mc.isItemFoil(stack)
            );
        }
        if (otherUseStacks != null) {
            for (var entry : otherUseStacks.entrySet()) {
                ServerPlayer other = entry.getKey();
                ItemStack oUse = entry.getValue();
                if (oUse == null || oUse.isEmpty()) continue;
                String afterPatch = mc.encodeItemStackPatch(oUse);
                if (!afterPatch.equals(otherUseBefore.get(other))) {
                    java.util.UUID oUuid = mc.entityGetUuid(other);
                    int oHand = otherUseHands.getOrDefault(other, 0);
                    int oDmg = 0;
                    try { oDmg = oUse.getDamageValue(); } catch (Throwable ignored) {}
                    String oId = BuiltInRegistries.ITEM.getKey(oUse.getItem()).toString();
                    NativeBridge.setHandItem(
                        oUuid.getMostSignificantBits(), oUuid.getLeastSignificantBits(), oHand,
                        oId, oUse.getCount(), oDmg, afterPatch, mc.isItemFoil(oUse)
                    );
                }
            }
        }

        // Also execute authentic client-side Item.onUseTick so mods' own particle effects
        // (ScrollItemBase, WarpStoneItem, etc.) spawn natively through hollowed ClientLevel.doAddParticle!
        HollowClientRuntime crt = mc.clientRuntime();
        if (crt != null && crt.clientLevel() != null && crt.localPlayer() != null) {
            crt.syncLocalPlayerPose(dimension, px, py, pz, yaw, pitch, hand, stack, remaining);
            try {
                stack.getItem().onUseTick(crt.clientLevel(), crt.localPlayer(), stack, remaining);
            } catch (Throwable t) {
                NativeBridge.logWarn("[UseItemTick/Client] " + itemId + " warning: " + t.getMessage());
            }
        }
    }

    public String onItemReleaseUsing(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int timeLeft, int playerId, long uuidHi, long uuidLo
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("used", false);
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) {
            return MiniJson.stringify(out);
        }
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        mc.syncEntityPos(player);
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
        if (stack.isEmpty()) return MiniJson.stringify(out);

        String origId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        int origCount = stack.getCount();
        int origDmg = 0;
        try { origDmg = stack.getDamageValue(); } catch (Throwable ignored) {}
        String origPatch = mc.encodeItemStackPatch(stack);

        Mc263RuntimeDelegate.setLivingUsingState(player, hand, stack, timeLeft);
        try {
            boolean used = stack.getItem().releaseUsing(stack, level, player, timeLeft);
            out.put("used", used);
            ItemStack after = player.getItemInHand(hand);
            if (after == null) after = stack;
            if (hasStackChanged(after, origId, origCount, origDmg, origPatch)) {
                out.put("handChanged", true);
                out.put("hand", mc.encodeItemStackMetaMap(after));
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[ReleaseUsing] " + itemId + " warning: " + root.getClass().getSimpleName() + ": " + root.getMessage());
        } finally {
            mc.flushDirtyVitalsToHorizon(player);
            Mc263RuntimeDelegate.setLivingUsingState(player, hand, ItemStack.EMPTY, 0);
        }
        return MiniJson.stringify(out);
    }

    public String onItemUseFinish(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", false);
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) {
            return MiniJson.stringify(out);
        }
        ServerLevel level = mc.levelFor(dimension);
        ServerPlayer player = mc.playerFor(dimension, playerId, uuidHi, uuidLo, "Player");
        mc.syncEntityPos(player);
        InteractionHand hand = (handOrdinal & 1) == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
        if (stack.isEmpty()) return MiniJson.stringify(out);

        String origId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        int origCount = stack.getCount();
        int origDmg = 0;
        try { origDmg = stack.getDamageValue(); } catch (Throwable ignored) {}
        String origPatch = mc.encodeItemStackPatch(stack);

        Mc263RuntimeDelegate.setLivingUsingState(player, hand, stack, 1);
        try {
            NativeBridge.logEvent("onItemUseFinish " + itemId + " (count=" + count + ", creative=" + player.hasInfiniteMaterials() + ")");
            ItemStack returned = stack.getItem().finishUsingItem(stack, level, player);
            ItemStack finalStack = returned != null ? returned : stack;
            if (finalStack != stack) {
                player.setItemInHand(hand, finalStack);
            }
            if (hasStackChanged(finalStack, origId, origCount, origDmg, origPatch)) {
                out.put("changed", true);
                out.putAll(mc.encodeItemStackMetaMap(finalStack));
            } else {
                // Track this ItemStack reference in case a menu opened by finishUsingItem
                // (e.g. WarpScrollItem / PortalScrollItem) mutates/consumes it on a later C2S click!
                trackedHandStacks.put(
                    new java.util.UUID(uuidHi, uuidLo),
                    new TrackedHandStack(player, hand, finalStack, uuidHi, uuidLo, origId, origCount, origDmg, origPatch)
                );
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[UseItemFinish] " + itemId + " warning: " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        } finally {
            mc.flushDirtyVitalsToHorizon(player);
            Mc263RuntimeDelegate.setLivingUsingState(player, hand, ItemStack.EMPTY, 0);
        }
        return MiniJson.stringify(out);
    }

    public String getItemTooltip(
        String itemId, int count, int damage, String patchSnbt, boolean advanced, boolean creative
    ) {
        if (itemId == null || itemId.isBlank() || itemId.startsWith("minecraft:")) return "[]";
        try {
            ItemStack stack = mc.decodeItemStack(itemId, Math.max(1, count), damage, patchSnbt);
            if (stack.isEmpty()) return "[]";
            List<Component> lines = new ArrayList<>();
            net.minecraft.core.RegistryAccess.Frozen regAccess =
                (net.minecraft.core.RegistryAccess.Frozen) mc.serverRegistryAccess(mc.server());
            Item.TooltipContext ctx = Item.TooltipContext.of(regAccess);
            TooltipFlag flag = advanced ? TooltipFlag.ADVANCED : TooltipFlag.NORMAL;
            stack.getItem().appendHoverText(stack, ctx, TooltipDisplay.DEFAULT, lines::add, flag);

            List<Map<String, Object>> out = new ArrayList<>();
            for (Component c : lines) {
                if (c == null) continue;
                String text = c.getString();
                if (text == null || text.isEmpty()) continue;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("text", text);
                entry.put("color", mc.extractComponentRgba(c));
                out.add(entry);
            }
            return MiniJson.stringify(out);
        } catch (Throwable t) {
            return "[]";
        }
    }

    public void onMenuClick(long uuidHi, long uuidLo, int window, int slot, int button, int mode) {
        mc.handleMenuClick(uuidHi, uuidLo, window, slot, button, mode);
    }

    public void onMenuClosed(long uuidHi, long uuidLo, int window) {
        mc.handleMenuClosed(uuidHi, uuidLo, window);
    }

    public void onEditScreenSubmit(long uuidHi, long uuidLo, String newText) {
        mc.applyPendingRename(uuidHi, uuidLo, newText);
    }

    public String onClientScreenRender(int guiWidth, int guiHeight, int mouseX, int mouseY, float partialTick) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null ? crt.renderCurrentScreen(guiWidth, guiHeight, mouseX, mouseY, partialTick) : "[]";
    }

    public void onClientScreenTick() {
        HollowClientRuntime crt = mc.clientRuntime();
        if (crt != null) crt.tickCurrentScreen();
    }

    public boolean onClientScreenMouse(double mouseX, double mouseY, int button, boolean pressed) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null && crt.handleMouse(mouseX, mouseY, button, pressed);
    }

    public boolean onClientScreenScroll(double mouseX, double mouseY, double dx, double dy) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null && crt.handleScroll(mouseX, mouseY, dx, dy);
    }

    public boolean onClientScreenKey(int glfwKey, int scanCode, int modifiers, boolean pressed) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null && crt.handleKey(glfwKey, scanCode, modifiers, pressed);
    }

    public boolean onClientScreenChar(int codePoint) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null && crt.handleChar(codePoint);
    }

    public void onClientScreenClosed() {
        HollowClientRuntime crt = mc.clientRuntime();
        if (crt != null) crt.handleExternalClose();
    }

    public void onVanillaScreenInit(
        String screenId, boolean hasMenu, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight
    ) {
        HollowClientRuntime crt = mc.clientRuntime();
        if (crt != null) {
            crt.onVanillaScreenInit(screenId, hasMenu, guiWidth, guiHeight, leftPos, topPos, imageWidth, imageHeight);
        }
    }

    public String onVanillaScreenRender(
        String screenId, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight,
        int mouseX, int mouseY, float partialTick
    ) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null
            ? crt.renderVanillaOverlay(screenId, guiWidth, guiHeight, leftPos, topPos, imageWidth, imageHeight, mouseX, mouseY, partialTick)
            : "[]";
    }

    public boolean onVanillaScreenMouse(
        String screenId, double mouseX, double mouseY, int button, boolean pressed
    ) {
        HollowClientRuntime crt = mc.clientRuntime();
        return crt != null && crt.handleVanillaOverlayMouse(screenId, mouseX, mouseY, button, pressed);
    }

    public void onVanillaScreenClosed(String screenId) {
        HollowClientRuntime crt = mc.clientRuntime();
        if (crt != null) crt.onVanillaScreenClosed(screenId);
    }

    public void onNewChunk(
        String dimension, int chunkX, int chunkZ, long worldSeed, int surfaceY, String biomeId
    ) {
        mc.onNewChunkGenerated(dimension, chunkX, chunkZ, worldSeed, surfaceY, biomeId);
    }

    public boolean onLivingDeath(String dimension, int entityId, String entityKind, String damageType) {
        return onLivingDeath(dimension, entityId, 0L, entityId, entityKind, damageType);
    }

    public boolean onLivingDeath(
        String dimension, int entityId, long uuidHi, long uuidLo, String entityKind, String damageType
    ) {
        LivingEntity living;
        ServerPlayer dyingPlayer = null;
        if ("minecraft:player".equals(entityKind)) {
            if (uuidHi != 0L || uuidLo != 0L) {
                dyingPlayer = mc.playerFor(dimension, entityId, uuidHi, uuidLo, "Player");
            } else {
                dyingPlayer = mc.getLastActivePlayer();
                if (dyingPlayer == null) {
                    dyingPlayer = mc.playerFor(dimension, entityId, 0L, entityId, "Player");
                }
            }
            mc.syncEntityPos(dyingPlayer);
            mc.syncHorizonInventoryToPlayer(dyingPlayer);
            living = dyingPlayer;
        } else {
            living = mc.livingFor(dimension, entityId, entityKind);
        }

        boolean cancelled = false;
        if (ServerLivingEntityEvents.ALLOW_DEATH.hasListeners()) {
            try {
                if (!ServerLivingEntityEvents.ALLOW_DEATH.invoker().allowDeath(living, null, 0.0f)) {
                    cancelled = true;
                }
            } catch (Throwable t) {
                NativeBridge.logWarn("[LivingDeath] ALLOW_DEATH listener warning: " + t);
            }
        }

        // Dispatch any routed @Mixin(@Inject on LivingEntity.die)
        for (MixinEngine.RoutedInjection ri : mixinEngine.routedForHook("living_death")) {
            if (invokeRoutedMixin(ri, living)) {
                cancelled = true;
            }
        }

        if (!cancelled && ServerLivingEntityEvents.AFTER_DEATH.hasListeners()) {
            try {
                ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(living, null);
            } catch (Throwable t) {
                NativeBridge.logWarn("[LivingDeath] AFTER_DEATH listener warning: " + t);
            }
        }

        // Flush any inventory mutations made by death handlers (e.g. Epitaph consumption) back to Horizon!
        if (dyingPlayer != null) {
            mc.markPlayerInventoryDirty(dyingPlayer);
            mc.flushDirtyInventoriesToHorizon();
        }
        return cancelled;
    }

    public void onPlayerConnection(boolean join, int playerId, long uuidHi, long uuidLo, String name) {
        ServerPlayer player = mc.playerFor("minecraft:overworld", playerId, uuidHi, uuidLo, name);
        ServerGamePacketListenerImpl listener = mc.packetListenerFor(player);
        if (join) {
            ServerPlayConnectionEvents.JOIN.invoker().onPlayReady(listener, payload -> ServerPlayNetworking.send(player, payload), mc.server());
        } else {
            ServerPlayConnectionEvents.DISCONNECT.invoker().onPlayDisconnect(listener, mc.server());
        }
    }

    public boolean onCommand(String commandLine, int senderId, long uuidHi, long uuidLo, String senderName) {
        if (commandLine == null || commandLine.isBlank()) return false;
        String trimmed = commandLine.startsWith("/") ? commandLine.substring(1).trim() : commandLine.trim();
        if (trimmed.isEmpty()) return false;
        String rootWord = trimmed.split("\\s+", 2)[0];
        boolean isOurRoot = commandDispatcher.getRoot().getChild(rootWord) != null;
        try {
            CommandSourceStack source = mc.commandSourceFor(
                "minecraft:overworld", senderId, uuidHi, uuidLo, senderName
            );
            var parse = commandDispatcher.parse(trimmed, source);
            if (parse.getContext().getCommand() == null) {
                if (isOurRoot) {
                    String errMsg = null;
                    if (!parse.getExceptions().isEmpty()) {
                        errMsg = parse.getExceptions().values().iterator().next().getMessage();
                    }
                    if (errMsg == null || errMsg.isBlank()) {
                        var rootNode = commandDispatcher.getRoot().getChild(rootWord);
                        List<String> subs = new ArrayList<>();
                        if (rootNode != null) {
                            for (var c : rootNode.getChildren()) subs.add(c.getName());
                        }
                        errMsg = "Usage: /" + rootWord + (subs.isEmpty() ? "" : " <" + String.join("|", subs) + "> ...");
                    }
                    if (uuidHi != 0L || uuidLo != 0L) {
                        NativeBridge.playerTell(uuidHi, uuidLo, errMsg, false);
                    } else {
                        NativeBridge.serverBroadcast(errMsg);
                    }
                    return true;
                }
                return false;
            }
            NativeBridge.logEvent("[CommandBridge] Executing `/" + trimmed + "` as " + senderName);
            commandDispatcher.execute(parse);
            mc.flushAllDirtyVitalsToHorizon();
            mc.flushDirtyInventoriesToHorizon();
            return true;
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException cse) {
            String msg = cse.getMessage() != null ? cse.getMessage() : "Command syntax error";
            if (uuidHi != 0L || uuidLo != 0L) {
                NativeBridge.playerTell(uuidHi, uuidLo, msg, false);
            } else {
                NativeBridge.serverBroadcast(msg);
            }
            return isOurRoot;
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[CommandBridge] Error executing `" + trimmed + "`: " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            if (isOurRoot && (uuidHi != 0L || uuidLo != 0L)) {
                NativeBridge.playerTell(uuidHi, uuidLo, "[Command Error] " + root.getMessage(), false);
            }
            return isOurRoot;
        }
    }

    private boolean invokeRoutedMixin(MixinEngine.RoutedInjection ri, Object targetSelf) {
        try {
            Class<?> mixinCls = loader.loadClass(ri.mixinClass());
            Object inst = java.lang.reflect.Modifier.isAbstract(mixinCls.getModifiers())
                ? null
                : Mc263RuntimeDelegate.allocateProxy(mixinCls);
            CallbackInfo ci = new CallbackInfo(ri.targetMethod(), ri.cancellable());
            for (Method m : mixinCls.getDeclaredMethods()) {
                if (!m.getName().equals(ri.handlerMethod())) continue;
                m.setAccessible(true);
                if (inst == null && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    // Mixin classes are typically abstract; instantiate a concrete helper subclass if needed
                    inst = instantiateAbstractMixin(mixinCls);
                }
                Class<?>[] pts = m.getParameterTypes();
                Object[] args = new Object[pts.length];
                for (int i = 0; i < pts.length; i++) {
                    if (CallbackInfo.class.isAssignableFrom(pts[i])) {
                        args[i] = ci;
                    } else if (pts[i].isInstance(targetSelf)) {
                        args[i] = targetSelf;
                    }
                }
                m.invoke(inst, args);
                return ci.isCancelled();
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[MixinRouter] Error invoking " + ri.mixinClass() + "." + ri.handlerMethod() + ": " + t);
        }
        return false;
    }

    private Object instantiateAbstractMixin(Class<?> abstractMixin) {
        // Synthesize a tiny concrete subclass in memory via JDK 25 ClassFile API
        try {
            String superInternal = abstractMixin.getName().replace('.', '/');
            String subBinary = abstractMixin.getName() + "$$HorizonConcrete";
            String subInternal = subBinary.replace('.', '/');
            byte[] bytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.ofInternalName(subInternal),
                cb -> {
                    cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC);
                    cb.withSuperclass(java.lang.constant.ClassDesc.ofInternalName(superInternal));
                }
            );
            var lookup = java.lang.invoke.MethodHandles.privateLookupIn(abstractMixin, java.lang.invoke.MethodHandles.lookup());
            Class<?> concrete = lookup.defineClass(bytes);
            return Mc263RuntimeDelegate.allocateProxy(concrete);
        } catch (Throwable t) {
            throw new RuntimeException("Cannot instantiate abstract mixin " + abstractMixin.getName(), t);
        }
    }

    public int onItemPickup(
        String dimension, int entityId, double x, double y, double z,
        String itemId, int count, int damage, String patchSnbt, int pickupDelay, int age,
        long playerUuidHi, long playerUuidLo
    ) {
        if (neoForgeSupport == null || itemId == null || itemId.isBlank() || count <= 0) return 0;
        try {
            ServerLevel level = mc.levelFor(dimension);
            ServerPlayer player = mc.playerFor(dimension, 0, playerUuidHi, playerUuidLo, "Player");
            if (player.containerMenu == null || player.containerMenu == player.inventoryMenu) {
                mc.syncHorizonInventoryToPlayer(player);
            }
            ItemStack stack = mc.decodeItemStack(itemId, count, damage, patchSnbt);
            if (stack.isEmpty()) return 0;
            net.minecraft.world.entity.item.ItemEntity ie =
                mc.createBridgedItemEntity(level, entityId, x, y, z, stack, pickupDelay, age);
            Object res = invokeNeoForge(
                neoForgeSupport,
                "fireItemPickupPre",
                new Class<?>[] { ServerPlayer.class, net.minecraft.world.entity.item.ItemEntity.class },
                player, ie
            );
            mc.markPlayerInventoryDirty(player);
            mc.flushDirtyInventoriesToHorizon();
            return (res instanceof Integer i) ? i : 0;
        } catch (Throwable t) {
            NativeBridge.logWarn("[ItemPickup] onItemPickup error: " + t);
            return 0;
        }
    }

    public boolean onXpPickup(
        String dimension, int orbId, double x, double y, double z, int value, int count,
        long playerUuidHi, long playerUuidLo
    ) {
        if (neoForgeSupport == null || value <= 0) return false;
        try {
            ServerLevel level = mc.levelFor(dimension);
            ServerPlayer player = mc.playerFor(dimension, 0, playerUuidHi, playerUuidLo, "Player");
            if (player.containerMenu == null || player.containerMenu == player.inventoryMenu) {
                mc.syncHorizonInventoryToPlayer(player);
            }
            net.minecraft.world.entity.ExperienceOrb orb =
                mc.createBridgedXpOrb(level, orbId, x, y, z, value, Math.max(1, count));
            Object res = invokeNeoForge(
                neoForgeSupport,
                "fireXpPickup",
                new Class<?>[] { ServerPlayer.class, net.minecraft.world.entity.ExperienceOrb.class },
                player, orb
            );
            mc.markPlayerInventoryDirty(player);
            mc.flushDirtyInventoriesToHorizon();
            return Boolean.TRUE.equals(res);
        } catch (Throwable t) {
            NativeBridge.logWarn("[XpPickup] onXpPickup error: " + t);
            return false;
        }
    }

    private static String classifyInteractionResult(InteractionResult res) {
        if (res == null || res == InteractionResult.PASS) return "PASS";
        if (res instanceof InteractionResult.Success) return "SUCCESS";
        if (res instanceof InteractionResult.Fail) return "FAIL";
        return "CONSUME";
    }

    private String buildSummaryJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        List<String> modIds = new ArrayList<>();
        for (DiscoveredMod m : loadedMods) modIds.add(m.id() + "@" + m.version());
        root.put("loaded_mods", modIds);
        root.put("failed_mods", failedMods);
        root.put("staged_packages", harvest.stagedPackageDirs());
        root.put("blocks", harvest.harvestedBlocks());
        root.put("items", harvest.harvestedItems());
        root.put("block_entities", harvest.harvestedBlockEntities());
        root.put("menus", harvest.harvestedMenus());
        root.put("mob_effects", harvest.harvestedEffects());
        root.put("data_components", harvest.harvestedComponents());
        root.put("attachments", AttachmentRegistry.all().keySet().stream().map(Object::toString).toList());
        root.put("commands", registeredCommandUsages);
        root.put("payloads_c2s", PayloadTypeRegistry.playC2S().allEntries().keySet().stream().map(Object::toString).toList());
        root.put("payloads_s2c", PayloadTypeRegistry.playS2C().allEntries().keySet().stream().map(Object::toString).toList());
        List<String> routedMixins = new ArrayList<>();
        for (MixinEngine.RoutedInjection r : mixinEngine.report().routed()) {
            routedMixins.add(r.modId() + ":" + r.mixinClass() + "." + r.handlerMethod() + "->" + r.horizonHook());
        }
        root.put("routed_mixins", routedMixins);
        root.put("unmapped_mixins", mixinEngine.report().unmapped());
        return MiniJson.stringify(root);
    }
}
