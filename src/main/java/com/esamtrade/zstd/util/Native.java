package com.esamtrade.zstd.util;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.security.AccessController;
import java.security.PrivilegedAction;

public enum Native {
    ;

    private static final @NotNull String NATIVE_PATH_PROPERTY = "ZstdNativePath";
    private static final @NotNull String TEMP_FOLDER_PROPERTY = "ZstdTempFolder";
    private static final @NotNull String LIBRARY_NAME = "zstd-java-" + ZstdVersion.VERSION;
    private static final @NotNull String LIBRARY_FILE_NAME = "lib" + LIBRARY_NAME;
    private static final @NotNull String ERROR_MESSAGE = "Unsupported OS/arch, cannot find " +
        getResourceName() + " or load " + LIBRARY_NAME + " from system libraries. Please " +
        "try building from source the jar or providing " + LIBRARY_FILE_NAME + " in your system.";

    private static boolean loaded;

    private static @NotNull String getOsName() {
        String osProperty = System.getProperty("os.name");
        String os = (osProperty == null ? "" : osProperty).toLowerCase().replace(' ', '_');
        if (os.startsWith("win")) {
            return "win";
        }
        return os.startsWith("mac") ? "darwin" : os;
    }

    private static @NotNull String getLibraryExtension() {
        String os = getOsName();
        if (os.contains("os_x") || os.contains("darwin")) {
            return "dylib";
        }
        return os.contains("win") ? "dll" : "so";
    }

    private static @NotNull String getResourceName() {
        String os = getOsName();
        String arch = System.getProperty("os.arch");
        if (os.equals("darwin") && "amd64".equals(arch)) {
            arch = "x86_64";
        }
        return "/" + os + "/" + arch + "/" + LIBRARY_FILE_NAME + "." + getLibraryExtension();
    }

    /**
     * Tell the library to assume the native library is already loaded. This is escape hatch for environments that have special requirements for how the native part is loaded. This
     * allows them to load the so/dll manually and tell the library to not attempt loading it again.
     */
    public static synchronized void assumeLoaded() {
        loaded = true;
    }

    public static synchronized boolean isLoaded() {
        return loaded;
    }

    /** The action must be a lambda of this class: the JVM loads a library for the class that asks for it. */
    private static void runPrivileged(@NotNull Runnable action) {
        AccessController.doPrivileged((PrivilegedAction<Void>) () -> {
            action.run();
            return null;
        });
    }

    /* Not Class.getResourceAsStream: from a jar it reads through the JarFile that the JDK caches per jar URL and shares between all class loaders of that jar, and a
     * URLClassLoader that has handed out such a stream closes that JarFile when it is closed (JDK-8205976), also while the library is being copied out of it below. Without
     * caching the connection opens a JarFile of its own, closed together with the stream. The URL has to come from Native.class: on the module path the native directories are
     * packages of this module, which its class loader does not expose. */
    static @Nullable InputStream openStream(@Nullable URL url) throws IOException {
        if (url == null) {
            return null;
        }
        URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        return connection.getInputStream();
    }

    public static synchronized void load() {
        String tempFolder = System.getProperty(TEMP_FOLDER_PROPERTY);
        File folder = tempFolder == null ? null : new File(tempFolder);
        load(folder);
    }

    public static synchronized void load(final @Nullable File tempFolder) {
        if (loaded) {
            return;
        }
        String overridePath = System.getProperty(NATIVE_PATH_PROPERTY);
        if (overridePath != null) {
            // Do not fall back to auto-discovery - consumers know better
            runPrivileged(() -> System.load(overridePath));
        } else if (!loadFromSystem()) {
            loadFromJar(tempFolder);
        }
        loaded = true;
    }

    /** Returns false if the library is not where the JVM searches for libraries. */
    private static boolean loadFromSystem() {
        try {
            runPrivileged(() -> System.loadLibrary(LIBRARY_NAME));
            return true;
        } catch (UnsatisfiedLinkError | SecurityException e) {
            return false;
        }
    }

    private static void loadFromJar(@Nullable File tempFolder) {
        File tempLib = null;
        try {
            try (InputStream in = openLibrary()) {
                String suffix = "." + getLibraryExtension();
                tempLib = File.createTempFile(LIBRARY_FILE_NAME, suffix, tempFolder);
                tempLib.deleteOnExit(); // does not work on Windows
                copy(in, tempLib);
            }
            loadFile(tempLib);
        } catch (IOException e) {
            ExceptionInInitializerError error = new ExceptionInInitializerError("Cannot unpack " + LIBRARY_FILE_NAME + ": " + e.getMessage());
            error.addSuppressed(e); // this class takes no cause with a message
            throw error;
        } finally {
            if (tempLib != null) {
                tempLib.delete(); // works on Unix also while it is loaded
            }
        }
    }

    private static @NotNull InputStream openLibrary() {
        String resourceName = getResourceName();
        URL url = Native.class.getResource(resourceName);
        IOException cause = null;
        try {
            InputStream stream = openStream(url);
            if (stream != null) {
                return stream;
            }
        } catch (IOException e) {
            cause = e;
        }
        throw createLinkError("Failed to open resource " + resourceName + " as stream:", cause);
    }

    /** An error on close counts too: the file could be incomplete. */
    private static void copy(@NotNull InputStream in, @NotNull File file) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[4096];
            for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void loadFile(@NotNull File library) {
        String path = library.getAbsolutePath();
        try {
            runPrivileged(() -> System.load(path));
        } catch (UnsatisfiedLinkError e) {
            String message = e.getMessage();
            throw createLinkError(message, e);
        }
    }

    private static @NotNull UnsatisfiedLinkError createLinkError(@NotNull String message, @Nullable Throwable cause) {
        UnsatisfiedLinkError error = new UnsatisfiedLinkError(message + "\n" + ERROR_MESSAGE);
        error.initCause(cause);
        return error;
    }
}
