import groovy.json.JsonOutput
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.util.UUID

/**
 * CycloneDX SBOM: the jar has no runtime dependencies but embeds the native zstd library,
 * which Maven-based tooling cannot see.
 */
abstract class CycloneDxBom : DefaultTask() {
    @get:Input abstract val group_: Property<String>
    @get:Input abstract val artifact: Property<String>
    @get:Input abstract val artifactVersion: Property<String>
    @get:Input abstract val summary: Property<String>
    @get:Input abstract val vcsUrl: Property<String>

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val zstdHeader: RegularFileProperty

    @get:OutputFile abstract val output: RegularFileProperty

    @TaskAction
    fun write() {
        val header = zstdHeader.get().asFile.readText()
        val zstdVersion = listOf("MAJOR", "MINOR", "RELEASE").joinToString(".") { part ->
            Regex("(?m)^#define\\s+ZSTD_VERSION_$part\\s+(\\d+)").find(header)?.groupValues?.get(1)
                ?: throw GradleException("ZSTD_VERSION_$part not found in zstd.h")
        }
        val purl = "pkg:maven/${group_.get()}/${artifact.get()}@${artifactVersion.get()}"
        val zstdPurl = "pkg:github/meta/zstd@v$zstdVersion"
        val meta = mapOf("name" to "Meta Platforms, Inc.", "url" to listOf("https://github.com/meta"))
        fun vcs(url: String) = listOf(mapOf("type" to "vcs", "url" to url))
        val bom = mapOf(
            "\$schema" to "http://cyclonedx.org/schema/bom-1.7.schema.json",
            "bomFormat" to "CycloneDX",
            "specVersion" to "1.7",
            "serialNumber" to "urn:uuid:${UUID.nameUUIDFromBytes(purl.toByteArray())}",
            "version" to 1,
            "metadata" to mapOf(
                "component" to mapOf(
                    "type" to "library",
                    "bom-ref" to purl,
                    "group" to group_.get(),
                    "name" to artifact.get(),
                    "version" to artifactVersion.get(),
                    "description" to summary.get(),
                    "licenses" to listOf(mapOf("license" to mapOf("id" to "BSD-2-Clause", "acknowledgement" to "declared"))),
                    "purl" to purl,
                    "externalReferences" to vcs(vcsUrl.get()),
                )
            ),
            "components" to listOf(
                mapOf(
                    "type" to "library",
                    "bom-ref" to zstdPurl,
                    "supplier" to meta,
                    "manufacturer" to meta,
                    "name" to "Zstandard",
                    "version" to zstdVersion,
                    "description" to "Zstandard - Fast real-time compression algorithm (native library)",
                    "licenses" to listOf(mapOf("expression" to "BSD-3-Clause OR GPL-2.0-only", "acknowledgement" to "concluded")),
                    "cpe" to "cpe:2.3:a:facebook:zstandard:$zstdVersion:*:*:*:*:*:*:*",
                    "purl" to zstdPurl,
                    "externalReferences" to vcs("https://github.com/meta/zstd"),
                )
            ),
            "dependencies" to listOf(
                mapOf("ref" to purl, "dependsOn" to listOf(zstdPurl)),
                mapOf("ref" to zstdPurl, "dependsOn" to emptyList<String>()),
            ),
        )
        output.get().asFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(bom)))
    }
}
