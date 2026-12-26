package dev.horizonjvm.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Resolves the player's own local Minecraft 26.4.1 client jar, runtime libraries,
 * and optional local NeoForge 26.4.1 installation without copying or redistributing
 * Mojang or NeoForged files.
 */
public final class McClasspathResolver {
    public static final String TARGET_MC_VERSION = "26.4.1";

    public record ResolvedMinecraft(Path minecraftDir, Path clientJar, List<Path> libraryJars) {}

    public record ResolvedNeoForge(
        String neoForgeVersion,
        Path patchedClientJar,
        Path neoForgeUniversalJar,
        List<Path> extraLibraries
    ) {}

    public static String targetMcVersion() {
        String env = System.getProperty("horizon.jvm.mcVersion", System.getenv("HORIZON_MC_VERSION"));
        return (env != null && !env.isBlank()) ? env.trim() : TARGET_MC_VERSION;
    }

    public static Path locateMinecraftDir() {
        String version = targetMcVersion();
        String override = System.getProperty("horizon.jvm.mcDir", System.getenv("HORIZON_MC_DIR"));
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (Files.isRegularFile(p.resolve("versions").resolve(version).resolve(version + ".jar"))) {
                return p;
            }
        }
        List<Path> candidates = new ArrayList<>();
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            candidates.add(Path.of(appData, ".minecraft"));
        }
        String home = System.getProperty("user.home", ".");
        candidates.add(Path.of(home, "curseforge", "minecraft", "Install"));
        candidates.add(Path.of(home, ".minecraft"));
        candidates.add(Path.of(home, "Library", "Application Support", "minecraft"));
        for (Path c : candidates) {
            if (Files.isRegularFile(c.resolve("versions").resolve(version).resolve(version + ".jar"))) {
                return c;
            }
        }
        if (override != null && !override.isBlank() && Files.isDirectory(Path.of(override))) {
            return Path.of(override);
        }
        for (Path c : candidates) {
            if (Files.isDirectory(c)) return c;
        }
        throw new IllegalStateException("Cannot find official Minecraft " + version + " directory. Set HORIZON_MC_DIR.");
    }

    /**
     * Locates a locally installed NeoForge runtime matching `mcVersion` (e.g. `neoforge-26.4.1.5-beta`)
     * inside `mcDir` or CurseForge's `Install/` directory. Returns null if no local NeoForge install exists.
     */
    public static ResolvedNeoForge resolveNeoForge(Path mcDir, String mcVersion) throws IOException {
        List<Path> roots = new ArrayList<>();
        if (mcDir != null) roots.add(mcDir);
        String home = System.getProperty("user.home", ".");
        Path cfInstall = Path.of(home, "curseforge", "minecraft", "Install");
        if (!roots.contains(cfInstall)) roots.add(cfInstall);
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            Path dotMc = Path.of(appData, ".minecraft");
            if (!roots.contains(dotMc)) roots.add(dotMc);
        }

        String prefix = "neoforge-" + mcVersion;
        for (Path root : roots) {
            Path versionsDir = root.resolve("versions");
            if (!Files.isDirectory(versionsDir)) continue;
            List<Path> nfDirs = new ArrayList<>();
            try (var s = Files.list(versionsDir)) {
                s.filter(p -> Files.isDirectory(p) && p.getFileName().toString().startsWith(prefix))
                    .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                    .forEach(nfDirs::add);
            }
            for (Path nfDir : nfDirs) {
                String dirName = nfDir.getFileName().toString();
                String nfVer = dirName.substring("neoforge-".length());
                Path libRoot = root.resolve("libraries");
                Path patchedJar = libRoot.resolve("net/neoforged/minecraft-client-patched")
                    .resolve(nfVer)
                    .resolve("minecraft-client-patched-" + nfVer + ".jar");
                Path universalJar = libRoot.resolve("net/neoforged/neoforge")
                    .resolve(nfVer)
                    .resolve("neoforge-" + nfVer + "-universal.jar");
                Path nfJson = nfDir.resolve(dirName + ".json");
                if (!Files.isRegularFile(patchedJar) || !Files.isRegularFile(universalJar)) continue;

                Set<Path> libs = new LinkedHashSet<>();
                if (Files.isRegularFile(nfJson)) {
                    Map<String, Object> jsonRoot = MiniJson.parseObject(Files.readString(nfJson, StandardCharsets.UTF_8));
                    List<Object> libArr = MiniJson.arr(jsonRoot, "libraries");
                    String osName = currentMojangOs();
                    if (libArr != null) {
                        for (Object entry : libArr) {
                            if (!(entry instanceof Map<?, ?> raw)) continue;
                            @SuppressWarnings("unchecked")
                            Map<String, Object> lib = (Map<String, Object>) raw;
                            if (!rulesAllow(MiniJson.arr(lib, "rules"), osName)) continue;
                            String name = MiniJson.str(lib, "name", "");
                            if (name.contains(":natives-")) continue;
                            Map<String, Object> downloads = MiniJson.obj(lib, "downloads");
                            if (downloads == null) continue;
                            Map<String, Object> artifact = MiniJson.obj(downloads, "artifact");
                            if (artifact == null) continue;
                            String relPath = MiniJson.str(artifact, "path", null);
                            if (relPath != null) {
                                Path full = libRoot.resolve(relPath.replace('/', java.io.File.separatorChar));
                                if (Files.isRegularFile(full)) libs.add(full);
                            }
                        }
                    }
                }
                return new ResolvedNeoForge(nfVer, patchedJar, universalJar, new ArrayList<>(libs));
            }
        }
        return null;
    }

    public static ResolvedMinecraft resolve(Path mcDir, String version) throws IOException {
        Path verDir = mcDir.resolve("versions").resolve(version);
        Path jar = verDir.resolve(version + ".jar");
        Path jsonPath = verDir.resolve(version + ".json");
        if (!Files.isRegularFile(jar)) {
            throw new IOException("Missing Minecraft jar: " + jar + " (install Minecraft " + version + " via official launcher)");
        }
        if (!Files.isRegularFile(jsonPath)) {
            throw new IOException("Missing Minecraft version metadata: " + jsonPath);
        }

        String osName = currentMojangOs();
        Map<String, Object> root = MiniJson.parseObject(Files.readString(jsonPath, StandardCharsets.UTF_8));
        List<Object> libs = MiniJson.arr(root, "libraries");
        Set<Path> resolved = new LinkedHashSet<>();
        Path libRoot = mcDir.resolve("libraries");

        if (libs != null) {
            for (Object entry : libs) {
                if (!(entry instanceof Map<?, ?> raw)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> lib = (Map<String, Object>) raw;
                if (!rulesAllow(MiniJson.arr(lib, "rules"), osName)) continue;

                String name = MiniJson.str(lib, "name", "");
                // Skip LWJGL native/GUI jars that are unnecessary in hollowed headless JVM mode
                if (name.contains(":natives-")) continue;

                Map<String, Object> downloads = MiniJson.obj(lib, "downloads");
                if (downloads != null) {
                    Map<String, Object> artifact = MiniJson.obj(downloads, "artifact");
                    if (artifact != null) {
                        String relPath = MiniJson.str(artifact, "path", null);
                        if (relPath != null) {
                            Path full = libRoot.resolve(relPath.replace('/', java.io.File.separatorChar));
                            if (Files.isRegularFile(full)) {
                                resolved.add(full);
                            }
                        }
                    }
                }
            }
        }
        return new ResolvedMinecraft(mcDir, jar, new ArrayList<>(resolved));
    }

    private static boolean rulesAllow(List<Object> rules, String osName) {
        if (rules == null || rules.isEmpty()) return true;
        boolean allowed = false;
        for (Object r : rules) {
            if (!(r instanceof Map<?, ?> raw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) raw;
            String action = MiniJson.str(rule, "action", "allow");
            Map<String, Object> os = MiniJson.obj(rule, "os");
            boolean matches = true;
            if (os != null) {
                String reqOs = MiniJson.str(os, "name", null);
                if (reqOs != null && !reqOs.equals(osName)) {
                    matches = false;
                }
            }
            if (matches) {
                allowed = "allow".equals(action);
            }
        }
        return allowed;
    }

    private static String currentMojangOs() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return "windows";
        if (os.contains("mac")) return "osx";
        return "linux";
    }
}
