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
 *   3. none of them is public, and they have the same methods for the rest of the package as the jar-root copies:
 *      each public class exists once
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
        val rc = javap.run(writer, writer, "-package", "--multi-release", forRelease, "-cp", jar.absolutePath, fqcn)
        writer.flush()
        if (rc != 0) throw GradleException("javap failed on $fqcn at release $forRelease:\n$buffer")
        return buffer.toString().lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Compiled from") && it != "static {};" }
    }

    // That a method is not native is the difference that the FFM classes are for.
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
            else "${fqcnOf(name)} differs for the package:\n" + diff.joinToString("\n")
        }
        val leaked = versioned.map(::fqcnOf)
            .filter { javapLines("$release", it).firstOrNull()?.startsWith("public ") == true }
            .map { "$it has a variant for JDK $release and is public" }

        val problems = drift + leaked
        if (problems.isNotEmpty()) throw GradleException("${jar.name}:\n" + problems.joinToString("\n\n"))

        logger.lifecycle("Multi-Release check: ${jar.name} - ${overrides.size} package-private class(es) match " +
            "their base variants, ${additions.size} more only for JDK $release")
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
