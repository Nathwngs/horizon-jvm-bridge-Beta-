package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import net.fabricmc.api.EnvType;

public interface FabricLoader {
    static FabricLoader getInstance() {
        return Impl.INSTANCE;
    }

    boolean isModLoaded(String id);

    Optional<ModContainer> getModContainer(String id);

    Collection<ModContainer> getAllMods();

    Path getGameDir();

    Path getConfigDir();

    EnvType getEnvironmentType();

    boolean isDevelopmentEnvironment();

    final class Impl implements FabricLoader {
        public static final Impl INSTANCE = new Impl();
        private final Map<String, ModContainer> mods = new LinkedHashMap<>();
        private volatile Path gameDir = Path.of(".");
        private volatile Path configDir = Path.of("config");
        private volatile EnvType envType = EnvType.CLIENT;

        private Impl() {}

        public void registerMod(ModContainer container) {
            mods.put(container.getMetadata().getId(), container);
        }

        public void configurePaths(Path gameDir, Path configDir, EnvType envType) {
            this.gameDir = gameDir;
            this.configDir = configDir;
            this.envType = envType;
        }

        @Override
        public boolean isModLoaded(String id) {
            if ("minecraft".equals(id) || "fabricloader".equals(id) || "fabric-api".equals(id)
                || "fabric".equals(id) || id.startsWith("fabric-") || "java".equals(id)) {
                return true;
            }
            return mods.containsKey(id);
        }

        @Override
        public Optional<ModContainer> getModContainer(String id) {
            return Optional.ofNullable(mods.get(id));
        }

        @Override
        public Collection<ModContainer> getAllMods() {
            return Collections.unmodifiableCollection(mods.values());
        }

        @Override
        public Path getGameDir() {
            return gameDir;
        }

        @Override
        public Path getConfigDir() {
            return configDir;
        }

        @Override
        public EnvType getEnvironmentType() {
            return envType;
        }

        @Override
        public boolean isDevelopmentEnvironment() {
            return false;
        }
    }
}
