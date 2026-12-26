package dev.horizonjvm.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Low-level JNI bridge between the embedded JVM and Rust crate `horizon-mod-jvm`.
 *
 * Writes all bridge diagnostics and live gameplay events to both real-time stdout/stderr
 * and `<game_dir>/logs/horizon-jvm-bridge.log` so users and developers can watch every
 * mod load, placement, interaction, menu open, and teleport live.
 */
public final class NativeBridge {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static volatile boolean nativeConnected = false;
    private static volatile Path logFilePath = null;
    private static final Object LOG_LOCK = new Object();

    // Standalone/mock state used only when running outside Rust Horizon process
    private static final Map<String, String> MOCK_BLOCKS = new ConcurrentHashMap<>();
    private static final List<String> MOCK_MESSAGES = new ArrayList<>();

    public static void markNativeConnected() {
        nativeConnected = true;
    }

    public static boolean isNativeConnected() {
        return nativeConnected;
    }

    public static void initLogFile(Path path) {
        if (path == null) return;
        synchronized (LOG_LOCK) {
            try {
                if (path.getParent() != null) {
                    Files.createDirectories(path.getParent());
                }
                String header = "=== Horizon JVM Bridge Log started at " + LocalTime.now().format(TIME_FMT) + " ===\n";
                Files.writeString(path, header, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                logFilePath = path;
            } catch (IOException ignored) {}
        }
    }

    private static void appendLogFile(String level, String msg) {
        String line = "[" + LocalTime.now().format(TIME_FMT) + "] [horizon-jvm/" + level + "] " + msg;
        Path path = logFilePath;
        if (path != null) {
            synchronized (LOG_LOCK) {
                try {
                    Files.writeString(path, line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
                } catch (IOException ignored) {}
            }
        }
        if (!nativeConnected) {
            if ("ERROR".equals(level)) {
                System.err.println(line);
            } else {
                System.out.println(line);
            }
        }
    }

    // ---- Native methods registered by Rust `horizon-mod-jvm` via JNI RegisterNatives ----

    public static native void nativeLog(int level, String message);

    public static native String nativeGetBlockState(String dimension, int x, int y, int z);

    public static native boolean nativeSetBlockState(String dimension, int x, int y, int z, String stateSpec, int flags);

    public static native boolean nativePlayerTell(long uuidHi, long uuidLo, String plainOrJsonText, boolean overlay);

    public static native boolean nativeServerBroadcast(String plainOrJsonText);

    public static native float nativeLivingGetHealth(String dimension, int entityId);

    public static native boolean nativeLivingSetHealth(String dimension, int entityId, float health);

    public static native boolean nativeGiveItem(long uuidHi, long uuidLo, String itemId, int count);

    public static native boolean nativeGiveItemWithMeta(
        long uuidHi, long uuidLo, String itemId, int count, String customName, String loreJson, boolean glint
    );

    public static native boolean nativeGiveItemFull(
        long uuidHi, long uuidLo, String itemId, int count, int damage, String patchSnbt, boolean glint
    );

    public static native boolean nativeSetHandItem(
        long uuidHi, long uuidLo, int handOrd, String itemId, int count, int damage, String patchSnbt, boolean glint
    );

    public static native boolean nativeSetItemCooldown(long uuidHi, long uuidLo, String group, int ticks);

    public static native boolean nativeRemoveItemCooldown(long uuidHi, long uuidLo, String group);

    public static native boolean nativeIsPlayerCreative(long uuidHi, long uuidLo);

    public static native String nativeGetPlayerVitals(long uuidHi, long uuidLo);

    public static native boolean nativeSetPlayerExperience(long uuidHi, long uuidLo, int level, int pointsInLevel);

    public static native boolean nativeSetPlayerFood(
        long uuidHi, long uuidLo, int foodLevel, float saturation, float exhaustion
    );

    public static native String nativeFindSurface(String dimension, int x, int z);

    public static native String nativeGetPlayerInventoryJson(long uuidHi, long uuidLo);

    public static native boolean nativeSetInventorySlot(
        long uuidHi, long uuidLo, int slot, String itemId, int count, int damage, String patchSnbt, boolean glint
    );

    public static native boolean nativeSpawnItemEntity(
        String dimension, double x, double y, double z,
        String itemId, int count, int damage, String patchSnbt, boolean glint
    );

    public static native boolean nativeRegisterCommand(String name, String description);

    public static native byte[] nativeWireCall(String callName, byte[] argsWire);

    public static native boolean nativeTeleportEntity(
        long uuidHi, long uuidLo, String dimension, double x, double y, double z, float yaw, float pitch
    );

    public static native int nativeOpenChestMenu(
        long uuidHi, long uuidLo, int rows, String title, String slotsJson
    );

    public static native void nativeCloseMenu(long uuidHi, long uuidLo);

    public static native void nativeOpenEditScreen(
        long uuidHi, long uuidLo, String title, String initialText, String subtitle, String candidatesJson
    );

    public static native void nativeOpenSelectionScreen(
        long uuidHi, long uuidLo, String title, String subtitle, String entriesJson
    );

    public static native void nativeSetClientScreenOpen(boolean open);

    public static native String nativeGetPlayerPos(long uuidHi, long uuidLo);

    public static native boolean nativePlaySound(
        String dimension, String soundId, double x, double y, double z, float volume, float pitch
    );

    public static native boolean nativeSpawnParticles(
        String dimension, String particleId, double x, double y, double z,
        double dx, double dy, double dz, double speed, int count
    );

    public static native String nativeQueryItemEntities(
        String dimension, double minX, double minY, double minZ, double maxX, double maxY, double maxZ
    );

    public static native String nativeQueryXpOrbs(
        String dimension, double minX, double minY, double minZ, double maxX, double maxY, double maxZ
    );

    public static native boolean nativeUpdateItemEntity(
        int entityId, String itemId, int count, int damage, String patchSnbt, boolean glint
    );

    public static native boolean nativeDiscardEntity(int entityId);

    // ---- Safe wrappers (work both in live Horizon and standalone tests) ----

    public static void logInfo(String msg) {
        appendLogFile("INFO", msg);
        if (nativeConnected) {
            nativeLog(2, msg);
        }
    }

    public static void logEvent(String msg) {
        appendLogFile("EVENT", msg);
        if (nativeConnected) {
            nativeLog(2, "[EVENT] " + msg);
        }
    }

    public static void logWarn(String msg) {
        appendLogFile("WARN", msg);
        if (nativeConnected) {
            nativeLog(1, msg);
        }
    }

    public static void logError(String msg) {
        appendLogFile("ERROR", msg);
        if (nativeConnected) {
            nativeLog(0, msg);
        }
    }

    public static String getBlockStateSpec(String dimension, int x, int y, int z) {
        String spec = getBlockStateSpecOrNull(dimension, x, y, z);
        return (spec != null && !spec.isEmpty()) ? spec : "minecraft:air";
    }

    /**
     * Returns the exact Horizon BlockState string if the chunk/dimension is loaded (including
     * `"minecraft:air"` for loaded air blocks), or `null` if the chunk/dimension is NOT loaded.
     */
    public static String getBlockStateSpecOrNull(String dimension, int x, int y, int z) {
        if (nativeConnected) {
            String spec = nativeGetBlockState(dimension, x, y, z);
            return (spec != null && !spec.isEmpty()) ? spec : null;
        }
        return MOCK_BLOCKS.get(dimension + "@" + x + "," + y + "," + z);
    }

    public static void clearMockBlocks(String dimension) {
        if (dimension == null || dimension.isBlank()) {
            MOCK_BLOCKS.clear();
            return;
        }
        String prefix = dimension + "@";
        MOCK_BLOCKS.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public record SurfaceInfo(int y, String biomeId) {}

    private static final Map<String, SurfaceInfo> MOCK_SURFACES = new ConcurrentHashMap<>();

    public static void setMockSurface(String dimension, int surfaceY, String biomeId) {
        String dim = (dimension != null && !dimension.isBlank()) ? dimension : "minecraft:overworld";
        MOCK_SURFACES.put(dim, new SurfaceInfo(surfaceY, biomeId != null ? biomeId : "minecraft:plains"));
    }

    public static SurfaceInfo findSurface(String dimension, int x, int z) {
        String dim = (dimension != null && !dimension.isBlank()) ? dimension : "minecraft:overworld";
        if (nativeConnected) {
            String raw = nativeFindSurface(dim, x, z);
            if (raw != null && !raw.isBlank()) {
                int comma = raw.indexOf(',');
                try {
                    if (comma > 0) {
                        int y = Integer.parseInt(raw.substring(0, comma));
                        String biome = raw.substring(comma + 1);
                        return new SurfaceInfo(y, biome.isBlank() ? "minecraft:plains" : biome);
                    }
                    return new SurfaceInfo(Integer.parseInt(raw), "minecraft:plains");
                } catch (NumberFormatException ignored) {}
            }
            return new SurfaceInfo(64, "minecraft:plains");
        }
        SurfaceInfo mock = MOCK_SURFACES.get(dim);
        if (mock != null) return mock;
        // Scan mock blocks top-down for a solid surface
        for (int y = 128; y >= -60; y--) {
            String s = MOCK_BLOCKS.get(dim + "@" + x + "," + y + "," + z);
            if (s != null && !s.isEmpty() && !"minecraft:air".equals(s) && !"minecraft:water".equals(s)) {
                return new SurfaceInfo(y + 1, "minecraft:plains");
            }
        }
        return new SurfaceInfo(64, "minecraft:plains");
    }

    public static boolean setBlockStateSpec(String dimension, int x, int y, int z, String stateSpec, int flags) {
        if (nativeConnected) {
            return nativeSetBlockState(dimension, x, y, z, stateSpec, flags);
        }
        MOCK_BLOCKS.put(dimension + "@" + x + "," + y + "," + z, stateSpec);
        return true;
    }

    public static boolean playerTell(long uuidHi, long uuidLo, String text, boolean overlay) {
        if (nativeConnected) {
            return nativePlayerTell(uuidHi, uuidLo, text, overlay);
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("tell(" + uuidHi + "," + uuidLo + "): " + text);
        }
        return true;
    }

    public static boolean serverBroadcast(String text) {
        if (nativeConnected) {
            return nativeServerBroadcast(text);
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("broadcast: " + text);
        }
        return true;
    }

    public static float livingGetHealth(String dimension, int entityId) {
        if (nativeConnected) {
            return nativeLivingGetHealth(dimension, entityId);
        }
        return 20.0f;
    }

    public static boolean livingSetHealth(String dimension, int entityId, float health) {
        if (nativeConnected) {
            return nativeLivingSetHealth(dimension, entityId, health);
        }
        return true;
    }

    public static boolean giveItem(long uuidHi, long uuidLo, String itemId, int count) {
        return giveItemWithMeta(uuidHi, uuidLo, itemId, count, "", "[]", false);
    }

    public static boolean giveItemWithMeta(
        long uuidHi, long uuidLo, String itemId, int count, String customName, String loreJson, boolean glint
    ) {
        if (nativeConnected) {
            return nativeGiveItemWithMeta(
                uuidHi,
                uuidLo,
                itemId != null ? itemId : "",
                count,
                customName != null ? customName : "",
                loreJson != null ? loreJson : "[]",
                glint
            );
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("give(" + itemId + " x" + count + ", glint=" + glint + ", name=" + customName + ")");
        }
        return true;
    }

    public static boolean giveItemFull(
        long uuidHi, long uuidLo, String itemId, int count, int damage, String patchSnbt, boolean glint
    ) {
        if (nativeConnected) {
            return nativeGiveItemFull(
                uuidHi,
                uuidLo,
                itemId != null ? itemId : "",
                count,
                Math.max(0, damage),
                patchSnbt != null ? patchSnbt : "",
                glint
            );
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("giveFull(" + itemId + " x" + count + ", dmg=" + damage + ", glint=" + glint + ", patch=" + (patchSnbt != null ? patchSnbt : "") + ")");
        }
        return true;
    }

    public static boolean setHandItem(
        long uuidHi, long uuidLo, int handOrd, String itemId, int count, int damage, String patchSnbt, boolean glint
    ) {
        if (nativeConnected) {
            return nativeSetHandItem(
                uuidHi,
                uuidLo,
                handOrd,
                itemId != null ? itemId : "",
                count,
                Math.max(0, damage),
                patchSnbt != null ? patchSnbt : "",
                glint
            );
        }
        synchronized (MOCK_MESSAGES) {
            String extra = (patchSnbt != null && !patchSnbt.isBlank()) ? (", glint=" + glint + ", patch=" + patchSnbt) : "";
            MOCK_MESSAGES.add("setHand(" + handOrd + "," + itemId + " x" + count + ", dmg=" + damage + extra + ")");
        }
        return true;
    }

    public static boolean setItemCooldown(long uuidHi, long uuidLo, String group, int ticks) {
        if (nativeConnected) {
            return nativeSetItemCooldown(uuidHi, uuidLo, group != null ? group : "", ticks);
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("cooldown(" + group + "," + ticks + ")");
        }
        return true;
    }

    public static boolean removeItemCooldown(long uuidHi, long uuidLo, String group) {
        if (nativeConnected) {
            return nativeRemoveItemCooldown(uuidHi, uuidLo, group != null ? group : "");
        }
        return true;
    }

    public static Boolean isPlayerCreative(long uuidHi, long uuidLo) {
        if (!nativeConnected) {
            PlayerVitals v = MOCK_PLAYER_VITALS.get(uuidHi + ":" + uuidLo);
            return v != null ? v.creative() : null;
        }
        return nativeIsPlayerCreative(uuidHi, uuidLo);
    }

    public record PlayerVitals(
        int xpLevel,
        float xpProgress,
        int xpTotal,
        int foodLevel,
        float saturation,
        float exhaustion,
        boolean creative,
        String dimension
    ) {}

    private static final Map<String, PlayerVitals> MOCK_PLAYER_VITALS = new ConcurrentHashMap<>();

    public static void setMockPlayerVitals(
        long uuidHi, long uuidLo,
        int xpLevel, float xpProgress, int xpTotal,
        int foodLevel, float saturation, float exhaustion,
        boolean creative, String dimension
    ) {
        String dim = (dimension != null && !dimension.isBlank()) ? dimension : "minecraft:overworld";
        MOCK_PLAYER_VITALS.put(
            uuidHi + ":" + uuidLo,
            new PlayerVitals(xpLevel, xpProgress, xpTotal, foodLevel, saturation, exhaustion, creative, dim)
        );
    }

    public static PlayerVitals getMockPlayerVitals(long uuidHi, long uuidLo) {
        return MOCK_PLAYER_VITALS.get(uuidHi + ":" + uuidLo);
    }

    public static PlayerVitals getPlayerVitals(long uuidHi, long uuidLo) {
        if (!nativeConnected) {
            return MOCK_PLAYER_VITALS.get(uuidHi + ":" + uuidLo);
        }
        String raw = nativeGetPlayerVitals(uuidHi, uuidLo);
        if (raw == null || raw.isBlank()) return null;
        String[] p = raw.split(",", 8);
        if (p.length < 8) return null;
        try {
            int xpLevel = Integer.parseInt(p[0]);
            float xpProgress = Float.parseFloat(p[1]);
            int xpTotal = Integer.parseInt(p[2]);
            int foodLevel = Integer.parseInt(p[3]);
            float saturation = Float.parseFloat(p[4]);
            float exhaustion = Float.parseFloat(p[5]);
            boolean creative = !"0".equals(p[6]);
            String dim = p[7].isBlank() ? "minecraft:overworld" : p[7];
            return new PlayerVitals(xpLevel, xpProgress, xpTotal, foodLevel, saturation, exhaustion, creative, dim);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static boolean setPlayerExperience(long uuidHi, long uuidLo, int level, int pointsInLevel) {
        int safeLevel = Math.max(0, level);
        int safePts = Math.max(0, pointsInLevel);
        if (nativeConnected) {
            return nativeSetPlayerExperience(uuidHi, uuidLo, safeLevel, safePts);
        }
        String key = uuidHi + ":" + uuidLo;
        PlayerVitals prev = MOCK_PLAYER_VITALS.get(key);
        if (prev != null) {
            int needed = safeLevel >= 30 ? (112 + (safeLevel - 30) * 9)
                : safeLevel >= 15 ? (37 + (safeLevel - 15) * 5)
                : (7 + safeLevel * 2);
            float progress = needed > 0 ? Math.min(0.9999f, (float) safePts / (float) needed) : 0.0f;
            MOCK_PLAYER_VITALS.put(key, new PlayerVitals(
                safeLevel, progress, prev.xpTotal(), prev.foodLevel(), prev.saturation(), prev.exhaustion(),
                prev.creative(), prev.dimension()
            ));
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("setXp(" + safeLevel + "," + safePts + ")");
        }
        return true;
    }

    public static boolean setPlayerFood(
        long uuidHi, long uuidLo, int foodLevel, float saturation, float exhaustion
    ) {
        if (nativeConnected) {
            return nativeSetPlayerFood(uuidHi, uuidLo, foodLevel, saturation, exhaustion);
        }
        String key = uuidHi + ":" + uuidLo;
        PlayerVitals prev = MOCK_PLAYER_VITALS.get(key);
        if (prev != null) {
            MOCK_PLAYER_VITALS.put(key, new PlayerVitals(
                prev.xpLevel(), prev.xpProgress(), prev.xpTotal(),
                foodLevel, saturation, exhaustion, prev.creative(), prev.dimension()
            ));
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("setFood(" + foodLevel + "," + saturation + "," + exhaustion + ")");
        }
        return true;
    }

    private static final Map<String, String> MOCK_PLAYER_INVENTORY = new ConcurrentHashMap<>();

    public static void setMockPlayerInventoryJson(long uuidHi, long uuidLo, String json) {
        String key = uuidHi + ":" + uuidLo;
        if (json == null) MOCK_PLAYER_INVENTORY.remove(key);
        else MOCK_PLAYER_INVENTORY.put(key, json);
    }

    public static boolean hasPlayerInventory(long uuidHi, long uuidLo) {
        return nativeConnected || MOCK_PLAYER_INVENTORY.containsKey(uuidHi + ":" + uuidLo);
    }

    public static String getPlayerInventoryJson(long uuidHi, long uuidLo) {
        if (!nativeConnected) {
            return MOCK_PLAYER_INVENTORY.getOrDefault(uuidHi + ":" + uuidLo, "[]");
        }
        String json = nativeGetPlayerInventoryJson(uuidHi, uuidLo);
        return json != null && !json.isBlank() ? json : "[]";
    }

    public static boolean setInventorySlot(
        long uuidHi, long uuidLo, int slot, String itemId, int count, int damage, String patchSnbt, boolean glint
    ) {
        if (nativeConnected) {
            return nativeSetInventorySlot(
                uuidHi,
                uuidLo,
                slot,
                itemId != null ? itemId : "",
                count,
                Math.max(0, damage),
                patchSnbt != null ? patchSnbt : "",
                glint
            );
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("setSlot(" + slot + "," + itemId + " x" + count + ")");
        }
        return true;
    }

    public static boolean spawnItemEntity(
        String dimension, double x, double y, double z,
        String itemId, int count, int damage, String patchSnbt, boolean glint
    ) {
        if (nativeConnected) {
            return nativeSpawnItemEntity(
                dimension != null ? dimension : "minecraft:overworld",
                x, y, z,
                itemId != null ? itemId : "",
                count,
                Math.max(0, damage),
                patchSnbt != null ? patchSnbt : "",
                glint
            );
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("spawnItem(" + itemId + " x" + count + " @" + x + "," + y + "," + z + ", patch=" + (patchSnbt != null ? patchSnbt : "") + ")");
        }
        return true;
    }

    public static boolean teleportEntity(
        long uuidHi, long uuidLo, String dimension, double x, double y, double z, float yaw, float pitch
    ) {
        logEvent("teleport uuid=(" + uuidHi + "," + uuidLo + ") -> " + dimension
            + " (" + String.format(java.util.Locale.ROOT, "%.1f, %.1f, %.1f", x, y, z) + ")");
        if (nativeConnected) {
            return nativeTeleportEntity(uuidHi, uuidLo, dimension, x, y, z, yaw, pitch);
        }
        String key = uuidHi + ":" + uuidLo;
        MOCK_PLAYER_POS.put(key, new double[] { x, y, z, yaw, pitch });
        PlayerVitals prev = MOCK_PLAYER_VITALS.get(key);
        if (prev != null && dimension != null && !dimension.isBlank()) {
            MOCK_PLAYER_VITALS.put(key, new PlayerVitals(
                prev.xpLevel(), prev.xpProgress(), prev.xpTotal(),
                prev.foodLevel(), prev.saturation(), prev.exhaustion(),
                prev.creative(), dimension
            ));
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("teleport(" + dimension + " " + x + "," + y + "," + z + ")");
        }
        return true;
    }

    public static int openChestMenu(long uuidHi, long uuidLo, int rows, String title, String slotsJson) {
        logEvent("openChestMenu title=\"" + title + "\" rows=" + rows);
        if (nativeConnected) {
            return nativeOpenChestMenu(uuidHi, uuidLo, rows, title, slotsJson);
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("openMenu(" + title + ", rows=" + rows + ")");
        }
        return 1;
    }

    public static void closeMenu(long uuidHi, long uuidLo) {
        if (nativeConnected) {
            nativeCloseMenu(uuidHi, uuidLo);
        }
    }

    public static void openEditScreen(
        long uuidHi, long uuidLo, String title, String initialText, String subtitle, String candidatesJson
    ) {
        logEvent("openEditScreen title=\"" + title + "\" initial=\"" + initialText + "\"");
        if (nativeConnected) {
            nativeOpenEditScreen(
                uuidHi,
                uuidLo,
                title != null ? title : "Edit",
                initialText != null ? initialText : "",
                subtitle != null ? subtitle : "",
                candidatesJson != null ? candidatesJson : "[]"
            );
            return;
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("openEditScreen(" + title + ", initial=" + initialText + ")");
        }
    }

    public static void openSelectionScreen(
        long uuidHi, long uuidLo, String title, String subtitle, String entriesJson
    ) {
        logEvent("openSelectionScreen title=\"" + title + "\" subtitle=\"" + subtitle + "\"");
        if (nativeConnected) {
            nativeOpenSelectionScreen(
                uuidHi,
                uuidLo,
                title != null ? title : "Select your destination",
                subtitle != null ? subtitle : "",
                entriesJson != null ? entriesJson : "[]"
            );
            return;
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("openSelectionScreen(" + title + ", sub=" + subtitle + ")");
        }
    }

    public static void setClientScreenOpen(boolean open) {
        logEvent("setClientScreenOpen open=" + open);
        if (nativeConnected) {
            nativeSetClientScreenOpen(open);
            return;
        }
        synchronized (MOCK_MESSAGES) {
            MOCK_MESSAGES.add("setClientScreenOpen(" + open + ")");
        }
    }

    private static final Map<String, double[]> MOCK_PLAYER_POS = new ConcurrentHashMap<>();

    public static void setMockPlayerPos(long uuidHi, long uuidLo, double x, double y, double z) {
        MOCK_PLAYER_POS.put(uuidHi + ":" + uuidLo, new double[] { x, y, z, 0.0, 0.0 });
    }

    public static void setMockPlayerPose(long uuidHi, long uuidLo, double x, double y, double z, float yaw, float pitch) {
        MOCK_PLAYER_POS.put(uuidHi + ":" + uuidLo, new double[] { x, y, z, yaw, pitch });
    }

    public static double[] getPlayerPos(long uuidHi, long uuidLo) {
        if (!nativeConnected) {
            return MOCK_PLAYER_POS.get(uuidHi + ":" + uuidLo);
        }
        String raw = nativeGetPlayerPos(uuidHi, uuidLo);
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.split(",");
        if (parts.length < 3) return null;
        try {
            if (parts.length >= 5) {
                return new double[] {
                    Double.parseDouble(parts[0]),
                    Double.parseDouble(parts[1]),
                    Double.parseDouble(parts[2]),
                    Double.parseDouble(parts[3]),
                    Double.parseDouble(parts[4])
                };
            }
            return new double[] {
                Double.parseDouble(parts[0]),
                Double.parseDouble(parts[1]),
                Double.parseDouble(parts[2])
            };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static final List<String> MOCK_PARTICLES = new ArrayList<>();
    private static final List<String> MOCK_SOUNDS = new ArrayList<>();

    public static boolean playSound(
        String dimension, String soundId, double x, double y, double z, float volume, float pitch
    ) {
        if (nativeConnected) {
            return nativePlaySound(
                dimension != null ? dimension : "minecraft:overworld",
                soundId != null ? soundId : "minecraft:entity.enderman.teleport",
                x, y, z, volume, pitch
            );
        }
        synchronized (MOCK_SOUNDS) {
            MOCK_SOUNDS.add((soundId != null ? soundId : "unknown") + "@" + dimension);
        }
        return true;
    }

    public static boolean spawnParticles(
        String dimension, String particleId, double x, double y, double z,
        double dx, double dy, double dz, double speed, int count
    ) {
        if (nativeConnected) {
            return nativeSpawnParticles(
                dimension != null ? dimension : "minecraft:overworld",
                particleId != null ? particleId : "minecraft:portal",
                x, y, z, dx, dy, dz, speed, count
            );
        }
        synchronized (MOCK_PARTICLES) {
            MOCK_PARTICLES.add((particleId != null ? particleId : "unknown") + "x" + count);
        }
        return true;
    }

    public static List<String> takeMockParticles() {
        synchronized (MOCK_PARTICLES) {
            List<String> copy = new ArrayList<>(MOCK_PARTICLES);
            MOCK_PARTICLES.clear();
            return copy;
        }
    }

    public static List<String> takeMockSounds() {
        synchronized (MOCK_SOUNDS) {
            List<String> copy = new ArrayList<>(MOCK_SOUNDS);
            MOCK_SOUNDS.clear();
            return copy;
        }
    }

    private static volatile String mockItemEntitiesJson = "[]";
    private static volatile String mockXpOrbsJson = "[]";
    private static final List<Integer> MOCK_DISCARDED_ENTITIES = new ArrayList<>();

    public static void setMockGroundEntities(String itemEntitiesJson, String xpOrbsJson) {
        mockItemEntitiesJson = itemEntitiesJson != null ? itemEntitiesJson : "[]";
        mockXpOrbsJson = xpOrbsJson != null ? xpOrbsJson : "[]";
    }

    public static String queryItemEntitiesJson(
        String dimension, double minX, double minY, double minZ, double maxX, double maxY, double maxZ
    ) {
        if (nativeConnected) {
            String res = nativeQueryItemEntities(
                dimension != null ? dimension : "minecraft:overworld",
                minX, minY, minZ, maxX, maxY, maxZ
            );
            return res != null ? res : "[]";
        }
        return mockItemEntitiesJson;
    }

    public static String queryXpOrbsJson(
        String dimension, double minX, double minY, double minZ, double maxX, double maxY, double maxZ
    ) {
        if (nativeConnected) {
            String res = nativeQueryXpOrbs(
                dimension != null ? dimension : "minecraft:overworld",
                minX, minY, minZ, maxX, maxY, maxZ
            );
            return res != null ? res : "[]";
        }
        return mockXpOrbsJson;
    }

    public static boolean updateItemEntity(
        int entityId, String itemId, int count, int damage, String patchSnbt, boolean glint
    ) {
        if (nativeConnected) {
            return nativeUpdateItemEntity(
                entityId,
                itemId != null ? itemId : "minecraft:air",
                count,
                Math.max(0, damage),
                patchSnbt != null ? patchSnbt : "",
                glint
            );
        }
        if (count <= 0 || itemId == null || itemId.isEmpty() || "minecraft:air".equals(itemId)) {
            synchronized (MOCK_DISCARDED_ENTITIES) { MOCK_DISCARDED_ENTITIES.add(entityId); }
        }
        return true;
    }

    public static boolean discardEntity(int entityId) {
        if (nativeConnected) {
            return nativeDiscardEntity(entityId);
        }
        synchronized (MOCK_DISCARDED_ENTITIES) {
            MOCK_DISCARDED_ENTITIES.add(entityId);
        }
        return true;
    }

    public static List<Integer> takeMockDiscardedEntities() {
        synchronized (MOCK_DISCARDED_ENTITIES) {
            List<Integer> copy = new ArrayList<>(MOCK_DISCARDED_ENTITIES);
            MOCK_DISCARDED_ENTITIES.clear();
            return copy;
        }
    }

    public static List<String> takeMockMessages() {
        synchronized (MOCK_MESSAGES) {
            List<String> copy = new ArrayList<>(MOCK_MESSAGES);
            MOCK_MESSAGES.clear();
            return copy;
        }
    }
}
