package dev.horizonjvm.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Headless Pre-Harvester CLI for Official Horizon Launcher (Native Mod mode).
 *
 * Boots Hollowed-Out MC 26.3 once, runs AutoContentHarvester on `<instanceDir>/java-mods`,
 * packs each harvested Java mod's content overlay into a standard Horizon 0.2 flat `<id>.hmod`
 * archive in `<instanceDir>/horizon-mods/`, enables them in `<instanceDir>/horizon-mods.txt`,
 * and cleans up stale `.hmod` packs when a Java mod is removed.
 *
 * Usage:
 *   java -cp horizon-bridge-core.jar dev.horizonjvm.core.HarvestCli \
 *        <instanceDir> <adapterJar> [modsDir] [mcDir]
 */
public final class HarvestCli {
    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: HarvestCli <instanceDir> <adapterJar> [modsDir] [mcDir]");
            System.exit(2);
        }
        try {
            boolean ignoreDeps = false;
            boolean checkDepsOnly = false;
            List<String> posArgs = new ArrayList<>();
            for (String a : args) {
                if ("--ignore-deps".equals(a)) ignoreDeps = true;
                else if ("--check-deps-only".equals(a)) checkDepsOnly = true;
                else posArgs.add(a);
            }
            if (posArgs.size() < 2 && !checkDepsOnly) {
                System.err.println("Usage: HarvestCli <instanceDir> <adapterJar> [modsDir] [mcDir] [--ignore-deps]");
                System.exit(2);
            }
            Path instanceDir = Path.of(posArgs.get(0)).toAbsolutePath().normalize();
            Path adapterJar = posArgs.size() >= 2 ? Path.of(posArgs.get(1)).toAbsolutePath().normalize() : instanceDir;
            Path modsDir = (posArgs.size() >= 3 && !posArgs.get(2).isBlank())
                ? Path.of(posArgs.get(2)).toAbsolutePath().normalize()
                : instanceDir.resolve("java-mods");
            String mcDir = (posArgs.size() >= 4 && !posArgs.get(3).isBlank()) ? posArgs.get(3) : "";

            if (checkDepsOnly) {
                DepCheckResult dep = checkModDependencies(modsDir, instanceDir.resolve("horizon-jvm-bridge"));
                System.exit(dep.hasBlockingErrors() ? 3 : 0);
            }
            int code = run(instanceDir, adapterJar, modsDir, mcDir, ignoreDeps);
            System.exit(code);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    public static void run(Path instanceDir, Path adapterJar, Path modsDir, String mcDir) throws Exception {
        int code = run(instanceDir, adapterJar, modsDir, mcDir, false);
        if (code != 0) {
            throw new IllegalStateException("HarvestCli failed with exit code " + code);
        }
    }

    public static int run(Path instanceDir, Path adapterJar, Path modsDir, String mcDir, boolean ignoreDeps) throws Exception {
        Path bridgeMetaDir = instanceDir.resolve("horizon-jvm-bridge");
        Path stagingDir = instanceDir.resolve(".horizon-jvm-staging");
        Path jarsDir = instanceDir.resolve("jars");
        Path horizonModsDir = instanceDir.resolve("horizon-mods");
        Path trackerPath = bridgeMetaDir.resolve("harvested-mods.json");

        Files.createDirectories(bridgeMetaDir);
        Files.createDirectories(stagingDir);
        Files.createDirectories(jarsDir);
        Files.createDirectories(horizonModsDir);
        Files.createDirectories(modsDir);

        Set<String> previousIds = readTrackedIds(trackerPath);
        List<Path> inputJars = listInputModJars(modsDir);

        Set<String> activeIds = new LinkedHashSet<>();
        String summaryJson = "{}";

        if (!inputJars.isEmpty()) {
            DepCheckResult depCheck = checkModDependencies(modsDir, bridgeMetaDir);
            if (depCheck.hasBlockingErrors() && !ignoreDeps) {
                System.out.println("[HarvestCli] Sync paused due to missing dependencies or incompatible mods above.");
                System.out.println("[HarvestCli] Put the required Fabric " + targetMcVersion() + " .jar files in: " + modsDir);
                System.out.println("[HarvestCli] Then re-run Sync-Java-Mods.bat (or pass --ignore-deps to force).");
                return 3;
            }

            summaryJson = BridgeBootstrap.initialize(
                mcDir,
                adapterJar.toString(),
                modsDir.toString(),
                stagingDir.toString(),
                jarsDir.toString()
            );

            Map<String, Object> summary = MiniJson.parseObject(summaryJson);
            List<Object> stagedList = MiniJson.arr(summary, "staged_packages");
            if (stagedList != null) {
                for (Object item : stagedList) {
                    if (!(item instanceof String pkgPathStr) || pkgPathStr.isBlank()) continue;
                    Path pkgDir = Path.of(pkgPathStr);
                    if (!Files.isDirectory(pkgDir)) continue;
                    Path manifestFile = pkgDir.resolve("horizon-mod.toml");
                    if (!Files.isRegularFile(manifestFile)) continue;
                    if (!hasHarvestedContent(pkgDir)) continue;

                    String modId = readManifestId(manifestFile);
                    if (modId == null || modId.isBlank() || "horizon_jvm_bridge".equals(modId)) continue;

                    Path outHmod = horizonModsDir.resolve(modId + ".hmod");
                    packFlatHmod(pkgDir, outHmod);
                    activeIds.add(modId);
                    System.out.println("[HarvestCli] Packed content mod: " + outHmod.getFileName());
                }
            }
        } else {
            System.out.println("[HarvestCli] No Java mod .jar files found in " + modsDir);
        }

        // Remove stale `.hmod` packs that were previously harvested by the bridge but whose Java mod was removed
        Set<String> removedIds = new LinkedHashSet<>();
        for (String oldId : previousIds) {
            if (!activeIds.contains(oldId)) {
                Path stale = horizonModsDir.resolve(oldId + ".hmod");
                if (Files.deleteIfExists(stale)) {
                    System.out.println("[HarvestCli] Removed stale content mod: " + stale.getFileName());
                }
                removedIds.add(oldId);
            }
        }

        // Update horizon-mods.txt cleanly, preserving all user entries
        updateHorizonModsTxt(instanceDir.resolve("horizon-mods.txt"), activeIds, removedIds);

        // Stage mod GUI PNGs (assets/<ns>/textures/gui/**/*.png) into horizon-jvm-bridge/gui-sprites/
        // so Official Horizon Launcher native mods can register them via RegisterRuntimeSpritesEvent
        // even on SDK builds without GuiDraw::Texture.
        int guiSpritesCount = stageGuiSprites(
            inputJars,
            stagingDir.resolve("_nested_jars"),
            bridgeMetaDir.resolve("gui-sprites")
        );

        // Save tracker + full harvest manifest
        writeTrackedIds(trackerPath, activeIds);
        Files.writeString(bridgeMetaDir.resolve("manifest.json"), summaryJson, StandardCharsets.UTF_8);

        System.out.println(
            "[HarvestCli] Sync complete: " + activeIds.size() + " Horizon content pack(s), "
                + guiSpritesCount + " mod GUI sprite(s) ready in " + horizonModsDir
        );
        return 0;
    }

    // ---- Preflight Fabric Mod Dependency & Compatibility Checker ----

    private record ModMetaInfo(
        String id,
        String name,
        String version,
        String sourceFile,
        boolean fromUserModsDir,
        boolean nested,
        List<String> provides,
        Map<String, List<String>> depends,
        Map<String, List<String>> breaks
    ) {}

    private record DepCheckResult(
        List<String> missingDeps,
        List<String> wrongLoaders,
        List<String> wrongMcVersions,
        List<String> versionMismatches,
        List<String> conflicts
    ) {
        boolean hasBlockingErrors() {
            return !missingDeps.isEmpty() || !wrongLoaders.isEmpty() || !wrongMcVersions.isEmpty();
        }
    }

    private static String targetMcVersion() {
        return McClasspathResolver.targetMcVersion();
    }

    static DepCheckResult checkModDependencies(Path modsDir, Path bridgeMetaDir) throws IOException {
        String mcVer = targetMcVersion();
        String javaVer = String.valueOf(Runtime.version().feature());

        List<ModMetaInfo> allMods = new ArrayList<>();
        List<String> wrongLoaders = new ArrayList<>();
        List<String> missingDeps = new ArrayList<>();
        List<String> wrongMcVersions = new ArrayList<>();
        List<String> versionMismatches = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();

        Map<String, String> installedVersions = new LinkedHashMap<>();
        installedVersions.put("minecraft", mcVer);
        installedVersions.put("java", javaVer);
        installedVersions.put("fabricloader", "*");
        installedVersions.put("neoforge", mcVer);
        installedVersions.put("forge", mcVer);

        // 1. Scan HORIZON_FABRIC_API jar (if configured) so fabric-api + all nested modules count as installed
        String fapiEnv = System.getenv("HORIZON_FABRIC_API");
        if (fapiEnv != null && !fapiEnv.isBlank()) {
            Path fapiPath = Path.of(fapiEnv);
            if (Files.isRegularFile(fapiPath)) {
                inspectJarForMetadata(fapiPath, false, allMods, wrongLoaders);
            }
        }

        // 2. Scan all .jar files in modsDir (including any fabric-api jar placed directly there)
        List<Path> dirJars = new ArrayList<>();
        if (Files.isDirectory(modsDir)) {
            try (var stream = Files.list(modsDir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(dirJars::add);
            }
        }
        for (Path jarPath : dirJars) {
            inspectJarForMetadata(jarPath, true, allMods, wrongLoaders);
        }

        // 3. Build installed mod ID + `provides` registry
        for (ModMetaInfo m : allMods) {
            installedVersions.putIfAbsent(m.id(), m.version());
            for (String alias : m.provides()) {
                installedVersions.putIfAbsent(alias, m.version());
            }
            if ("fabric-api".equals(m.id()) || m.id().startsWith("fabric-api-")) {
                installedVersions.putIfAbsent("fabric", m.version());
                installedVersions.putIfAbsent("fabric-api", m.version());
            }
        }

        // 4. Validate every user-installed mod's `depends` and `breaks`
        for (ModMetaInfo m : allMods) {
            if (!m.fromUserModsDir()) continue;
            if (m.nested()) continue; // nested JiJ modules inherit parent's environment

            String label = m.name().equalsIgnoreCase(m.id())
                ? m.id()
                : (m.name() + " (" + m.id() + ")");

            for (Map.Entry<String, List<String>> dep : m.depends().entrySet()) {
                String depId = dep.getKey();
                List<String> reqs = dep.getValue();
                if ("fabricloader".equals(depId) || "neoforge".equals(depId) || "forge".equals(depId)) continue;

                String reqText = String.join(" || ", reqs);
                if ("minecraft".equals(depId)) {
                    if (!matchesAnyPredicate(mcVer, reqs)) {
                        wrongMcVersions.add(label + " [" + m.sourceFile() + "] requires Minecraft " + reqText + " (bridge runs " + mcVer + ")");
                    }
                    continue;
                }
                if ("java".equals(depId)) {
                    if (!matchesAnyPredicate(javaVer, reqs)) {
                        versionMismatches.add(label + " requires Java " + reqText + " (running Java " + javaVer + ")");
                    }
                    continue;
                }

                String installed = installedVersions.get(depId);
                if (installed == null) {
                    String hint = reqText.isEmpty() || "*".equals(reqText) ? "" : (" (" + reqText + ")");
                    missingDeps.add(label + " requires: " + depId + hint + "  [from " + m.sourceFile() + "]");
                } else if (!"*".equals(installed) && !matchesAnyPredicate(installed, reqs)) {
                    versionMismatches.add(label + " requires " + depId + " " + reqText + ", found " + installed);
                }
            }

            for (Map.Entry<String, List<String>> brk : m.breaks().entrySet()) {
                String brkId = brk.getKey();
                String installed = installedVersions.get(brkId);
                if (installed != null && !"*".equals(installed) && matchesAnyPredicate(installed, brk.getValue())) {
                    conflicts.add(label + " conflicts with installed mod: " + brkId + " (" + installed + ")");
                }
            }
        }

        // 5. Print clear human-readable diagnostics
        if (!wrongLoaders.isEmpty() || !wrongMcVersions.isEmpty() || !missingDeps.isEmpty()
            || !versionMismatches.isEmpty() || !conflicts.isEmpty()) {
            System.out.println("------------------------------------------------------------");
            System.out.println("[DEPENDENCY CHECK] Mod compatibility issues found:");
            for (String s : wrongLoaders)      System.out.println("  [WRONG LOADER] " + s);
            for (String s : wrongMcVersions)   System.out.println("  [WRONG MC]     " + s);
            for (String s : missingDeps)       System.out.println("  [MISSING DEP]  " + s);
            for (String s : versionMismatches) System.out.println("  [VERSION WARN] " + s);
            for (String s : conflicts)         System.out.println("  [CONFLICT]     " + s);
            System.out.println("------------------------------------------------------------");
        } else {
            long userCount = allMods.stream().filter(m -> m.fromUserModsDir() && !m.nested()).count();
            System.out.println("[HarvestCli] Dependency check passed for " + userCount + " Java mod(s).");
        }

        // 6. Save machine-readable report for launchers / UI
        if (bridgeMetaDir != null) {
            Files.createDirectories(bridgeMetaDir);
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", wrongLoaders.isEmpty() && wrongMcVersions.isEmpty() && missingDeps.isEmpty());
            report.put("target_mc", mcVer);
            report.put("missing_dependencies", missingDeps);
            report.put("wrong_loaders", wrongLoaders);
            report.put("wrong_mc_versions", wrongMcVersions);
            report.put("version_warnings", versionMismatches);
            report.put("conflicts", conflicts);
            Files.writeString(
                bridgeMetaDir.resolve("dependency-report.json"),
                MiniJson.stringify(report),
                StandardCharsets.UTF_8
            );
        }

        return new DepCheckResult(missingDeps, wrongLoaders, wrongMcVersions, versionMismatches, conflicts);
    }

    private static void inspectJarForMetadata(
        Path jarPath,
        boolean fromUserModsDir,
        List<ModMetaInfo> outMods,
        List<String> wrongLoaders
    ) {
        String fileName = jarPath.getFileName().toString();
        try (ZipFile zf = new ZipFile(jarPath.toFile())) {
            ZipEntry fmj = zf.getEntry("fabric.mod.json");
            ZipEntry nfToml = zf.getEntry("META-INF/neoforge.mods.toml");
            if (fmj == null && nfToml != null) {
                parseNeoForgeModToml(zf, nfToml, fileName, fromUserModsDir, outMods);
                return;
            }
            if (fmj == null) {
                if (fromUserModsDir) {
                    if (zf.getEntry("META-INF/mods.toml") != null) {
                        wrongLoaders.add(fileName + " is a legacy Forge mod (Fabric or NeoForge " + targetMcVersion() + " required)");
                    } else if (zf.getEntry("quilt.mod.json") != null) {
                        wrongLoaders.add(fileName + " is a Quilt mod (Fabric or NeoForge " + targetMcVersion() + " required)");
                    } else if (zf.getEntry("plugin.yml") != null || zf.getEntry("paper-plugin.yml") != null) {
                        wrongLoaders.add(fileName + " is a Bukkit/Paper server plugin (not a client/universal mod)");
                    }
                }
                return;
            }

            String jsonText;
            try (var in = zf.getInputStream(fmj)) {
                jsonText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Map<String, Object> root = MiniJson.parseObject(jsonText);
            ModMetaInfo meta = parseModMeta(root, fileName, fromUserModsDir, false);
            if (meta != null) outMods.add(meta);

            // Inspect nested Jar-in-Jar entries declared in `jars`
            List<Object> nestedJars = MiniJson.arr(root, "jars");
            if (nestedJars != null) {
                for (Object item : nestedJars) {
                    if (!(item instanceof Map<?, ?> map)) continue;
                    Object fileObj = map.get("file");
                    if (!(fileObj instanceof String nestedPath) || nestedPath.isBlank()) continue;
                    ZipEntry nestedEntry = zf.getEntry(nestedPath);
                    if (nestedEntry == null) continue;
                    try (var in = zf.getInputStream(nestedEntry)) {
                        inspectNestedJarBytes(in.readAllBytes(), fileName + "!" + nestedPath, fromUserModsDir, outMods, 1);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            if (fromUserModsDir) {
                wrongLoaders.add(fileName + " could not be read as a valid .jar (" + t.getMessage() + ")");
            }
        }
    }

    private static void inspectNestedJarBytes(
        byte[] jarBytes,
        String sourceLabel,
        boolean fromUserModsDir,
        List<ModMetaInfo> outMods,
        int depth
    ) throws IOException {
        if (depth > 3) return;
        Map<String, byte[]> nestedEntries = new LinkedHashMap<>();
        String fmjJson = null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if ("fabric.mod.json".equals(name)) {
                    fmjJson = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                } else if (name.startsWith("META-INF/jars/") && name.endsWith(".jar")) {
                    nestedEntries.put(name, zis.readAllBytes());
                }
            }
        }
        if (fmjJson == null) return;
        Map<String, Object> root = MiniJson.parseObject(fmjJson);
        ModMetaInfo meta = parseModMeta(root, sourceLabel, fromUserModsDir, true);
        if (meta != null) outMods.add(meta);

        List<Object> jars = MiniJson.arr(root, "jars");
        if (jars != null) {
            for (Object item : jars) {
                if (!(item instanceof Map<?, ?> map)) continue;
                Object fileObj = map.get("file");
                if (!(fileObj instanceof String nestedPath)) continue;
                byte[] childBytes = nestedEntries.get(nestedPath);
                if (childBytes != null) {
                    inspectNestedJarBytes(childBytes, sourceLabel + "!" + nestedPath, fromUserModsDir, outMods, depth + 1);
                }
            }
        }
    }

    private static ModMetaInfo parseModMeta(Map<String, Object> root, String sourceFile, boolean fromUserModsDir, boolean nested) {
        String id = MiniJson.str(root, "id", "").trim();
        if (id.isEmpty()) return null;
        String name = MiniJson.str(root, "name", id).trim();
        if (name.isEmpty()) name = id;
        String version = MiniJson.str(root, "version", "*").trim();
        if (version.isEmpty()) version = "*";

        List<String> provides = new ArrayList<>();
        List<Object> provArr = MiniJson.arr(root, "provides");
        if (provArr != null) {
            for (Object p : provArr) {
                if (p instanceof String s && !s.isBlank()) provides.add(s.trim());
            }
        }

        Map<String, List<String>> depends = parseDepMap(MiniJson.obj(root, "depends"));
        Map<String, List<String>> breaks = parseDepMap(MiniJson.obj(root, "breaks"));
        return new ModMetaInfo(id, name, version, sourceFile, fromUserModsDir, nested, provides, depends, breaks);
    }

    private static Map<String, List<String>> parseDepMap(Map<String, Object> raw) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String key = e.getKey();
            if (key == null || key.isBlank()) continue;
            List<String> preds = new ArrayList<>();
            Object val = e.getValue();
            if (val instanceof String s) {
                preds.add(s.trim());
            } else if (val instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String s && !s.isBlank()) preds.add(s.trim());
                }
            }
            if (preds.isEmpty()) preds.add("*");
            out.put(key.trim(), preds);
        }
        return out;
    }

    static boolean matchesAnyPredicate(String actualVersion, List<String> predicates) {
        if (predicates == null || predicates.isEmpty()) return true;
        for (String pred : predicates) {
            if (matchesAndPredicate(actualVersion, pred)) return true;
        }
        return false;
    }

    private static boolean matchesAndPredicate(String actualVersion, String predicate) {
        if (predicate == null) return true;
        String trimmed = predicate.trim();
        if (trimmed.isEmpty() || "*".equals(trimmed)) return true;
        // Space-separated AND clauses (e.g. ">=26.3 <26.4")
        String[] clauses = trimmed.split("\\s+");
        for (String clause : clauses) {
            if (!matchesSingleClause(actualVersion, clause)) return false;
        }
        return true;
    }

    private static boolean matchesSingleClause(String actualVersion, String clause) {
        if (clause.isEmpty() || "*".equals(clause)) return true;
        int[] actual = parseNumericTuple(actualVersion);
        if (actual == null) return true; // unparseable version: avoid false positive

        if (clause.startsWith(">=")) return compareTuples(actual, parseNumericTuple(clause.substring(2))) >= 0;
        if (clause.startsWith("<=")) return compareTuples(actual, parseNumericTuple(clause.substring(2))) <= 0;
        if (clause.startsWith(">"))  return compareTuples(actual, parseNumericTuple(clause.substring(1))) > 0;
        if (clause.startsWith("<"))  return compareTuples(actual, parseNumericTuple(clause.substring(1))) < 0;
        if (clause.startsWith("="))  return compareTuples(actual, parseNumericTuple(clause.substring(1))) == 0;

        if (clause.startsWith("~")) {
            int[] base = parseNumericTuple(clause.substring(1));
            if (base == null) return true;
            if (compareTuples(actual, base) < 0) return false;
            int[] upper = base.length >= 2
                ? new int[] { base[0], base[1] + 1, 0 }
                : new int[] { base[0] + 1, 0, 0 };
            return compareTuples(actual, upper) < 0;
        }
        if (clause.startsWith("^")) {
            int[] base = parseNumericTuple(clause.substring(1));
            if (base == null) return true;
            if (compareTuples(actual, base) < 0) return false;
            int[] upper = (base[0] == 0 && base.length >= 2)
                ? new int[] { 0, base[1] + 1, 0 }
                : new int[] { base[0] + 1, 0, 0 };
            return compareTuples(actual, upper) < 0;
        }

        // Wildcard prefix (e.g., "26.3.x", "26.3.*", "26.x")
        if (clause.endsWith(".x") || clause.endsWith(".X") || clause.endsWith(".*")) {
            String prefix = clause.substring(0, clause.length() - 2);
            int[] base = parseNumericTuple(prefix);
            if (base == null) return true;
            for (int i = 0; i < base.length; i++) {
                int av = i < actual.length ? actual[i] : 0;
                if (av != base[i]) return false;
            }
            return true;
        }

        // Handle Maven version ranges used by NeoForge mods.toml: e.g. "[26.4.1,26.5)", "[1.5.0,)", "(26.3,26.5]"
        if ((clause.startsWith("[") || clause.startsWith("(")) && (clause.endsWith("]") || clause.endsWith(")"))) {
            return matchesMavenRange(actual, clause);
        }

        int[] target = parseNumericTuple(clause);
        if (target == null) return true;
        return compareTuples(actual, target) == 0;
    }

    private static boolean matchesMavenRange(int[] actual, String range) {
        boolean incLow = range.startsWith("[");
        boolean incHigh = range.endsWith("]");
        String inner = range.substring(1, range.length() - 1).trim();
        int comma = inner.indexOf(',');
        if (comma < 0) {
            int[] exact = parseNumericTuple(inner);
            return exact == null || compareTuples(actual, exact) == 0;
        }
        String lowStr = inner.substring(0, comma).trim();
        String highStr = inner.substring(comma + 1).trim();
        if (!lowStr.isEmpty()) {
            int[] low = parseNumericTuple(lowStr);
            if (low != null) {
                int cmp = compareTuples(actual, low);
                if (incLow ? cmp < 0 : cmp <= 0) return false;
            }
        }
        if (!highStr.isEmpty()) {
            int[] high = parseNumericTuple(highStr);
            if (high != null) {
                int cmp = compareTuples(actual, high);
                if (incHigh ? cmp > 0 : cmp >= 0) return false;
            }
        }
        return true;
    }

    private static void parseNeoForgeModToml(
        ZipFile zf,
        ZipEntry nfToml,
        String fileName,
        boolean fromUserModsDir,
        List<ModMetaInfo> outMods
    ) throws IOException {
        String text;
        try (var in = zf.getInputStream(nfToml)) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String jarManifestVer = "*";
        ZipEntry mf = zf.getEntry("META-INF/MANIFEST.MF");
        if (mf != null) {
            try (var in = zf.getInputStream(mf)) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\r?\\n")) {
                    if (line.startsWith("Implementation-Version:")) {
                        jarManifestVer = line.substring("Implementation-Version:".length()).trim();
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Minimal TOML table parser for [[mods]] and [[dependencies.<modId>]]
        List<Map<String, String>> modBlocks = new ArrayList<>();
        Map<String, List<Map<String, String>>> depBlocks = new LinkedHashMap<>();
        Map<String, String> current = null;

        for (String rawLine : text.split("\\r?\\n")) {
            String line = stripTomlComment(rawLine).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[[") && line.endsWith("]]")) {
                String hdr = line.substring(2, line.length() - 2).trim();
                current = new LinkedHashMap<>();
                if ("mods".equals(hdr)) {
                    modBlocks.add(current);
                } else if (hdr.startsWith("dependencies.")) {
                    String owner = hdr.substring("dependencies.".length()).replace("\"", "").trim();
                    depBlocks.computeIfAbsent(owner, k -> new ArrayList<>()).add(current);
                } else {
                    current = null;
                }
                continue;
            }
            if (line.startsWith("[")) {
                current = null;
                continue;
            }
            if (current != null) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                        if (v.length() >= 2) v = v.substring(1, v.length() - 1);
                    }
                    current.put(k, v);
                }
            }
        }

        for (Map<String, String> mb : modBlocks) {
            String id = mb.getOrDefault("modId", "").trim();
            if (id.isEmpty()) continue;
            String name = mb.getOrDefault("displayName", id).trim();
            String ver = mb.getOrDefault("version", jarManifestVer).trim();
            if (ver.contains("${file.jarVersion}")) ver = jarManifestVer;
            if (ver.isEmpty()) ver = "*";

            Map<String, List<String>> depends = new LinkedHashMap<>();
            Map<String, List<String>> breaks = new LinkedHashMap<>();
            for (Map<String, String> db : depBlocks.getOrDefault(id, List.of())) {
                String depId = db.getOrDefault("modId", "").trim();
                if (depId.isEmpty()) continue;
                String type = db.getOrDefault("type", "").trim().toLowerCase(Locale.ROOT);
                String mandatory = db.getOrDefault("mandatory", "").trim().toLowerCase(Locale.ROOT);
                String range = db.getOrDefault("versionRange", "*").trim();
                if (range.isEmpty()) range = "*";
                boolean isRequired = "required".equals(type) || "true".equals(mandatory);
                boolean isIncompatible = "incompatible".equals(type);
                if (isRequired) {
                    depends.put(depId, List.of(range));
                } else if (isIncompatible) {
                    breaks.put(depId, List.of(range));
                }
            }
            outMods.add(new ModMetaInfo(id, name, ver, fileName, fromUserModsDir, false, List.of(), depends, breaks));
        }

        // Inspect NeoForge Jar-in-Jar (META-INF/jarjar/metadata.json)
        ZipEntry jj = zf.getEntry("META-INF/jarjar/metadata.json");
        if (jj != null) {
            try (var in = zf.getInputStream(jj)) {
                Map<String, Object> jjRoot = MiniJson.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                List<Object> jars = MiniJson.arr(jjRoot, "jars");
                if (jars != null) {
                    for (Object item : jars) {
                        if (!(item instanceof Map<?, ?> m)) continue;
                        Object pathObj = m.get("path");
                        if (!(pathObj instanceof String p) || p.isBlank()) continue;
                        ZipEntry ne = zf.getEntry(p);
                        if (ne == null) continue;
                        try (var nin = zf.getInputStream(ne)) {
                            inspectNestedNeoForgeJarBytes(nin.readAllBytes(), fileName + "!" + p, fromUserModsDir, outMods);
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void inspectNestedNeoForgeJarBytes(
        byte[] jarBytes,
        String sourceLabel,
        boolean fromUserModsDir,
        List<ModMetaInfo> outMods
    ) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("META-INF/neoforge.mods.toml".equals(e.getName())) {
                    String text = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    for (String rawLine : text.split("\\r?\\n")) {
                        String line = stripTomlComment(rawLine).trim();
                        if (line.startsWith("modId")) {
                            int eq = line.indexOf('=');
                            if (eq > 0) {
                                String id = line.substring(eq + 1).trim().replace("\"", "").replace("'", "");
                                if (!id.isEmpty()) {
                                    outMods.add(new ModMetaInfo(id, id, "*", sourceLabel, fromUserModsDir, true, List.of(), Map.of(), Map.of()));
                                }
                            }
                        }
                    }
                    return;
                }
            }
        }
    }

    private static String stripTomlComment(String line) {
        boolean inQuote = false;
        char quoteChar = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (!inQuote && (c == '"' || c == '\'')) {
                inQuote = true;
                quoteChar = c;
            } else if (inQuote && c == quoteChar && (i == 0 || line.charAt(i - 1) != '\\')) {
                inQuote = false;
            } else if (!inQuote && c == '#') {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static int[] parseNumericTuple(String ver) {
        if (ver == null) return null;
        String s = ver.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        // Strip build metadata (+...) and prerelease suffix (-...)
        int plus = s.indexOf('+');
        if (plus >= 0) s = s.substring(0, plus);
        int dash = s.indexOf('-');
        if (dash >= 0) s = s.substring(0, dash);
        if (s.isEmpty()) return null;

        String[] parts = s.split("\\.");
        List<Integer> nums = new ArrayList<>();
        for (String p : parts) {
            if (p.isEmpty() || "x".equalsIgnoreCase(p) || "*".equals(p)) break;
            String digits = p.replaceAll("[^0-9].*$", "");
            if (digits.isEmpty()) break;
            try {
                nums.add(Integer.parseInt(digits));
            } catch (NumberFormatException e) {
                break;
            }
        }
        if (nums.isEmpty()) return null;
        int[] out = new int[nums.size()];
        for (int i = 0; i < nums.size(); i++) out[i] = nums.get(i);
        return out;
    }

    private static int compareTuples(int[] a, int[] b) {
        if (a == null || b == null) return 0;
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) return Integer.compare(av, bv);
        }
        return 0;
    }

    private static int stageGuiSprites(List<Path> inputJars, Path nestedJarsDir, Path outRoot) throws IOException {
        if (Files.exists(outRoot)) {
            try (var walk = Files.walk(outRoot)) {
                List<Path> toDelete = walk.sorted(java.util.Comparator.reverseOrder()).toList();
                for (Path p : toDelete) {
                    Files.deleteIfExists(p);
                }
            }
        }
        Files.createDirectories(outRoot);

        List<Path> allJars = new ArrayList<>(inputJars);
        if (Files.isDirectory(nestedJarsDir)) {
            try (var stream = Files.list(nestedJarsDir)) {
                for (Path p : stream.toList()) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                        allJars.add(p);
                    }
                }
            }
        }

        int count = 0;
        for (Path jarPath : allJars) {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jarPath.toFile())) {
                var entries = zf.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    if (e.isDirectory()) continue;
                    String name = e.getName();
                    if (!name.startsWith("assets/") || !name.endsWith(".png")) continue;
                    int idx = name.indexOf("/textures/gui/");
                    if (idx <= "assets/".length()) continue;
                    String ns = name.substring("assets/".length(), idx);
                    if ("minecraft".equals(ns) || "horizon".equals(ns)) continue;
                    String rel = name.substring(idx + "/textures/gui/".length());
                    if (rel.isEmpty() || rel.contains("..") || rel.contains("title/background") || rel.contains("presets")) continue;

                    Path dest = outRoot.resolve(ns).resolve(rel);
                    Files.createDirectories(dest.getParent());
                    try (var in = zf.getInputStream(e)) {
                        Files.copy(in, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    count++;
                }
            } catch (IOException ignored) {
                // Skip unreadable jar
            }
        }
        return count;
    }

    private static List<Path> listInputModJars(Path modsDir) throws IOException {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(modsDir)) return out;
        try (var stream = Files.list(modsDir)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p)) {
                    String lower = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".jar") && !lower.contains("fabric-api")) {
                        out.add(p);
                    }
                }
            }
        }
        return out;
    }

    private static boolean hasHarvestedContent(Path pkgDir) throws IOException {
        if (Files.isRegularFile(pkgDir.resolve("horizon_pack.json"))) return true;
        for (String sub : new String[] { "data", "assets" }) {
            Path p = pkgDir.resolve(sub);
            if (Files.isDirectory(p)) {
                try (var s = Files.walk(p)) {
                    if (s.anyMatch(Files::isRegularFile)) return true;
                }
            }
        }
        return false;
    }

    private static String readManifestId(Path manifestFile) throws IOException {
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("id")) {
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String val = trimmed.substring(eq + 1).trim();
                    if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                        return val.substring(1, val.length() - 1);
                    }
                }
            }
        }
        return null;
    }

    /** Packs `pkgDir` as a flat Horizon 0.2 `.hmod` ZIP archive (`horizon-mod.toml` at archive root). */
    private static void packFlatHmod(Path pkgDir, Path outHmod) throws IOException {
        Path tmp = outHmod.resolveSibling(outHmod.getFileName() + ".tmp");
        try (OutputStream fos = Files.newOutputStream(tmp);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            List<Path> files;
            try (var walk = Files.walk(pkgDir)) {
                files = walk.filter(Files::isRegularFile).sorted().toList();
            }
            for (Path f : files) {
                String rel = pkgDir.relativize(f).toString().replace('\\', '/');
                ZipEntry ze = new ZipEntry(rel);
                ze.setTime(0L); // deterministic zip timestamps
                zos.putNextEntry(ze);
                Files.copy(f, zos);
                zos.closeEntry();
            }
        }
        Files.move(tmp, outHmod, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static Set<String> readTrackedIds(Path trackerPath) {
        Set<String> ids = new LinkedHashSet<>();
        if (!Files.isRegularFile(trackerPath)) return ids;
        try {
            Map<String, Object> obj = MiniJson.parseObject(Files.readString(trackerPath, StandardCharsets.UTF_8));
            List<Object> arr = MiniJson.arr(obj, "mods");
            if (arr != null) {
                for (Object o : arr) {
                    if (o instanceof String s && !s.isBlank()) ids.add(s);
                }
            }
        } catch (Throwable ignored) {}
        return ids;
    }

    private static void writeTrackedIds(Path trackerPath, Set<String> ids) throws IOException {
        StringBuilder sb = new StringBuilder("{\"mods\":[");
        boolean first = true;
        for (String id : ids) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(id.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        sb.append("]}");
        Files.writeString(trackerPath, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void updateHorizonModsTxt(Path modsTxt, Set<String> activeIds, Set<String> removedIds) throws IOException {
        List<String> lines = Files.isRegularFile(modsTxt)
            ? new ArrayList<>(Files.readAllLines(modsTxt, StandardCharsets.UTF_8))
            : new ArrayList<>();

        Map<String, Boolean> desired = new LinkedHashMap<>();
        desired.put("horizon_jvm_bridge", true);
        for (String id : activeIds) {
            desired.put(id, true);
        }

        List<String> out = new ArrayList<>();
        Set<String> written = new LinkedHashSet<>();
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("mod.") && t.contains(":")) {
                int colon = t.indexOf(':');
                String id = t.substring(4, colon).trim();
                if (removedIds.contains(id)) {
                    continue; // prune removed harvested pack
                }
                if (desired.containsKey(id)) {
                    out.add("mod." + id + ":true");
                    written.add(id);
                    continue;
                }
            }
            out.add(line);
        }
        for (String id : desired.keySet()) {
            if (!written.contains(id)) {
                out.add("mod." + id + ":true");
            }
        }
        Files.write(modsTxt, out, StandardCharsets.UTF_8);
    }
}
