// Shared by :jvm and :android. The sources of both live in src/.
// -PreleaseVersion=<version> overrides the version file for a release.
version = providers.gradleProperty("releaseVersion").orNull?.takeIf { it.isNotBlank() }
    ?: file("version").readText().trim()

tasks.register("generateZstdVersion") {
    description = "Generates ZstdVersion.java from the version file"
    val zstdVersion = version.toString()
    val outputDir = layout.buildDirectory.dir("generated/zstdVersion")
    inputs.property("version", zstdVersion)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("com/esamtrade/zstd/util/ZstdVersion.java").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package com.esamtrade.zstd.util;\n\npublic final class ZstdVersion {\n" +
                "\tpublic static final String VERSION = \"$zstdVersion\";\n\n" +
                "\tprivate ZstdVersion() {\n\t}\n}\n"
        )
    }
}

// The licenses travel inside every binary and source artifact, as they require.
tasks.register<Sync>("licenseFiles") {
    val zstdLicense = file("third_party/zstd/LICENSE")
    doFirst { check(zstdLicense.isFile) { "No zstd sources. Run: git submodule update --init" } }
    into(layout.buildDirectory.dir("generated/licenses"))
    into("META-INF/zstd-java") {
        from("LICENSE")
        from("licenses")
        from("third_party/zstd/LICENSE") { rename { "zstd-BSD-3-Clause.txt" } }
    }
}
