import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.module.FindException
import java.lang.module.ModuleFinder
import java.util.jar.JarFile
import java.util.spi.ToolProvider
import java.util.zip.ZipFile

/**
 * Three questions about a packaged jar that no test run can answer - a jar without versioned
 * classes resolves to the JNI copies and passes every test:
 *   1. META-INF/versions/<release> is not empty
 *   2. a JDK of that release loads those classes, not the ones at the jar root
 *   3. their public API matches the one of the jar-root copies
 */
fun verifyMultiRelease(jar: File, release: Int, logger: Logger) {
    val prefix = "META-INF/versions/$release/"
    if (Runtime.version().feature() < release) {
        logger.warn("${jar.name}: built on JDK ${Runtime.version()}, so it carries no $prefix " +
            "and every runtime gets the JNI classes.")
        return
    }
    val javap = ToolProvider.findFirst("javap").orElseThrow { GradleException("javap not available") }

    fun javapLines(forRelease: String, fqcn: String): List<String> {
        val buffer = StringWriter()
        val writer = PrintWriter(buffer)
        val rc = javap.run(writer, writer, "-public", "--multi-release", forRelease, "-cp", jar.absolutePath, fqcn)
        writer.flush()
        if (rc != 0) throw GradleException("javap failed on $fqcn at release $forRelease:\n$buffer")
        return buffer.toString().lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Compiled from") }
    }

    // Dropping `native` is what the FFM port does, and is not a binary-compatibility change.
    fun api(forRelease: String, fqcn: String) =
        javapLines(forRelease, fqcn).map { it.replace("native ", "") }.sorted()

    fun fqcnOf(entry: String) = entry.removeSuffix(".class").replace('/', '.')

    JarFile(jar, true, ZipFile.OPEN_READ, Runtime.Version.parse("$release")).use { jf ->
        val classes = jf.entries().asSequence().map { it.name }
            .filter { it.endsWith(".class") && !it.endsWith("module-info.class") }.toList()
        val versioned = classes.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.sorted()
        val baseNames = classes.filterNot { it.startsWith("META-INF/versions/") }.toSet()

        if (versioned.isEmpty()) throw GradleException("${jar.name} has no $prefix*.class entries")

        val misdispatched = versioned.filter { jf.getJarEntry(it)?.realName != prefix + it }
        if (misdispatched.isNotEmpty()) throw GradleException(
            "${jar.name} does not dispatch as a Multi-Release JAR (is `Multi-Release: true` " +
                "in its manifest?): $misdispatched")

        val (overrides, additions) = versioned.partition { it in baseNames }
        val drift = overrides.mapNotNull { name ->
            val base = api("8", fqcnOf(name))
            val ffm = api("$release", fqcnOf(name))
            val diff = (base - ffm.toSet()).map { "  base only: $it" } +
                (ffm - base.toSet()).map { "  java$release only: $it" }
            if (diff.isEmpty()) null
            else "${fqcnOf(name)} public API differs:\n" + diff.joinToString("\n")
        }
        // Versioned-only helpers must not be public, or JDK 22+ would see a type no other runtime has.
        val leaked = additions.map(::fqcnOf)
            .filter { javapLines("$release", it).firstOrNull()?.startsWith("public ") == true }
            .map { "$it exists only in the JDK $release tree and is public" }

        val problems = drift + leaked
        if (problems.isNotEmpty()) throw GradleException("${jar.name}:\n" + problems.joinToString("\n\n"))

        logger.lifecycle("Multi-Release check: ${jar.name} - ${overrides.size} class(es) match the base " +
            "public API, ${additions.size} package-private helper(s)")
    }
}

/** Fails if the JDK cannot load the jar as a module. */
fun verifyModuleDescriptor(jar: File, logger: Logger) {
    val refs = try {
        ModuleFinder.of(jar.toPath()).findAll()
    } catch (e: FindException) {
        throw GradleException("${jar.name} is not a valid module: ${(e.cause ?: e).message}")
    }
    val descriptor = refs.firstOrNull()?.descriptor()
        ?: throw GradleException("${jar.name} has no module descriptor")
    logger.lifecycle("Module check: ${jar.name} - ${descriptor.toNameAndVersion()} exports " +
        descriptor.exports().map { it.source() }.sorted().joinToString())
}
