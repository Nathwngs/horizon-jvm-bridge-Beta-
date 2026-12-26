package dev.horizonjvm.core;

import dev.horizonjvm.hollow.AccessWidenerTable;
import dev.horizonjvm.hollow.BytecodeTransformer;
import dev.horizonjvm.hollow.HollowClassLoader;
import dev.horizonjvm.hollow.HorizonHollowHooks;
import dev.horizonjvm.mixin.MixinEngine;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Top-level entry point called by Rust `horizon-mod-jvm` (or standalone CLI test).
 *
 * Boots the Hollowed-Out Real MC 26.3 classloader with JDK 25 Class-File API transformation,
 * discovers Java mods, loads the Fabric/NeoForge adapter inside the child classloader,
 * harvests all dynamically registered blocks/items/block entities/menus/assets into Horizon
 * content overlays automatically, and dispatches runtime Horizon hooks into the JVM.
 */
public final class BridgeBootstrap {
    private static volatile HollowClassLoader hollowLoader;
    private static volatile Object fabricRuntimeInstance;
    private static volatile Class<?> fabricRuntimeClass;
    private static volatile String lastHarvestJson = "{}";

    public static synchronized String initialize(
        String mcDirPath,
        String adapterJarPath,
        String modsDirPath,
        String stagingDirPath,
        String jarsStoreDirPath
    ) throws Exception {
        Path mcDir = (mcDirPath != null && !mcDirPath.isBlank())
            ? Path.of(mcDirPath)
            : McClasspathResolver.locateMinecraftDir();
        String mcVersion = McClasspathResolver.targetMcVersion();
        Path modsDir = Path.of(modsDirPath);
        boolean needNeoForge = hasNeoForgeMods(modsDir);
        McClasspathResolver.ResolvedMinecraft mc = McClasspathResolver.resolve(mcDir, mcVersion);
        McClasspathResolver.ResolvedNeoForge nf = needNeoForge
            ? McClasspathResolver.resolveNeoForge(mcDir, mcVersion)
            : null;
        NativeBridge.logInfo(
            "Resolved official Minecraft " + mcVersion + ": " + mc.clientJar()
                + " + " + mc.libraryJars().size() + " real libraries"
                + (nf != null ? (" + NeoForge " + nf.neoForgeVersion()) : "")
        );

        AccessWidenerTable awTable = new AccessWidenerTable();
        BytecodeTransformer transformer = new BytecodeTransformer(awTable);
        MixinEngine mixinEngine = new MixinEngine(awTable, transformer);

        List<Path> cp = new ArrayList<>();
        Path adapterJar = Path.of(adapterJarPath);
        if (!Files.isRegularFile(adapterJar)) {
            throw new IllegalStateException("Missing adapter jar: " + adapterJar);
        }
        cp.add(adapterJar);
        // Optional NeoForge adapter jar sitting beside adapter-fabric.jar (only when NeoForge is active)
        if (nf != null) {
            Path nfAdapterJar = adapterJar.resolveSibling("horizon-adapter-neoforge.jar");
            if (Files.isRegularFile(nfAdapterJar)) {
                cp.add(nfAdapterJar);
            }
            cp.add(nf.neoForgeUniversalJar());
            cp.add(nf.patchedClientJar());
            cp.addAll(nf.extraLibraries());
        } else {
            cp.add(mc.clientJar());
        }
        for (Path lib : mc.libraryJars()) {
            if (!cp.contains(lib)) cp.add(lib);
        }

        hollowLoader = new HollowClassLoader(cp, transformer, BridgeBootstrap.class.getClassLoader());
        Thread.currentThread().setContextClassLoader(hollowLoader);

        // Pre-scan all mod jars + Fabric API + nested jars for AccessWideners and Mixin weaves
        // BEFORE loading FabricBridgeRuntime (whose bytecode verification loads Entity/Level/ServerPlayer).
        Path stagingDir = Path.of(stagingDirPath);
        Path nestedJarsDir = stagingDir.resolve("nested-jars");
        Files.createDirectories(nestedJarsDir);
        prescanAllModJars(modsDir, nestedJarsDir, hollowLoader, awTable, mixinEngine);

        fabricRuntimeClass = hollowLoader.loadClass("dev.horizonjvm.fabric.FabricBridgeRuntime");
        fabricRuntimeInstance = fabricRuntimeClass
            .getMethod("bootstrap", HollowClassLoader.class, AccessWidenerTable.class, MixinEngine.class, Path.class, Path.class, Path.class)
            .invoke(
                null,
                hollowLoader,
                awTable,
                mixinEngine,
                Path.of(modsDirPath),
                Path.of(stagingDirPath),
                Path.of(jarsStoreDirPath)
            );

        lastHarvestJson = (String) fabricRuntimeClass
            .getMethod("getSummaryJson")
            .invoke(fabricRuntimeInstance);
        NativeBridge.logInfo("Horizon JVM Bridge initialized. Transformed classes so far: " + transformer.transformedClassCount());
        return lastHarvestJson;
    }

    private static boolean hasNeoForgeMods(Path modsDir) {
        if (modsDir == null || !Files.isDirectory(modsDir)) return false;
        try (var stream = Files.list(modsDir)) {
            List<Path> jars = stream
                .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                .toList();
            for (Path jarPath : jars) {
                try (JarFile jf = new JarFile(jarPath.toFile())) {
                    if (jf.getJarEntry("META-INF/neoforge.mods.toml") != null) {
                        return true;
                    }
                } catch (IOException ignored) {}
            }
        } catch (IOException ignored) {}
        return false;
    }

    private static void prescanAllModJars(
        Path modsDir,
        Path nestedJarsDir,
        HollowClassLoader loader,
        AccessWidenerTable awTable,
        MixinEngine mixinEngine
    ) throws IOException {
        List<Path> jarPaths = new ArrayList<>();
        String fapiEnv = System.getenv("HORIZON_FABRIC_API");
        if (fapiEnv != null && !fapiEnv.isBlank()) {
            Path fapiPath = Path.of(fapiEnv);
            if (Files.isRegularFile(fapiPath)) {
                jarPaths.add(fapiPath);
            }
        }
        if (Files.isDirectory(modsDir)) {
            try (var stream = Files.list(modsDir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .forEach(jarPaths::add);
            }
        }
        for (Path jarPath : jarPaths) {
            prescanModJar(jarPath, nestedJarsDir, loader, awTable, mixinEngine);
        }
    }

    private static void prescanModJar(
        Path jarPath,
        Path nestedJarsDir,
        HollowClassLoader loader,
        AccessWidenerTable awTable,
        MixinEngine mixinEngine
    ) throws IOException {
        loader.addJar(jarPath);
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            List<JarEntry> nestedJars = new ArrayList<>();
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String name = e.getName();
                if ((name.startsWith("META-INF/jars/") || name.startsWith("META-INF/jarjar/"))
                    && name.endsWith(".jar") && !e.isDirectory()) {
                    nestedJars.add(e);
                }
            }
            for (JarEntry nested : nestedJars) {
                String fileName = Path.of(nested.getName()).getFileName().toString();
                Path extracted = nestedJarsDir.resolve(fileName);
                try (InputStream in = jar.getInputStream(nested)) {
                    Files.write(extracted, in.readAllBytes());
                }
                prescanModJar(extracted, nestedJarsDir, loader, awTable, mixinEngine);
            }

            // NeoForge [[mixins]], [[accessTransformers]] & META-INF/accesstransformer.cfg pre-scan
            JarEntry defaultAt = jar.getJarEntry("META-INF/accesstransformer.cfg");
            if (defaultAt != null) {
                try (InputStream in = jar.getInputStream(defaultAt)) {
                    awTable.parseNeoForgeAccessTransformer(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (Throwable ignored) {}
            }
            JarEntry nfToml = jar.getJarEntry("META-INF/neoforge.mods.toml");
            if (nfToml != null) {
                try (InputStream in = jar.getInputStream(nfToml)) {
                    String toml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    String modIdGuess = jarPath.getFileName().toString();
                    String section = "";
                    for (String raw : toml.split("\\r?\\n")) {
                        String line = raw.trim();
                        if (line.startsWith("#") || line.isEmpty()) continue;
                        if (line.startsWith("[[")) {
                            section = line;
                            continue;
                        }
                        if (line.startsWith("[")) { section = ""; continue; }
                        if (section.startsWith("[[mixins]]") && line.startsWith("config")) {
                            int eq = line.indexOf('=');
                            if (eq > 0) {
                                String cfg = line.substring(eq + 1).trim().replace("\"", "").replace("'", "");
                                if (!cfg.isBlank()) mixinEngine.scanJarMixinConfig(modIdGuess, jar, cfg);
                            }
                        } else if (section.startsWith("[[accessTransformers]]") && line.startsWith("file")) {
                            int eq = line.indexOf('=');
                            if (eq > 0) {
                                String atFile = line.substring(eq + 1).trim().replace("\"", "").replace("'", "");
                                JarEntry ae = jar.getJarEntry(atFile);
                                if (ae != null) {
                                    try (InputStream ain = jar.getInputStream(ae)) {
                                        awTable.parseNeoForgeAccessTransformer(new String(ain.readAllBytes(), StandardCharsets.UTF_8));
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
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
            if (!isFabricApi) {
                List<Object> rawMixins = MiniJson.arr(fmj, "mixins");
                if (rawMixins != null) {
                    for (Object mx : rawMixins) {
                        String cfg = null;
                        if (mx instanceof String s) cfg = s;
                        else if (mx instanceof Map<?, ?> m && m.get("config") instanceof String s) cfg = s;
                        if (cfg != null && !cfg.isBlank()) {
                            mixinEngine.scanJarMixinConfig(id, jar, cfg);
                        }
                    }
                }
            }
        }
    }

    public static String getSubscribedHooksCsv() throws Exception {
        if (fabricRuntimeInstance == null) return "";
        return (String) fabricRuntimeClass.getMethod("getSubscribedHooksCsv").invoke(fabricRuntimeInstance);
    }

    public static String getHarvestSummaryJson() {
        return lastHarvestJson;
    }

    public static void dispatchServerLifecycle(String phase, boolean dedicated) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onServerLifecycle", String.class, boolean.class)
                .invoke(fabricRuntimeInstance, phase, dedicated);
        }
    }

    public static void dispatchServerTick(boolean post) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onServerTick", boolean.class)
                .invoke(fabricRuntimeInstance, post);
        }
    }

    public static boolean dispatchServerChat(int playerId, long uuidHi, long uuidLo, String username, String rawText) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Boolean) fabricRuntimeClass
                .getMethod("onServerChat", int.class, long.class, long.class, String.class, String.class)
                .invoke(fabricRuntimeInstance, playerId, uuidHi, uuidLo, username, rawText);
        }
    }

    public static boolean dispatchBreakBlock(String dimension, int x, int y, int z, String blockStateSpec, int playerId, long uuidHi, long uuidLo) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Boolean) fabricRuntimeClass
                .getMethod("onBreakBlock", String.class, int.class, int.class, int.class, String.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, x, y, z, blockStateSpec, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchUseBlock(String dimension, int x, int y, int z, int faceOrdinal, String blockStateSpec, int handOrdinal, int playerId, long uuidHi, long uuidLo) throws Exception {
        if (fabricRuntimeInstance == null) return "PASS";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onUseBlock", String.class, int.class, int.class, int.class, int.class, String.class, int.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, x, y, z, faceOrdinal, blockStateSpec, handOrdinal, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchUseBlockEx(
        String dimension, int x, int y, int z, int faceOrdinal,
        String itemId, int count, int damage, String patchSnbt,
        int handOrdinal, int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "{\"result\":\"PASS\"}";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onUseBlockEx", String.class, int.class, int.class, int.class, int.class, String.class, int.class, int.class, String.class, int.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, x, y, z, faceOrdinal, itemId, count, damage, patchSnbt, handOrdinal, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchUseItem(String dimension, int handOrdinal, String itemId, int count, int playerId, long uuidHi, long uuidLo) throws Exception {
        if (fabricRuntimeInstance == null) return "PASS";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onUseItem", String.class, int.class, String.class, int.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchUseItemEx(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "{\"result\":\"PASS\"}";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onUseItemEx", String.class, int.class, String.class, int.class, int.class, String.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, damage, patchSnbt, playerId, uuidHi, uuidLo);
        }
    }

    public static int dispatchItemUseDuration(String itemId, int count, int damage, String patchSnbt) throws Exception {
        if (fabricRuntimeInstance == null) return 0;
        return (Integer) fabricRuntimeClass
            .getMethod("getItemUseDuration", String.class, int.class, int.class, String.class)
            .invoke(fabricRuntimeInstance, itemId, count, damage, patchSnbt);
    }

    public static int dispatchItemUseAnimation(String itemId, int count, int damage, String patchSnbt) throws Exception {
        if (fabricRuntimeInstance == null) return 0;
        return (Integer) fabricRuntimeClass
            .getMethod("getItemUseAnimation", String.class, int.class, int.class, String.class)
            .invoke(fabricRuntimeInstance, itemId, count, damage, patchSnbt);
    }

    public static String dispatchItemUseStart(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "{\"cancel\":false}";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onItemUseStart", String.class, int.class, String.class, int.class, int.class, String.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, damage, patchSnbt, playerId, uuidHi, uuidLo);
        }
    }

    public static void dispatchItemUseTick(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int remaining, int playerId, long uuidHi, long uuidLo,
        double px, double py, double pz, float yaw, float pitch
    ) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onItemUseTick", String.class, int.class, String.class, int.class, int.class, String.class, int.class, int.class, long.class, long.class, double.class, double.class, double.class, float.class, float.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, damage, patchSnbt, remaining, playerId, uuidHi, uuidLo, px, py, pz, yaw, pitch);
        }
    }

    public static String dispatchItemReleaseUsing(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int timeLeft, int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "{\"used\":false}";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onItemReleaseUsing", String.class, int.class, String.class, int.class, int.class, String.class, int.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, damage, patchSnbt, timeLeft, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchItemUseFinish(
        String dimension, int handOrdinal, String itemId, int count, int damage, String patchSnbt,
        int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "{\"changed\":false}";
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (String) fabricRuntimeClass
                .getMethod("onItemUseFinish", String.class, int.class, String.class, int.class, int.class, String.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, handOrdinal, itemId, count, damage, patchSnbt, playerId, uuidHi, uuidLo);
        }
    }

    public static String dispatchItemTooltip(
        String itemId, int count, int damage, String patchSnbt, boolean advanced, boolean creative
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "[]";
        return (String) fabricRuntimeClass
            .getMethod("getItemTooltip", String.class, int.class, int.class, String.class, boolean.class, boolean.class)
            .invoke(fabricRuntimeInstance, itemId, count, damage, patchSnbt, advanced, creative);
    }

    public static boolean dispatchLivingDeath(String dimension, int entityId, String entityKind, String damageType) throws Exception {
        return dispatchLivingDeath(dimension, entityId, 0L, entityId, entityKind, damageType);
    }

    public static boolean dispatchLivingDeath(
        String dimension, int entityId, long uuidHi, long uuidLo, String entityKind, String damageType
    ) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Boolean) fabricRuntimeClass
                .getMethod("onLivingDeath", String.class, int.class, long.class, long.class, String.class, String.class)
                .invoke(fabricRuntimeInstance, dimension, entityId, uuidHi, uuidLo, entityKind, damageType);
        }
    }

    public static void dispatchPlayerConnection(boolean join, int playerId, long uuidHi, long uuidLo, String name) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onPlayerConnection", boolean.class, int.class, long.class, long.class, String.class)
                .invoke(fabricRuntimeInstance, join, playerId, uuidHi, uuidLo, name);
        }
    }

    public static boolean dispatchCommand(String commandLine, int senderId, long uuidHi, long uuidLo, String senderName) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Boolean) fabricRuntimeClass
                .getMethod("onCommand", String.class, int.class, long.class, long.class, String.class)
                .invoke(fabricRuntimeInstance, commandLine, senderId, uuidHi, uuidLo, senderName);
        }
    }

    public static void dispatchPlaceBlock(
        String dimension, int x, int y, int z, String blockStateSpec, String itemId, int playerId, long uuidHi, long uuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onPlaceBlock", String.class, int.class, int.class, int.class, String.class, String.class, int.class, long.class, long.class)
                .invoke(fabricRuntimeInstance, dimension, x, y, z, blockStateSpec, itemId, playerId, uuidHi, uuidLo);
        }
    }

    public static void dispatchMenuClick(long uuidHi, long uuidLo, int window, int slot, int button, int mode) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onMenuClick", long.class, long.class, int.class, int.class, int.class, int.class)
                .invoke(fabricRuntimeInstance, uuidHi, uuidLo, window, slot, button, mode);
        }
    }

    public static void dispatchMenuClosed(long uuidHi, long uuidLo, int window) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onMenuClosed", long.class, long.class, int.class)
                .invoke(fabricRuntimeInstance, uuidHi, uuidLo, window);
        }
    }

    public static void dispatchEditScreenSubmit(long uuidHi, long uuidLo, String newText) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onEditScreenSubmit", long.class, long.class, String.class)
                .invoke(fabricRuntimeInstance, uuidHi, uuidLo, newText);
        }
    }

    public static String dispatchClientScreenRender(int guiWidth, int guiHeight, int mouseX, int mouseY, float partialTick) throws Exception {
        if (fabricRuntimeInstance == null) return "[]";
        return (String) fabricRuntimeClass
            .getMethod("onClientScreenRender", int.class, int.class, int.class, int.class, float.class)
            .invoke(fabricRuntimeInstance, guiWidth, guiHeight, mouseX, mouseY, partialTick);
    }

    public static void dispatchClientScreenTick() throws Exception {
        if (fabricRuntimeInstance == null) return;
        fabricRuntimeClass.getMethod("onClientScreenTick").invoke(fabricRuntimeInstance);
    }

    public static boolean dispatchClientScreenMouse(double mouseX, double mouseY, int button, boolean pressed) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        return (Boolean) fabricRuntimeClass
            .getMethod("onClientScreenMouse", double.class, double.class, int.class, boolean.class)
            .invoke(fabricRuntimeInstance, mouseX, mouseY, button, pressed);
    }

    public static boolean dispatchClientScreenScroll(double mouseX, double mouseY, double dx, double dy) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        return (Boolean) fabricRuntimeClass
            .getMethod("onClientScreenScroll", double.class, double.class, double.class, double.class)
            .invoke(fabricRuntimeInstance, mouseX, mouseY, dx, dy);
    }

    public static boolean dispatchClientScreenKey(int glfwKey, int scanCode, int modifiers, boolean pressed) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        return (Boolean) fabricRuntimeClass
            .getMethod("onClientScreenKey", int.class, int.class, int.class, boolean.class)
            .invoke(fabricRuntimeInstance, glfwKey, scanCode, modifiers, pressed);
    }

    public static boolean dispatchClientScreenChar(int codePoint) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        return (Boolean) fabricRuntimeClass
            .getMethod("onClientScreenChar", int.class)
            .invoke(fabricRuntimeInstance, codePoint);
    }

    public static void dispatchClientScreenClosed() throws Exception {
        if (fabricRuntimeInstance == null) return;
        fabricRuntimeClass.getMethod("onClientScreenClosed").invoke(fabricRuntimeInstance);
    }

    public static void dispatchVanillaScreenInit(
        String screenId, boolean hasMenu, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight
    ) throws Exception {
        if (fabricRuntimeInstance == null) return;
        fabricRuntimeClass
            .getMethod(
                "onVanillaScreenInit",
                String.class, boolean.class, int.class, int.class, int.class, int.class, int.class, int.class
            )
            .invoke(fabricRuntimeInstance, screenId, hasMenu, guiWidth, guiHeight, leftPos, topPos, imageWidth, imageHeight);
    }

    public static String dispatchVanillaScreenRender(
        String screenId, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight,
        int mouseX, int mouseY, float partialTick
    ) throws Exception {
        if (fabricRuntimeInstance == null) return "[]";
        return (String) fabricRuntimeClass
            .getMethod(
                "onVanillaScreenRender",
                String.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, float.class
            )
            .invoke(fabricRuntimeInstance, screenId, guiWidth, guiHeight, leftPos, topPos, imageWidth, imageHeight, mouseX, mouseY, partialTick);
    }

    public static boolean dispatchVanillaScreenMouse(
        String screenId, double mouseX, double mouseY, int button, boolean pressed
    ) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        return (Boolean) fabricRuntimeClass
            .getMethod("onVanillaScreenMouse", String.class, double.class, double.class, int.class, boolean.class)
            .invoke(fabricRuntimeInstance, screenId, mouseX, mouseY, button, pressed);
    }

    public static void dispatchVanillaScreenClosed(String screenId) throws Exception {
        if (fabricRuntimeInstance == null) return;
        fabricRuntimeClass
            .getMethod("onVanillaScreenClosed", String.class)
            .invoke(fabricRuntimeInstance, screenId);
    }

    public static void dispatchNewChunk(
        String dimension, int chunkX, int chunkZ, long worldSeed, int surfaceY, String biomeId
    ) throws Exception {
        if (fabricRuntimeInstance == null) return;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            fabricRuntimeClass
                .getMethod("onNewChunk", String.class, int.class, int.class, long.class, int.class, String.class)
                .invoke(fabricRuntimeInstance, dimension, chunkX, chunkZ, worldSeed, surfaceY, biomeId);
        }
    }

    public static int dispatchItemPickup(
        String dimension, int entityId, double x, double y, double z,
        String itemId, int count, int damage, String patchSnbt, int pickupDelay, int age,
        long playerUuidHi, long playerUuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return 0;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Integer) fabricRuntimeClass
                .getMethod(
                    "onItemPickup",
                    String.class, int.class, double.class, double.class, double.class,
                    String.class, int.class, int.class, String.class, int.class, int.class,
                    long.class, long.class
                )
                .invoke(
                    fabricRuntimeInstance,
                    dimension, entityId, x, y, z, itemId, count, damage, patchSnbt, pickupDelay, age,
                    playerUuidHi, playerUuidLo
                );
        }
    }

    public static boolean dispatchXpPickup(
        String dimension, int orbId, double x, double y, double z, int value, int count,
        long playerUuidHi, long playerUuidLo
    ) throws Exception {
        if (fabricRuntimeInstance == null) return false;
        try (var ignored = HorizonHollowHooks.enterServerSide()) {
            return (Boolean) fabricRuntimeClass
                .getMethod(
                    "onXpPickup",
                    String.class, int.class, double.class, double.class, double.class, int.class, int.class,
                    long.class, long.class
                )
                .invoke(
                    fabricRuntimeInstance,
                    dimension, orbId, x, y, z, value, count, playerUuidHi, playerUuidLo
                );
        }
    }

    /** Standalone CLI entrypoint to verify bootstrapping + harvesting + event dispatch without Rust. */
    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.println("Usage: BridgeBootstrap <mcDir|auto> <adapterJar> <modsDir> <stagingDir> [jarsStoreDir]");
            System.exit(1);
        }
        String mcDir = "auto".equalsIgnoreCase(args[0]) ? "" : args[0];
        String jarsStore = args.length >= 5 ? args[4] : Path.of(args[3]).resolve("jars").toString();
        String summary = initialize(mcDir, args[1], args[2], args[3], jarsStore);
        System.out.println("=== HARVEST SUMMARY ===");
        System.out.println(summary);
        System.out.println("=== SUBSCRIBED HOOKS ===");
        System.out.println(getSubscribedHooksCsv());

        // Exercise live event dispatch against loaded Fabric mods
        dispatchServerLifecycle("starting", false);
        dispatchServerLifecycle("started", false);
        dispatchServerTick(false);
        dispatchServerTick(true);
        boolean chatCancelled = dispatchServerChat(1, 0L, 1L, "TestPlayer", "hello from bridge!");
        System.out.println("chatCancelled=" + chatCancelled);
        String useRes = dispatchUseBlock("minecraft:overworld", 0, 64, 0, 1, "minecraft:stone", 0, 1, 0L, 1L);
        System.out.println("useBlockResult=" + useRes);
        boolean deathCancelled = dispatchLivingDeath("minecraft:overworld", 1, "minecraft:player", "minecraft:generic");
        System.out.println("deathCancelled=" + deathCancelled);
        boolean cmdRan = dispatchCommand("rubyinfo", 1, 0L, 1L, "TestPlayer");
        System.out.println("cmdRan=" + cmdRan);
        System.out.println("mockMessages=" + NativeBridge.takeMockMessages());
    }
}
