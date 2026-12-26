package dev.horizonjvm.neoforge;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.mojang.brigadier.CommandDispatcher;
import dev.horizonjvm.core.MiniJson;
import dev.horizonjvm.core.NativeBridge;
import dev.horizonjvm.fabric.AutoContentHarvester;
import dev.horizonjvm.fabric.HollowClientRuntime;
import dev.horizonjvm.fabric.Mc263RuntimeDelegate;
import dev.horizonjvm.hollow.HollowClassLoader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.DeferredWorkQueue;
import net.neoforged.fml.IBindingsProvider;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.IModBusEvent;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.client.network.registration.ClientNetworkRegistry;
import net.neoforged.neoforge.client.registries.ClientRegistryManager;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.EntityAttributeCreationEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.handling.IPayloadHandler;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.registries.NeoForgeRegistriesSetup;
import net.neoforged.neoforge.registries.RegistryManager;
import net.neoforged.neoforgespi.language.IModInfo;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Universal NeoForge 26.4.1 Bridge Adapter for Horizon JVM Bridge (GPL-3.0).
 *
 * Mounts directly on the user's locally installed real NeoForge 26.4.1 runtime
 * (`minecraft-client-patched` + `neoforge-universal` + `bus` + `loader` + `night-config`).
 * Zero per-mod hardcoding: discovers every NeoForge mod via `META-INF/neoforge.mods.toml`
 * + ASM `@Mod`/`@EventBusSubscriber` scanning, runs real NeoForge `RegistryManager`,
 * `ClientRegistryManager`, `ModConfigSpec`, `NetworkRegistry`, and `NeoForge.EVENT_BUS`,
 * then hands all dynamically registered content to Horizon's universal `AutoContentHarvester`.
 */
public final class NeoForgeBridgeSupport {
    public record DiscoveredNeoForgeMod(
        String id,
        String name,
        String version,
        String description,
        Path jarPath,
        List<String> depends,
        Set<String> assetNamespaces,
        List<ModClassHit> modClasses,
        List<SubscriberHit> subscriberClasses
    ) {}

    public record ModClassHit(String className, String modId, Set<Dist> dists) {}
    public record SubscriberHit(String className, String modId, Set<Dist> dists) {}

    private final Path gameDir;
    private final Path configDir;
    private final HollowClassLoader loader;
    private final List<DiscoveredNeoForgeMod> discoveredMods = new ArrayList<>();
    private final List<HorizonNeoForgeModContainer> containers = new ArrayList<>();
    private final Map<String, HorizonNeoForgeModContainer> containersById = new LinkedHashMap<>();
    private final List<String> loadedModIds = new ArrayList<>();
    private final List<String> failedMods = new ArrayList<>();
    private boolean initialized;

    public NeoForgeBridgeSupport(Path gameDir, Path configDir, HollowClassLoader loader) {
        this.gameDir = gameDir;
        this.configDir = configDir;
        this.loader = loader;
    }

    public boolean hasMods() {
        return !discoveredMods.isEmpty();
    }

    public List<String> getLoadedModIds() {
        return Collections.unmodifiableList(loadedModIds);
    }

    public List<String> getFailedMods() {
        return Collections.unmodifiableList(failedMods);
    }

    public List<Path> getModJars() {
        List<Path> out = new ArrayList<>();
        for (DiscoveredNeoForgeMod m : discoveredMods) {
            if (!out.contains(m.jarPath())) out.add(m.jarPath());
        }
        return out;
    }

    /** Phase A: Scan `modsDir` (and Jar-in-Jar `META-INF/jarjar/`) for NeoForge mods. */
    public void discoverMods(
        Path modsDir,
        Path nestedJarsDir,
        Map<String, AutoContentHarvester.ModJarInfo> harvestInfo
    ) throws IOException {
        if (!Files.isDirectory(modsDir)) return;
        List<Path> jars = new ArrayList<>();
        try (var s = Files.list(modsDir)) {
            s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                .sorted()
                .forEach(jars::add);
        }
        for (Path jarPath : jars) {
            scanNeoForgeJar(jarPath, nestedJarsDir, harvestInfo);
        }
        if (!discoveredMods.isEmpty()) {
            List<DiscoveredNeoForgeMod> sorted = topoSort(discoveredMods);
            discoveredMods.clear();
            discoveredMods.addAll(sorted);
            NativeBridge.logInfo(
                "[NeoForgeBootstrap] Discovered " + discoveredMods.size() + " NeoForge mod(s): "
                    + discoveredMods.stream().map(DiscoveredNeoForgeMod::id).toList()
            );
        }
    }

    private void scanNeoForgeJar(
        Path jarPath,
        Path nestedJarsDir,
        Map<String, AutoContentHarvester.ModJarInfo> harvestInfo
    ) {
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            JarEntry nfToml = jf.getJarEntry("META-INF/neoforge.mods.toml");
            if (nfToml == null) return;

            loader.addJar(jarPath);

            // Extract nested NeoForge Jar-in-Jar (META-INF/jarjar/metadata.json)
            JarEntry jjEntry = jf.getJarEntry("META-INF/jarjar/metadata.json");
            if (jjEntry != null) {
                try (InputStream in = jf.getInputStream(jjEntry)) {
                    Map<String, Object> jj = MiniJson.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    List<Object> nested = MiniJson.arr(jj, "jars");
                    if (nested != null) {
                        for (Object item : nested) {
                            if (!(item instanceof Map<?, ?> map)) continue;
                            Object pObj = map.get("path");
                            if (!(pObj instanceof String np) || np.isBlank()) continue;
                            JarEntry ne = jf.getJarEntry(np);
                            if (ne == null) continue;
                            Path extracted = nestedJarsDir.resolve(Path.of(np).getFileName().toString());
                            try (InputStream nin = jf.getInputStream(ne)) {
                                Files.write(extracted, nin.readAllBytes());
                            }
                            loader.addJar(extracted);
                            scanNeoForgeJar(extracted, nestedJarsDir, harvestInfo);
                        }
                    }
                } catch (Throwable ignored) {}
            }

            String tomlText;
            try (InputStream in = jf.getInputStream(nfToml)) {
                tomlText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            String manifestVer = readManifestVersion(jf);
            ParsedToml parsed = parseNeoForgeToml(tomlText, manifestVer);
            if (parsed.mods.isEmpty()) return;

            // Scan namespaces and @Mod / @EventBusSubscriber annotations via ASM
            Set<String> namespaces = new LinkedHashSet<>();
            List<ModClassHit> allModHits = new ArrayList<>();
            List<SubscriberHit> allSubHits = new ArrayList<>();
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.startsWith("assets/") || name.startsWith("data/")) {
                    int slash = name.indexOf('/');
                    int slash2 = name.indexOf('/', slash + 1);
                    if (slash2 > slash + 1) {
                        String ns = name.substring(slash + 1, slash2);
                        if (!"minecraft".equals(ns) && !"neoforge".equals(ns) && !"c".equals(ns)) {
                            namespaces.add(ns);
                        }
                    }
                } else if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                    try (InputStream in = jf.getInputStream(e)) {
                        scanClassAnnotations(in.readAllBytes(), allModHits, allSubHits);
                    } catch (Throwable ignored) {}
                }
            }

            for (ParsedModBlock mb : parsed.mods) {
                String id = mb.id;
                if (id.isEmpty() || "minecraft".equals(id) || "neoforge".equals(id)) continue;
                if (discoveredMods.stream().anyMatch(m -> m.id().equals(id))) continue;

                Set<String> modNs = new LinkedHashSet<>(namespaces);
                modNs.add(id);

                List<ModClassHit> myModHits = allModHits.stream()
                    .filter(h -> h.modId().equals(id))
                    .toList();
                List<SubscriberHit> mySubHits = allSubHits.stream()
                    .filter(h -> h.modId().equals(id) || (h.modId().isEmpty() && parsed.mods.size() == 1))
                    .toList();

                DiscoveredNeoForgeMod dm = new DiscoveredNeoForgeMod(
                    id, mb.name, mb.version, mb.description, jarPath,
                    parsed.depsByMod.getOrDefault(id, List.of()),
                    modNs, myModHits, mySubHits
                );
                discoveredMods.add(dm);

                harvestInfo.put(id, new AutoContentHarvester.ModJarInfo(
                    id, mb.name, mb.version, mb.description, jarPath, modNs
                ));
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] Failed scanning " + jarPath.getFileName() + ": " + t);
        }
    }

    /** Phase B0: Initialize FMLLoader + LoadingModList BEFORE vanilla MC bootstrap runs (needed by patched MC FeatureFlags). */
    public void prepareEnvironment() {
        try {
            setupFmlEnvironment();
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] prepareEnvironment warning: " + rootCauseSummary(t));
        }
    }

    /** Phase B/C: Initialize ModList/ModContainers, construct @Mod classes, fire registries & setup. */
    public void initializeCommon(Mc263RuntimeDelegate mc) {
        if (discoveredMods.isEmpty()) return;
        try {
            setupFmlEnvironment();
            // Register NeoForge SidedThreadGroups & ServerLifecycleHooks.currentServer universally
            dev.horizonjvm.hollow.HorizonHollowHooks.setServerThreadGroup(net.neoforged.fml.util.thread.SidedThreadGroups.SERVER);
            dev.horizonjvm.hollow.HorizonHollowHooks.setClientThreadGroup(net.neoforged.fml.util.thread.SidedThreadGroups.CLIENT);
            setField(net.neoforged.neoforge.server.ServerLifecycleHooks.class, null, "currentServer", mc.server());
            setupModListAndContainers();
            registerNeoForgeBuiltInRegistries();

            // 1. Construct every discovered NeoForge @Mod + register @EventBusSubscriber listeners
            for (DiscoveredNeoForgeMod mod : discoveredMods) {
                HorizonNeoForgeModContainer container = containersById.get(mod.id());
                if (container == null) continue;
                mc.setActiveModId(mod.id());
                boolean ok = true;

                for (ModClassHit hit : mod.modClasses()) {
                    if (!hit.dists().isEmpty() && !hit.dists().contains(Dist.CLIENT)) continue;
                    try {
                        Class<?> cls = loader.loadClass(hit.className());
                        constructModClass(cls, container);
                        NativeBridge.logInfo("[NeoForgeBootstrap] Constructed @Mod `" + mod.id() + "` (" + hit.className() + ")");
                    } catch (Throwable t) {
                        ok = false;
                        recordFailure(mod.id(), hit.className(), t);
                    }
                }

                for (SubscriberHit sub : mod.subscriberClasses()) {
                    if (!sub.dists().isEmpty() && !sub.dists().contains(Dist.CLIENT)) continue;
                    try {
                        Class<?> cls = loader.loadClass(sub.className());
                        registerEventBusSubscriber(cls, container);
                    } catch (Throwable t) {
                        NativeBridge.logWarn("[NeoForgeBootstrap] @EventBusSubscriber warn `" + sub.className() + "`: " + rootCauseSummary(t));
                    }
                }

                if (ok) loadedModIds.add(mod.id());
            }
            mc.setActiveModId(null);

            // 2. Load all registered NeoForge ModConfigs (STARTUP, COMMON, CLIENT, SERVER) via real ConfigTracker!
            //    This populates every ModConfigSpec (e.g. backpack slot counts per tier, client GUI settings)
            //    and fires ModConfigEvent.Loading on each mod's IEventBus.
            int loadedConfigCount = 0;
            for (ModConfig.Type cfgType : ModConfig.Type.values()) {
                try {
                    net.neoforged.fml.config.ConfigTracker.INSTANCE.loadConfigs(cfgType, configDir);
                    loadedConfigCount += net.neoforged.fml.config.ModConfigs.getConfigSet(cfgType).size();
                } catch (Throwable t) {
                    NativeBridge.logWarn("[NeoForgeConfig] loadConfigs(" + cfgType + ") warning: " + rootCauseSummary(t));
                }
            }
            NativeBridge.logInfo("[NeoForgeBootstrap] Loaded " + loadedConfigCount + " NeoForge ModConfig(s) in " + configDir);

            // 3. Fire real NeoForge Registry lifecycle (NewRegistryEvent + RegisterEvent for all registries!)
            try {
                RegistryManager.INSTANCE.postNewRegistryEvent();
                NativeBridge.logInfo("[NeoForgeBootstrap] Fired NewRegistryEvent");
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] NewRegistryEvent warning: " + rootCauseSummary(t));
            }
            try {
                RegistryManager.INSTANCE.postRegisterEvents();
                NativeBridge.logInfo("[NeoForgeBootstrap] Fired RegisterEvent across all registries");
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] RegisterEvent warning: " + rootCauseSummary(t));
            }

            // 3. Initialize CauldronFluidContent (required by NeoForge's own capability handler) & fire RegisterCapabilitiesEvent
            try {
                net.neoforged.neoforge.fluids.CauldronFluidContent.init();
            } catch (Throwable ignored) {}
            try {
                Constructor<RegisterCapabilitiesEvent> ctor = RegisterCapabilitiesEvent.class.getDeclaredConstructor();
                ctor.setAccessible(true);
                postModBusEvent(ctor.newInstance());
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] RegisterCapabilitiesEvent warning: " + rootCauseSummary(t));
            }

            // 4. Fire EntityAttributeCreationEvent (optional, for entity mods)
            try {
                Map<net.minecraft.world.entity.EntityType<? extends net.minecraft.world.entity.LivingEntity>, net.minecraft.world.entity.ai.attributes.AttributeSupplier> attrs = new LinkedHashMap<>();
                EntityAttributeCreationEvent attrEv = new EntityAttributeCreationEvent(attrs);
                postModBusEvent(attrEv);
            } catch (Throwable ignored) {}

            // 5. Fire FMLCommonSetupEvent & drain DeferredWorkQueue synchronously
            fireParallelLifecycleEvent("FMLCommonSetupEvent", FMLCommonSetupEvent::new);

            // 6. Wire NeoForge Networking (RegisterPayloadHandlersEvent)
            try {
                NetworkRegistry.setup();
                NativeBridge.logInfo("[NeoForgeBootstrap] NetworkRegistry.setup() complete");
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] NetworkRegistry.setup() warning: " + rootCauseSummary(t));
            }

            // 7. Start NeoForge.EVENT_BUS (created with startShutdown(), so game events stay silent until start()!)
            try {
                NeoForge.EVENT_BUS.start();
                NativeBridge.logInfo("[NeoForgeBootstrap] Started NeoForge.EVENT_BUS");
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] NeoForge.EVENT_BUS.start() warning: " + rootCauseSummary(t));
            }

            initialized = true;
            NativeBridge.logInfo(
                "[NeoForgeBootstrap] Common init complete (" + loadedModIds.size() + " loaded, "
                    + failedMods.size() + " failed)"
            );
        } catch (Throwable t) {
            recordFailure("neoforge_bridge", "initializeCommon", t);
        }
    }

    /** Phase C2: Fire client registries (MENU_SCREEN, etc.), client networking, FMLClientSetupEvent, and creative tabs. */
    public void initializeClient(Mc263RuntimeDelegate mc, HollowClientRuntime clientRuntime) {
        if (!initialized || discoveredMods.isEmpty()) return;
        try {
            // Boot MC 26.4.1 BuiltInClientRegistries (MENU_SCREEN, ITEM_MODEL_TYPE, etc.), unfreeze them,
            // and fire RegisterEvent for every client registry ONLY to user mod containers so mods register
            // their real AbstractContainerScreen factories without re-triggering common NeoForgeMod registries!
            try {
                net.minecraft.client.core.registries.BuiltInClientRegistries.bootStrap();
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] BuiltInClientRegistries.bootStrap warning: " + rootCauseSummary(t));
            }
            try {
                unfreezeRegistry(net.minecraft.client.core.registries.BuiltInClientRegistries.REGISTRY);
                Constructor<net.neoforged.neoforge.registries.RegisterEvent> regEvCtor =
                    net.neoforged.neoforge.registries.RegisterEvent.class.getDeclaredConstructor(Registry.class);
                regEvCtor.setAccessible(true);
                int clientRegCount = 0;
                for (Registry<?> clientReg : net.minecraft.client.core.registries.BuiltInClientRegistries.REGISTRY) {
                    unfreezeRegistry(clientReg);
                    net.neoforged.neoforge.registries.RegisterEvent ev = regEvCtor.newInstance(clientReg);
                    postUserModBusEvent(ev);
                    clientRegCount++;
                }
                int menuScreenCount = net.minecraft.client.core.registries.BuiltInClientRegistries.MENU_SCREEN.size();
                NativeBridge.logInfo(
                    "[NeoForgeBootstrap] Fired client RegisterEvent across " + clientRegCount
                        + " BuiltInClientRegistries (MENU_SCREEN entries=" + menuScreenCount + ")"
                );
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] BuiltInClientRegistries RegisterEvent warning: " + rootCauseSummary(t));
            }

            try {
                ClientNetworkRegistry.setup();
                NativeBridge.logInfo("[NeoForgeBootstrap] ClientNetworkRegistry.setup() complete");
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] ClientNetworkRegistry warning: " + rootCauseSummary(t));
            }

            fireParallelLifecycleEvent("FMLClientSetupEvent", FMLClientSetupEvent::new);

            // Fire BuildCreativeModeTabContentsEvent for every registered CreativeModeTab
            try {
                CreativeModeTab.ItemDisplayParameters params = new CreativeModeTab.ItemDisplayParameters(
                    net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                    true,
                    (net.minecraft.core.HolderLookup.Provider) mc.serverRegistryAccess(mc.server())
                );
                for (var entry : BuiltInRegistries.CREATIVE_MODE_TAB.entrySet()) {
                    var parent = new net.neoforged.neoforge.common.util.InsertableLinkedOpenCustomHashSet<ItemStack>(
                        net.minecraft.world.item.ItemStackLinkedSet.TYPE_AND_TAG
                    );
                    var search = new net.neoforged.neoforge.common.util.InsertableLinkedOpenCustomHashSet<ItemStack>(
                        net.minecraft.world.item.ItemStackLinkedSet.TYPE_AND_TAG
                    );
                    BuildCreativeModeTabContentsEvent tabEv = new BuildCreativeModeTabContentsEvent(
                        entry.getValue(), entry.getKey(), params, parent, search
                    );
                    postModBusEvent(tabEv);
                }
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] BuildCreativeModeTabContentsEvent warning: " + rootCauseSummary(t));
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] initializeClient warning: " + rootCauseSummary(t));
        }
    }

    /** Phase D: Fire NeoForge RegisterCommandsEvent onto shared Brigadier dispatcher. */
    public void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildCtx) {
        if (!initialized) return;
        try {
            NeoForge.EVENT_BUS.post(new RegisterCommandsEvent(dispatcher, Commands.CommandSelection.ALL, buildCtx));
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] RegisterCommandsEvent warning: " + rootCauseSummary(t));
        }
    }

    // ---- Runtime Hook Forwarding to NeoForge.EVENT_BUS ----

    public InteractionResult fireRightClickBlock(ServerPlayer player, InteractionHand hand, BlockPos pos, BlockHitResult hit) {
        if (!initialized) return null;
        try {
            PlayerInteractEvent.RightClickBlock ev = new PlayerInteractEvent.RightClickBlock(player, hand, pos, hit);
            NeoForge.EVENT_BUS.post(ev);
            if (ev.isCanceled()) {
                return ev.getCancellationResult();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public InteractionResult fireRightClickItem(ServerPlayer player, InteractionHand hand) {
        if (!initialized) return null;
        try {
            PlayerInteractEvent.RightClickItem ev = new PlayerInteractEvent.RightClickItem(player, hand);
            NeoForge.EVENT_BUS.post(ev);
            if (ev.isCanceled()) {
                return ev.getCancellationResult();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public boolean fireBlockBreak(ServerLevel level, BlockPos pos, BlockState state, ServerPlayer player) {
        if (!initialized) return false;
        try {
            Class<?> evCls = Class.forName("net.neoforged.neoforge.event.level.BlockDropsEvent", false, loader);
            // Only fire if a cancellable break event class exists in this NeoForge version
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void fireServerTickPre(MinecraftServer server) {
        if (!initialized) return;
        try {
            NeoForge.EVENT_BUS.post(new ServerTickEvent.Pre(() -> true, server));
            if (server != null) {
                for (ServerLevel lvl : server.getAllLevels()) {
                    if (lvl != null) {
                        NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.tick.LevelTickEvent.Pre(() -> true, lvl));
                    }
                }
                var pl = server.getPlayerList();
                if (pl != null) {
                    for (ServerPlayer sp : pl.getPlayers()) {
                        if (sp != null) {
                            NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.tick.PlayerTickEvent.Pre(sp));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public void fireServerTickPost(MinecraftServer server) {
        if (!initialized) return;
        try {
            NeoForge.EVENT_BUS.post(new ServerTickEvent.Post(() -> true, server));
            if (server != null) {
                for (ServerLevel lvl : server.getAllLevels()) {
                    if (lvl != null) {
                        NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.tick.LevelTickEvent.Post(() -> true, lvl));
                    }
                }
                var pl = server.getPlayerList();
                if (pl != null) {
                    for (ServerPlayer sp : pl.getPlayers()) {
                        if (sp != null) {
                            NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.tick.PlayerTickEvent.Post(sp));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Posts NeoForge ItemEntityPickupEvent.Pre for a player touching a ground ItemEntity.
     * Returns: -1 = deny/consumed (TriState.FALSE or item emptied/removed), 1 = force allow (TriState.TRUE), 0 = default.
     */
    public int fireItemPickupPre(ServerPlayer player, net.minecraft.world.entity.item.ItemEntity itemEntity) {
        if (!initialized || player == null || itemEntity == null) return 0;
        try {
            var ev = new net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent.Pre(player, itemEntity);
            NeoForge.EVENT_BUS.post(ev);
            if (itemEntity.isRemoved() || itemEntity.getItem().isEmpty()) {
                return -1;
            }
            net.minecraft.util.TriState st = ev.canPickup();
            if (st == net.minecraft.util.TriState.FALSE) return -1;
            if (st == net.minecraft.util.TriState.TRUE) return 1;
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeEvent] ItemEntityPickupEvent.Pre warn: " + rootCauseSummary(t));
        }
        return 0;
    }

    /** Posts NeoForge PlayerXpEvent.PickupXp. Returns true if cancelled or orb discarded. */
    public boolean fireXpPickup(ServerPlayer player, net.minecraft.world.entity.ExperienceOrb orb) {
        if (!initialized || player == null || orb == null) return false;
        try {
            var ev = new net.neoforged.neoforge.event.entity.player.PlayerXpEvent.PickupXp(player, orb);
            NeoForge.EVENT_BUS.post(ev);
            return ev.isCanceled() || orb.isRemoved();
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeEvent] PlayerXpEvent.PickupXp warn: " + rootCauseSummary(t));
        }
        return false;
    }

    /** Loopback delivery for NeoForge S2C/C2S CustomPacketPayloads via real NetworkRegistry handler maps. */
    @SuppressWarnings("unchecked")
    public boolean dispatchCustomPayload(CustomPacketPayload payload, boolean toClient, ServerPlayer player) {
        if (!initialized || payload == null) return false;
        try {
            String fieldName = toClient ? "CLIENTBOUND_HANDLERS" : "SERVERBOUND_HANDLERS";
            Field f = NetworkRegistry.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            Map<ConnectionProtocol, Map<Identifier, IPayloadHandler<?>>> map =
                (Map<ConnectionProtocol, Map<Identifier, IPayloadHandler<?>>>) f.get(null);
            if (map == null) return false;
            Map<Identifier, IPayloadHandler<?>> playMap = map.get(ConnectionProtocol.PLAY);
            if (playMap == null) return false;
            IPayloadHandler<CustomPacketPayload> handler =
                (IPayloadHandler<CustomPacketPayload>) playMap.get(payload.type().id());
            if (handler == null) return false;

            net.minecraft.world.entity.player.Player ctxPlayer = player;
            Object ctxListener = (player != null) ? player.connection : null;
            if (toClient) {
                try {
                    net.minecraft.client.Minecraft mcInst = net.minecraft.client.Minecraft.getInstance();
                    if (mcInst != null) {
                        if (mcInst.player != null) ctxPlayer = mcInst.player;
                        if (mcInst.getConnection() != null) ctxListener = mcInst.getConnection();
                    }
                } catch (Throwable ignored) {}
            }
            final net.minecraft.world.entity.player.Player resolvedPlayer = ctxPlayer;
            final Object resolvedListener = ctxListener;

            IPayloadContext ctx = (IPayloadContext) Proxy.newProxyInstance(
                loader,
                new Class<?>[] { IPayloadContext.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "player" -> resolvedPlayer;
                    case "listener" -> resolvedListener;
                    case "flow" -> toClient
                        ? net.minecraft.network.protocol.PacketFlow.CLIENTBOUND
                        : net.minecraft.network.protocol.PacketFlow.SERVERBOUND;
                    case "protocol" -> ConnectionProtocol.PLAY;
                    case "enqueueWork" -> {
                        if (args != null && args.length == 1) {
                            if (args[0] instanceof Runnable r) {
                                r.run();
                                yield java.util.concurrent.CompletableFuture.completedFuture(null);
                            }
                            if (args[0] instanceof java.util.function.Supplier<?> s) {
                                yield java.util.concurrent.CompletableFuture.completedFuture(s.get());
                            }
                        }
                        yield java.util.concurrent.CompletableFuture.completedFuture(null);
                    }
                    case "reply" -> {
                        if (args != null && args.length == 1 && args[0] instanceof CustomPacketPayload reply) {
                            dispatchCustomPayload(reply, !toClient, player);
                        }
                        yield null;
                    }
                    case "handle" -> {
                        if (args != null && args.length == 1 && args[0] instanceof CustomPacketPayload sub) {
                            dispatchCustomPayload(sub, toClient, player);
                        }
                        yield null;
                    }
                    default -> defaultReturn(method.getReturnType());
                }
            );
            handler.handle(payload, ctx);
            return true;
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeNet] Payload dispatch error for " + payload.type().id() + ": " + rootCauseSummary(t));
            return false;
        }
    }

    // ---- Internal FML / ModList / ModContainer / Config Plumbing ----

    private void setupFmlEnvironment() throws Exception {
        Files.createDirectories(gameDir);
        Files.createDirectories(configDir);
        FMLPaths.loadAbsolutePaths(gameDir);

        FMLLoader fmlLoader = Mc263RuntimeDelegate.allocateProxy(FMLLoader.class);
        setField(FMLLoader.class, fmlLoader, "dist", Dist.CLIENT);
        setField(FMLLoader.class, fmlLoader, "gameDir", gameDir);
        setField(FMLLoader.class, fmlLoader, "production", Boolean.TRUE);
        setField(FMLLoader.class, fmlLoader, "currentClassLoader", loader);
        setField(FMLLoader.class, fmlLoader, "originalClassLoader", loader);
        setField(FMLLoader.class, fmlLoader, "ownedResources", new ArrayList<>());
        setField(FMLLoader.class, fmlLoader, "closeCallbacks", new ArrayList<>());
        setField(FMLLoader.class, fmlLoader, "locatedPaths", new LinkedHashSet<>());
        setField(FMLLoader.class, fmlLoader, "earlyServicesJars", new ArrayList<>());
        net.neoforged.fml.loading.LoadingModList emptyLml = net.neoforged.fml.loading.LoadingModList.of(
            List.of(), List.of(), List.of(), List.of(), List.of(), Map.of()
        );
        setField(FMLLoader.class, fmlLoader, "loadingModList", emptyLml);

        IBindingsProvider bindings = (IBindingsProvider) Proxy.newProxyInstance(
            loader,
            new Class<?>[] { IBindingsProvider.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getGameBus" -> NeoForge.EVENT_BUS;
                case "getMessageParser" -> Optional.empty();
                default -> defaultReturn(method.getReturnType());
            }
        );
        setField(FMLLoader.class, fmlLoader, "bindings", bindings);

        Field currentField = FMLLoader.class.getDeclaredField("current");
        currentField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<FMLLoader> ref = (AtomicReference<FMLLoader>) currentField.get(null);
        if (ref.get() == null) {
            ref.set(fmlLoader);
        }
    }

    private void setupModListAndContainers() throws Exception {
        containers.clear();
        containersById.clear();

        // Synthetic built-in containers for `minecraft` and `neoforge`
        addContainer("minecraft", "Minecraft", "26.4.1", "Minecraft 26.4.1", gameDir);
        addContainer("neoforge", "NeoForge", "26.4.1", "NeoForge 26.4.1", gameDir);
        for (DiscoveredNeoForgeMod mod : discoveredMods) {
            addContainer(mod.id(), mod.name(), mod.version(), mod.description(), mod.jarPath());
        }

        List<IModInfo> modInfos = new ArrayList<>();
        Map<String, ModContainer> indexed = new LinkedHashMap<>();
        List<ModContainer> allContainers = new ArrayList<>();
        for (HorizonNeoForgeModContainer c : containers) {
            modInfos.add(c.getModInfo());
            indexed.put(c.getModId(), c);
            allContainers.add(c);
        }

        ModList modList = Mc263RuntimeDelegate.allocateProxy(ModList.class);
        setField(ModList.class, modList, "modFiles", new ArrayList<>());
        setField(ModList.class, modList, "sortedList", modInfos);
        setField(ModList.class, modList, "fileById", new LinkedHashMap<>());
        setField(ModList.class, modList, "mods", allContainers);
        setField(ModList.class, modList, "indexedMods", indexed);
        setField(ModList.class, modList, "modFileScanData", new ArrayList<>());
        setField(ModList.class, modList, "sortedContainers", allContainers);

        setStaticField(ModList.class, "INSTANCE", modList);
        setStaticField(ModLoader.class, "modList", modList);
    }

    private void addContainer(String id, String name, String version, String desc, Path sourcePath) {
        IModInfo info = createModInfoProxy(id, name, version, desc, sourcePath);
        HorizonNeoForgeModContainer c = new HorizonNeoForgeModContainer(info);
        containers.add(c);
        containersById.put(id, c);
    }

    private void registerNeoForgeBuiltInRegistries() {
        HorizonNeoForgeModContainer nf = containersById.get("neoforge");
        if (nf == null) return;
        try {
            constructModClass(net.neoforged.neoforge.common.NeoForgeMod.class, nf);
            NativeBridge.logInfo("[NeoForgeBootstrap] Initialized built-in NeoForgeMod registries");
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] NeoForgeMod init warning: " + rootCauseSummary(t));
            try {
                NeoForgeRegistriesSetup.setup(nf.getEventBus());
            } catch (Throwable ignored) {}
        }
    }

    private void constructModClass(Class<?> cls, HorizonNeoForgeModContainer container) throws Exception {
        Constructor<?>[] ctors = cls.getDeclaredConstructors();
        // Prefer constructor with the most injectable parameters we can satisfy
        Constructor<?> chosen = null;
        Object[] chosenArgs = null;
        for (Constructor<?> c : ctors) {
            Class<?>[] pt = c.getParameterTypes();
            Object[] args = new Object[pt.length];
            boolean match = true;
            for (int i = 0; i < pt.length; i++) {
                if (IEventBus.class.isAssignableFrom(pt[i])) {
                    args[i] = container.getEventBus();
                } else if (ModContainer.class.isAssignableFrom(pt[i])) {
                    args[i] = container;
                } else if (Dist.class == pt[i]) {
                    args[i] = Dist.CLIENT;
                } else {
                    match = false;
                    break;
                }
            }
            if (match && (chosen == null || pt.length > chosen.getParameterCount())) {
                chosen = c;
                chosenArgs = args;
            }
        }
        if (chosen == null) {
            throw new NoSuchMethodException("No supported @Mod constructor on " + cls.getName());
        }
        chosen.setAccessible(true);
        chosen.newInstance(chosenArgs);
    }

    private void registerEventBusSubscriber(Class<?> cls, HorizonNeoForgeModContainer container) {
        boolean hasModBusMethod = false;
        boolean hasGameBusMethod = false;
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (!m.isAnnotationPresent(SubscribeEvent.class)) continue;
            if (m.getParameterCount() != 1) continue;
            Class<?> evType = m.getParameterTypes()[0];
            if (IModBusEvent.class.isAssignableFrom(evType)) {
                hasModBusMethod = true;
            } else if (Event.class.isAssignableFrom(evType)) {
                hasGameBusMethod = true;
            }
        }
        if (hasModBusMethod) {
            container.getEventBus().register(cls);
        }
        if (hasGameBusMethod) {
            NeoForge.EVENT_BUS.register(cls);
        }
    }

    private <T extends Event & IModBusEvent> void postModBusEvent(T event) {
        for (HorizonNeoForgeModContainer c : containers) {
            try {
                c.acceptEvent(event);
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] Event " + event.getClass().getSimpleName()
                    + " failed in `" + c.getModId() + "`: " + rootCauseSummary(t));
            }
        }
    }

    private <T extends Event & IModBusEvent> void postUserModBusEvent(T event) {
        for (HorizonNeoForgeModContainer c : containers) {
            if ("minecraft".equals(c.getModId()) || "neoforge".equals(c.getModId())) continue;
            try {
                c.acceptEvent(event);
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] ClientEvent " + event.getClass().getSimpleName()
                    + " failed in `" + c.getModId() + "`: " + rootCauseSummary(t));
            }
        }
    }

    private static void unfreezeRegistry(Registry<?> reg) {
        if (reg == null) return;
        for (Class<?> cls = reg.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            try {
                Field f = cls.getDeclaredField("frozen");
                f.setAccessible(true);
                f.setBoolean(reg, false);
                return;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    private void fireParallelLifecycleEvent(
        String label,
        java.util.function.BiFunction<ModContainer, DeferredWorkQueue, ? extends Event> factory
    ) {
        DeferredWorkQueue queue = new DeferredWorkQueue(label);
        for (HorizonNeoForgeModContainer c : containers) {
            try {
                Event ev = factory.apply(c, queue);
                if (ev instanceof IModBusEvent) {
                    @SuppressWarnings("unchecked")
                    var modEv = (Event & IModBusEvent) ev;
                    c.acceptEvent(modEv);
                }
            } catch (Throwable t) {
                NativeBridge.logWarn("[NeoForgeBootstrap] " + label + " failed in `" + c.getModId() + "`: " + rootCauseSummary(t));
            }
        }
        try {
            queue.runTasks();
        } catch (Throwable t) {
            NativeBridge.logWarn("[NeoForgeBootstrap] " + label + " deferred tasks warning: " + rootCauseSummary(t));
        }
    }

    private final class HorizonNeoForgeModContainer extends ModContainer {
        private final IEventBus modBus;

        HorizonNeoForgeModContainer(IModInfo info) {
            super(info);
            this.modBus = BusBuilder.builder()
                .allowPerPhasePost()
                .setExceptionHandler((bus, event, listeners, index, throwable) ->
                    NativeBridge.logWarn("[NeoForgeBus:" + info.getModId() + "] "
                        + event.getClass().getSimpleName() + ": " + rootCauseSummary(throwable)))
                .build();
        }

        @Override
        public IEventBus getEventBus() {
            return modBus;
        }
    }

    private IModInfo createModInfoProxy(String id, String name, String version, String desc, Path sourcePath) {
        DefaultArtifactVersion artVer = new DefaultArtifactVersion(version == null || version.isBlank() ? "0.0.0" : version);
        Path safePath = sourcePath != null ? sourcePath : gameDir;
        String safeFileName = safePath.getFileName() != null ? safePath.getFileName().toString() : (id + ".jar");
        final IModInfo[] infoBox = new IModInfo[1];
        final net.neoforged.neoforgespi.language.IModFileInfo[] fileInfoBox = new net.neoforged.neoforgespi.language.IModFileInfo[1];

        net.neoforged.neoforgespi.locating.IModFile modFile = (net.neoforged.neoforgespi.locating.IModFile) Proxy.newProxyInstance(
            loader,
            new Class<?>[] { net.neoforged.neoforgespi.locating.IModFile.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getId" -> id;
                case "getFilePath" -> safePath;
                case "getFileName" -> safeFileName;
                case "getModInfos" -> infoBox[0] != null ? List.of(infoBox[0]) : List.of();
                case "getModFileInfo" -> fileInfoBox[0];
                case "getType" -> net.neoforged.neoforgespi.locating.IModFile.Type.MOD;
                case "toString" -> "HorizonModFile[" + safeFileName + "]";
                case "equals" -> proxy == args[0];
                case "hashCode" -> safeFileName.hashCode();
                default -> defaultReturn(method.getReturnType());
            }
        );

        net.neoforged.neoforgespi.language.IModFileInfo modFileInfo = (net.neoforged.neoforgespi.language.IModFileInfo) Proxy.newProxyInstance(
            loader,
            new Class<?>[] { net.neoforged.neoforgespi.language.IModFileInfo.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getMods" -> infoBox[0] != null ? List.of(infoBox[0]) : List.of();
                case "getFile" -> modFile;
                case "getLicense" -> "Unknown";
                case "versionString" -> artVer.toString();
                case "requiredLanguageLoaders", "usesServices" -> List.of();
                case "getFileProperties" -> Map.of();
                case "showAsResourcePack", "showAsDataPack" -> Boolean.TRUE;
                case "toString" -> "HorizonModFileInfo[" + id + "]";
                case "equals" -> proxy == args[0];
                case "hashCode" -> id.hashCode();
                default -> defaultReturn(method.getReturnType());
            }
        );
        fileInfoBox[0] = modFileInfo;

        IModInfo modInfo = (IModInfo) Proxy.newProxyInstance(
            loader,
            new Class<?>[] { IModInfo.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getOwningFile" -> modFileInfo;
                case "getModId", "getNamespace" -> id;
                case "getDisplayName" -> name;
                case "getDescription" -> desc != null ? desc : "";
                case "getVersion" -> artVer;
                case "getDependencies", "getForgeFeatures" -> List.of();
                case "getModProperties" -> Map.of();
                case "getUpdateURL", "getModURL", "getLogoFile" -> Optional.empty();
                case "getLogoBlur" -> Boolean.FALSE;
                case "toString" -> "HorizonModInfo[" + id + "@" + artVer + "]";
                case "equals" -> proxy == args[0];
                case "hashCode" -> id.hashCode();
                default -> defaultReturn(method.getReturnType());
            }
        );
        infoBox[0] = modInfo;
        return modInfo;
    }

    // ---- ASM Bytecode Annotation Scanner (Zero-Classload) ----

    private static void scanClassAnnotations(byte[] bytecode, List<ModClassHit> outMods, List<SubscriberHit> outSubs) {
        ClassReader cr = new ClassReader(bytecode);
        String className = cr.getClassName().replace('/', '.');
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if ("Lnet/neoforged/fml/common/Mod;".equals(descriptor)) {
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        String modId = "";
                        final Set<Dist> dists = new LinkedHashSet<>();

                        @Override
                        public void visit(String name, Object value) {
                            if ("value".equals(name) && value instanceof String s) modId = s;
                        }

                        @Override
                        public AnnotationVisitor visitArray(String name) {
                            if ("dist".equals(name)) {
                                return new AnnotationVisitor(Opcodes.ASM9) {
                                    @Override
                                    public void visitEnum(String n, String desc, String val) {
                                        try { dists.add(Dist.valueOf(val)); } catch (Throwable ignored) {}
                                    }
                                };
                            }
                            return null;
                        }

                        @Override
                        public void visitEnd() {
                            if (!modId.isEmpty()) outMods.add(new ModClassHit(className, modId, dists));
                        }
                    };
                }
                if ("Lnet/neoforged/fml/common/EventBusSubscriber;".equals(descriptor)) {
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        String modId = "";
                        final Set<Dist> dists = new LinkedHashSet<>();

                        @Override
                        public void visit(String name, Object value) {
                            if ("modid".equals(name) && value instanceof String s) modId = s;
                        }

                        @Override
                        public AnnotationVisitor visitArray(String name) {
                            if ("value".equals(name)) {
                                return new AnnotationVisitor(Opcodes.ASM9) {
                                    @Override
                                    public void visitEnum(String n, String desc, String val) {
                                        try { dists.add(Dist.valueOf(val)); } catch (Throwable ignored) {}
                                    }
                                };
                            }
                            return null;
                        }

                        @Override
                        public void visitEnd() {
                            outSubs.add(new SubscriberHit(className, modId, dists));
                        }
                    };
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    // ---- Minimal TOML Parser & Topo Sort ----

    private record ParsedModBlock(String id, String name, String version, String description) {}
    private record ParsedToml(List<ParsedModBlock> mods, Map<String, List<String>> depsByMod) {}

    private static ParsedToml parseNeoForgeToml(String text, String manifestVer) {
        List<Map<String, String>> modBlocks = new ArrayList<>();
        Map<String, List<String>> depsByMod = new LinkedHashMap<>();
        Map<String, String> cur = null;
        String curDepOwner = null;

        for (String raw : text.split("\\r?\\n")) {
            String line = stripTomlComment(raw).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[[") && line.endsWith("]]")) {
                String hdr = line.substring(2, line.length() - 2).trim();
                cur = new LinkedHashMap<>();
                curDepOwner = null;
                if ("mods".equals(hdr)) {
                    modBlocks.add(cur);
                } else if (hdr.startsWith("dependencies.")) {
                    curDepOwner = hdr.substring("dependencies.".length()).replace("\"", "").trim();
                } else {
                    cur = null;
                }
                continue;
            }
            if (line.startsWith("[")) {
                cur = null;
                curDepOwner = null;
                continue;
            }
            if (cur != null) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                        if (v.length() >= 2) v = v.substring(1, v.length() - 1);
                    }
                    cur.put(k, v);
                    if (curDepOwner != null && "modId".equals(k) && !v.isEmpty()) {
                        depsByMod.computeIfAbsent(curDepOwner, x -> new ArrayList<>()).add(v);
                    }
                }
            }
        }

        List<ParsedModBlock> out = new ArrayList<>();
        for (Map<String, String> mb : modBlocks) {
            String id = mb.getOrDefault("modId", "").trim();
            if (id.isEmpty()) continue;
            String name = mb.getOrDefault("displayName", id).trim();
            String ver = mb.getOrDefault("version", manifestVer).trim();
            if (ver.contains("${file.jarVersion}")) ver = manifestVer;
            String desc = mb.getOrDefault("description", "").trim();
            out.add(new ParsedModBlock(id, name, ver, desc));
        }
        return new ParsedToml(out, depsByMod);
    }

    private static String stripTomlComment(String line) {
        boolean inQ = false;
        char q = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (!inQ && (c == '"' || c == '\'')) { inQ = true; q = c; }
            else if (inQ && c == q && (i == 0 || line.charAt(i - 1) != '\\')) { inQ = false; }
            else if (!inQ && c == '#') return line.substring(0, i);
        }
        return line;
    }

    private static String readManifestVersion(JarFile jf) {
        JarEntry mf = jf.getJarEntry("META-INF/MANIFEST.MF");
        if (mf == null) return "0.0.0";
        try (InputStream in = jf.getInputStream(mf)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\r?\\n")) {
                if (line.startsWith("Implementation-Version:")) {
                    return line.substring("Implementation-Version:".length()).trim();
                }
            }
        } catch (Throwable ignored) {}
        return "0.0.0";
    }

    private static List<DiscoveredNeoForgeMod> topoSort(List<DiscoveredNeoForgeMod> input) {
        Map<String, DiscoveredNeoForgeMod> byId = new LinkedHashMap<>();
        for (DiscoveredNeoForgeMod m : input) byId.put(m.id(), m);
        List<DiscoveredNeoForgeMod> out = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        Set<String> visiting = new LinkedHashSet<>();
        for (DiscoveredNeoForgeMod m : input) {
            dfs(m, byId, visited, visiting, out);
        }
        return out;
    }

    private static void dfs(
        DiscoveredNeoForgeMod m,
        Map<String, DiscoveredNeoForgeMod> byId,
        Set<String> visited,
        Set<String> visiting,
        List<DiscoveredNeoForgeMod> out
    ) {
        if (visited.contains(m.id()) || visiting.contains(m.id())) return;
        visiting.add(m.id());
        for (String dep : m.depends()) {
            DiscoveredNeoForgeMod dm = byId.get(dep);
            if (dm != null) dfs(dm, byId, visited, visiting, out);
        }
        visiting.remove(m.id());
        visited.add(m.id());
        out.add(m);
    }

    private void recordFailure(String modId, String where, Throwable t) {
        String msg = modId + " (" + where + "): " + rootCauseSummary(t);
        failedMods.add(msg);
        NativeBridge.logError("[NeoForgeBootstrap] Failed: " + msg);
    }

    private static String rootCauseSummary(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String loc = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
        return root.getClass().getSimpleName() + ": " + root.getMessage() + loc;
    }

    private static void setField(Class<?> cls, Object target, String name, Object val) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static void setStaticField(Class<?> cls, String name, Object val) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, val);
    }

    private static Object defaultReturn(Class<?> ret) {
        if (ret == boolean.class) return Boolean.FALSE;
        if (ret == int.class) return 0;
        if (ret == long.class) return 0L;
        if (ret == float.class) return 0f;
        if (ret == double.class) return 0d;
        if (ret == byte.class) return (byte) 0;
        if (ret == short.class) return (short) 0;
        if (ret == char.class) return '\0';
        return null;
    }
}
