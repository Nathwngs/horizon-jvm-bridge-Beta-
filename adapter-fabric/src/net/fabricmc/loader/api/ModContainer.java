package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import net.fabricmc.loader.api.metadata.ModMetadata;

public interface ModContainer {
    ModMetadata getMetadata();
    List<Path> getRootPaths();
    default Optional<Path> findPath(String file) {
        for (Path root : getRootPaths()) {
            Path resolved = root.resolve(file);
            if (java.nio.file.Files.exists(resolved)) return Optional.of(resolved);
        }
        return Optional.empty();
    }
}
