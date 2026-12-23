import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

/** Compiles zstd, taken from its submodule, and the JNI glue into one shared library, with a gcc-like compiler. */
@CacheableTask
abstract class NativeBuild @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    /** The zstd repository; only zstdSources() of it take part in the build. */
    @get:Internal abstract val zstdDir: DirectoryProperty

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    val zstdSources: List<File>
        get() {
            val zstd = zstdDir.get().asFile
            val lib = File(zstd, "lib")
            val seekable = File(zstd, "contrib/seekable_format")
            val library = listOf("common", "compress", "decompress", "dictBuilder")
                .flatMap { File(lib, it).listFiles().orEmpty().toList() } +
                lib.listFiles { f -> f.extension == "h" }.orEmpty()
            // Not the whole directory: it also has examples and tests.
            val format = listOf("zstd_seekable.h", "zstdseek_compress.c", "zstdseek_decompress.c")
                .map { File(seekable, it) }
            return (library + format).filter { it.isFile }.sorted()
        }

    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val windowsIncludeDir: DirectoryProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val versionScript: RegularFileProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val exportedSymbols: RegularFileProperty

    /** linux, darwin, win, freebsd or aix */
    @get:Input abstract val targetOs: Property<String>

    /** As in the JVM's os.arch */
    @get:Input abstract val targetArch: Property<String>

    @get:Input abstract val compiler: Property<String>

    @get:Input abstract val jdkHome: Property<String>

    @get:OutputFile abstract val library: RegularFileProperty

    @TaskAction
    fun build() {
        val src = sourceDir.get().asFile
        val os = targetOs.get()
        val include = File(jdkHome.get(), "include")
        // The jni.h of the JDKs without a 32-bit port (24+) sets the calling convention itself, and not to the
        // one of a 32-bit JVM on Windows: such a library compiles, but breaks the stack at its first JNI call.
        if (os == "win" && targetArch.get() == "x86" && "#define JNICALL" in File(include, "jni.h").readText()) {
            throw GradleException("${include.path} is of a JDK that has no x86 port. " +
                "Set -PjniHome to a JDK for Windows x86, such as 11")
        }
        val includes = mutableListOf("-I$include")
        // Cross builds use the JDK of another OS: its jni_md.h fits every LP64 and ILP32 Unix.
        val platformInclude = File(include, os).takeIf { it.isDirectory } ?: File(include, "linux")
        includes += if (os == "win") "-I${windowsIncludeDir.get().asFile}" else "-I$platformInclude"
        val zstd = zstdDir.get().asFile
        if (!File(zstd, "lib/zstd.h").isFile) throw GradleException(
            "No zstd sources in $zstd. Run: git submodule update --init")
        includes += listOf("lib", "lib/common", "contrib/seekable_format").map { "-I${File(zstd, it)}" }

        val flags = mutableListOf(
            "-std=c99", "-Wundef", "-Wshadow", "-Wcast-align", "-Wstrict-prototypes",
            "-Wno-unused-variable", "-Wpointer-arith", "-DZSTD_MULTITHREAD=1", "-lpthread", "-flto",
            // zstd's seekable format reads through our callbacks; its FILE* variant is unused, and
            // its 64-bit seek does not compile everywhere.
            "-DLIBC_NO_FSEEKO",
        )
        val script = versionScript.get().asFile
        val symbols = exportedSymbols.get().asFile
        when (os) {
            "win" -> {
                flags += listOf(
                    "-D_JNI_IMPLEMENTATION_", "-Wl,--kill-at",
                    // Exports ZSTD_* and ZDICT_* for FFM's symbol lookups: jni_md.h's dllexport turns
                    // ld's auto-export off, and on PE the version script can only filter, not add.
                    "-DZSTD_DLL_EXPORT=1", "-static-libgcc",
                )
                // clang on ARM64 (MSYS2 CLANGARM64) does not understand version scripts
                flags += if (compiler.get().contains("clang")) listOf("-exported_symbols_list", "$symbols")
                else listOf("-Wl,--version-script=$script")
            }
            "darwin" -> {
                flags += listOf("-exported_symbols_list", "$symbols")
                flags += if (targetArch.get() == "x86_64")
                    listOf("-target", "x86_64-apple-macos10.14", "-mmacosx-version-min=10.14")
                else listOf("-target", "arm64-apple-macos11", "-mmacosx-version-min=11")
            }
            else -> flags += listOf(
                "-static-libgcc", "-Wl,--version-script=$script", "-Wl,-Bsymbolic", "-Wl,-z,relro,-z,now",
            )
        }
        // Position independent code is implied on Windows, and asking for it only warns.
        val pic = if (os == "win") emptyList() else listOf("-fPIC")

        val sources = (src.walkTopDown().toList() + zstdSources)
            .filter { it.isFile && (it.extension == "c" || it.extension == "S") }
            .filter { it.name != "zstdseek_decompress.c" } // jni_seekable_zstd.c includes it
            .map { it.absolutePath }
            .sorted()
        // CC may carry flags, such as --target and --sysroot for clang
        val command = compiler.get().trim().split(Regex("\\s+"))
        val out = library.get().asFile
        out.parentFile.mkdirs()
        exec.exec {
            commandLine(
                command + "-shared" + pic + "-O3" + includes + flags +
                    listOf("-o", out.absolutePath) + sources
            )
        }
    }
}
