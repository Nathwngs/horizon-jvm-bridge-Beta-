package dev.horizonjvm.hollow;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.List;

/**
 * Child-first transforming ClassLoader for the Hollowed-Out Minecraft 26.3 runtime.
 *
 * - System/JDK classes and bootstrap bridge-core classes (`dev.horizonjvm.core.*`,
 *   `dev.horizonjvm.hollow.*`, `dev.horizonjvm.mixin.*`) delegate to the parent classloader.
 * - Minecraft 26.3 classes (`net.minecraft.*`), MC libraries (DFU, Brigadier, Netty, Guava,
 *   FastUtil, Gson, JOML, SLF4J), loader adapters (`dev.horizonjvm.fabric.*`, `net.fabricmc.*`,
 *   `org.spongepowered.*`), and all discovered mod `.jar`s are loaded here and transformed
 *   on-the-fly through {@link BytecodeTransformer}.
 */
public final class HollowClassLoader extends URLClassLoader {
    private final BytecodeTransformer transformer;

    public HollowClassLoader(List<Path> initialJars, BytecodeTransformer transformer, ClassLoader parent) {
        super("HorizonHollowMC26.3", toUrls(initialJars), parent);
        this.transformer = transformer;
    }

    public void addJar(Path jar) {
        try {
            addURL(jar.toUri().toURL());
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Invalid jar path: " + jar, e);
        }
    }

    private static URL[] toUrls(List<Path> paths) {
        URL[] urls = new URL[paths.size()];
        for (int i = 0; i < paths.size(); i++) {
            try {
                urls[i] = paths.get(i).toUri().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("Invalid classpath path: " + paths.get(i), e);
            }
        }
        return urls;
    }

    private static boolean delegateToParent(String name) {
        return name.startsWith("java.")
            || name.startsWith("javax.")
            || name.startsWith("jdk.")
            || name.startsWith("sun.")
            || name.startsWith("org.xml.")
            || name.startsWith("org.w3c.")
            || name.startsWith("dev.horizonjvm.core.")
            || name.startsWith("dev.horizonjvm.hollow.")
            || name.startsWith("dev.horizonjvm.mixin.");
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> existing = findLoadedClass(name);
            if (existing != null) {
                if (resolve) resolveClass(existing);
                return existing;
            }
            if (delegateToParent(name)) {
                return super.loadClass(name, resolve);
            }
            try {
                Class<?> found = findClass(name);
                if (resolve) resolveClass(found);
                return found;
            } catch (ClassNotFoundException e) {
                return super.loadClass(name, resolve);
            }
        }
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        String internalName = name.replace('.', '/');
        String resourcePath = internalName + ".class";
        URL url = findResource(resourcePath);
        if (url == null) {
            throw new ClassNotFoundException(name);
        }
        byte[] raw;
        try (InputStream in = url.openStream()) {
            raw = in.readAllBytes();
        } catch (IOException e) {
            throw new ClassNotFoundException("I/O reading " + name, e);
        }

        byte[] transformed = transformer.transform(internalName, raw);

        int lastDot = name.lastIndexOf('.');
        if (lastDot > 0) {
            String pkgName = name.substring(0, lastDot);
            if (getDefinedPackage(pkgName) == null) {
                try {
                    definePackage(pkgName, null, null, null, null, null, null, null);
                } catch (IllegalArgumentException ignored) {
                    // Race-safe duplicate package definition
                }
            }
        }

        CodeSource cs = new CodeSource(url, (CodeSigner[]) null);
        return defineClass(name, transformed, 0, transformed.length, cs);
    }
}
