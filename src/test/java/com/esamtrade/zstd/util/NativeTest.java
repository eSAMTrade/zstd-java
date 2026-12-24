package com.esamtrade.zstd.util;

import com.esamtrade.zstd.Zstd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Finding and loading the native library, each time in a class loader of its own, as if in a new JVM. */
class NativeTest {

    private static final boolean IS_WINDOWS = System.getProperty("os.name").startsWith("Win");
    private static final String RESOURCE = getResourceName();
    private static final URL LIBRARY = Native.class.getResource(RESOURCE);

    private Properties properties;
    private Path dir;

    @BeforeEach
    void saveProperties() throws IOException {
        properties = (Properties) System.getProperties().clone();
        dir = Files.createTempDirectory("zstd-java-test");
    }

    @AfterEach
    void restoreProperties() {
        System.setProperties(properties);
    }

    /** Not a TempDir of JUnit: Windows cannot delete a library that is loaded, so there it can stay in the temporary folder. */
    @AfterEach
    void deleteFiles() {
        assertTrue(delete(dir.toFile()) || IS_WINDOWS, dir + " stays");
    }

    private static boolean delete(File file) {
        File[] files = file.listFiles();
        if (files != null) {
            for (File inside : files) {
                delete(inside);
            }
        }
        return file.delete();
    }

    @Test
    void theLibraryIsUnpackedInTheFolderAskedForAndDeleted() throws Throwable {
        System.setProperty("ZstdTempFolder", dir.toString());
        try (Library library = new Library()) {
            assertFalse(library.isLoaded());
            library.load();
            assertTrue(library.isLoaded());
            library.load(); // once is enough
            assertEquals(128 << 10, library.zstd().getMethod("blockSizeMax").invoke(null));
        }
        if (!IS_WINDOWS) {
            assertEquals(0, dir.toFile().list().length);
        }
    }

    @Test
    void aFolderThatDoesNotExistIsAnError() throws Exception {
        System.setProperty("ZstdTempFolder", dir.resolve("none").toString());
        try (Library library = new Library()) {
            assertTrue(assertThrows(ExceptionInInitializerError.class, library::load).getMessage().startsWith("Cannot unpack"));
            assertFalse(library.isLoaded());
        }
    }

    @Test
    void aPathThatIsGivenIsTheOnlyOneTried() throws Throwable {
        Path file = dir.resolve(new File(RESOURCE).getName());
        try (InputStream in = LIBRARY.openStream()) {
            Files.copy(in, file);
        }
        System.setProperty("ZstdNativePath", file.toString());
        try (Library library = new Library()) {
            library.load();
            assertTrue(library.isLoaded());
            assertEquals(128 << 10, library.zstd().getMethod("blockSizeMax").invoke(null));
        }
        System.setProperty("ZstdNativePath", dir.resolve("none").toString());
        try (Library library = new Library()) {
            assertThrows(UnsatisfiedLinkError.class, library::load);
            assertFalse(library.isLoaded());
        }
    }

    @Test
    void aPlatformWithoutALibraryIsAnError() throws Exception {
        System.setProperty("os.arch", "pdp11");
        try (Library library = new Library()) {
            String message = assertThrows(UnsatisfiedLinkError.class, library::load).getMessage();
            assertTrue(message.contains("pdp11") && message.contains("Unsupported OS/arch"), message);
        }
    }

    /** Scenario: the resource is there but is not a library. */
    @Test
    void aDamagedLibraryIsAnError() throws Exception {
        Path file = dir.resolve(RESOURCE.substring(1));
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[10_000]);
        try (Library library = new Library(dir.toUri().toURL())) {
            assertTrue(assertThrows(UnsatisfiedLinkError.class, library::load).getMessage().contains("Unsupported OS/arch"));
        }
    }

    @Test
    void theApplicationCanLoadTheLibraryItself() throws Throwable {
        try (Library library = new Library()) {
            library.type.getMethod("assumeLoaded").invoke(null);
            assertTrue(library.isLoaded());
            library.load(); // does nothing
        }
        // On the path for native libraries no copy is needed.
        String name = System.mapLibraryName("zstd-java-" + ZstdVersion.VERSION);
        try (InputStream in = LIBRARY.openStream()) {
            Files.copy(in, dir.resolve(name));
        }
        try (Library library = new Library() {
            @Override
            protected String findLibrary(String lib) {
                return lib.startsWith("zstd-java") ? dir.resolve(name).toString() : null;
            }
        }) {
            System.setProperty("ZstdTempFolder", dir.resolve("none").toString()); // not used
            library.load();
            assertTrue(library.isLoaded());
        }
    }

    /** A new class loader with the classes and the library that this one has. */
    private static class Library extends URLClassLoader {
        final Class<?> type;

        Library(URL... first) throws Exception {
            super(urls(first), null);
            type = loadClass(Native.class.getName());
        }

        private static URL[] urls(URL[] first) throws Exception {
            String library = LIBRARY.toString();
            URL classes = Native.class.getProtectionDomain().getCodeSource().getLocation();
            URL natives = library.startsWith("jar:") ? classes : new URL(library.substring(0, library.length() - RESOURCE.length() + 1));
            return first.length > 0 ? new URL[] {first[0], classes} : new URL[] {classes, natives};
        }

        void load() throws Throwable {
            try {
                type.getMethod("load").invoke(null);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        boolean isLoaded() throws Exception {
            return (Boolean) type.getMethod("isLoaded").invoke(null);
        }

        Class<?> zstd() throws Exception {
            return loadClass(Zstd.class.getName());
        }
    }

    @Test
    void theNameOfTheLibraryOnEveryPlatform() throws Exception {
        String[][] cases = {{"Linux", "amd64", "linux/amd64", "so"}, {"Windows 11", "amd64", "win/amd64", "dll"},
            {"Mac OS X", "amd64", "darwin/x86_64", "dylib"}, {"Mac OS X", "aarch64", "darwin/aarch64", "dylib"},
            {"Darwin", "aarch64", "darwin/aarch64", "dylib"}, {"OS X", "aarch64", "os_x/aarch64", "dylib"}, {"FreeBSD", "i386", "freebsd/i386", "so"}};
        for (String[] expected : cases) {
            System.setProperty("os.name", expected[0]);
            System.setProperty("os.arch", expected[1]);
            assertEquals("/" + expected[2] + "/libzstd-java-" + ZstdVersion.VERSION + "." + expected[3], getResourceName());
        }
        System.clearProperty("os.name");
        assertTrue(getResourceName().startsWith("//"));
    }

    private static String getResourceName() {
        try {
            Method method = Native.class.getDeclaredMethod("getResourceName");
            method.setAccessible(true);
            return (String) method.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void onlyAMissingResourceGivesNoStream() throws IOException {
        assertNull(Native.openStream(null));
        URL broken = new URL("test", null, 0, "/lib", new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) throws IOException {
                throw new IOException("network down");
            }
        });
        assertThrows(IOException.class, () -> Native.openStream(broken));
    }

    @Test
    void aResourceThatCannotBeReadIsAnErrorWithItsCause() throws Exception {
        URL broken = new URL("test", null, 0, "/lib", new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) throws IOException {
                throw new IOException("network down");
            }
        });
        try (Library library = new Library() {
            @Override
            public URL getResource(String name) {
                return broken;
            }
        }) {
            assertEquals("network down", assertThrows(UnsatisfiedLinkError.class, library::load).getCause().getMessage());
        }
    }

    @Test
    void theLargestSizeToDecompressIsConfigurable() throws Exception {
        String[][] cases = {{"1000", "1000"}, {"not a number", "" + (512L << 20)}, {"9999999999", "" + Integer.MAX_VALUE}};
        for (String[] expected : cases) {
            System.setProperty("ZstdMaxDecompressSize", expected[0]);
            try (Library library = new Library()) {
                Field max = library.zstd().getField("MAX_DECOMPRESS_SIZE");
                assertEquals(expected[1], max.get(null).toString());
            }
        }
    }
}
