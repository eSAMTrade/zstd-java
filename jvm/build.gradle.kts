import com.vanniktech.maven.publish.DeploymentValidation

plugins {
    `java-library`
    scala
    jacoco
    alias(libs.plugins.maven.publish)
}

group = "com.esamtrade"
version = rootProject.version

base.archivesName = "zstd"

val projectSummary = "Java bindings for Zstd native library that provides fast and high " +
    "compression lossless algorithm for Java and all JVM languages."
val projectUrl = "https://github.com/eSAMTrade/zstd-java"
val ffmRelease = 22
// BucketBase, which only tests use, needs it.
val bucketbaseRelease = 25
val hasFfm = JavaVersion.current().majorVersion.toInt() >= ffmRelease

// ---------------------------------------------------------------- sources

sourceSets {
    main {
        java.setSrcDirs(listOf(rootProject.file("src/main/java")))
        java.srcDir(rootProject.tasks.named("generateZstdVersion"))
        resources.setSrcDirs(emptyList<File>())
    }
    test {
        // New tests are Java, run by JUnit; the Scala ones are run by ScalaTest.
        java.setSrcDirs(listOf(rootProject.file("src/test/java")))
        scala.setSrcDirs(listOf(rootProject.file("src/test/scala")))
        // The tests open their data files by path, relative to the root project.
        resources.setSrcDirs(emptyList<File>())
    }
}

// Tests of what only the FFM implementation has. They run with the JUnit tests of the packaged jar.
val ffmTest: SourceSet = sourceSets.create("ffmTest") {
    java.setSrcDirs(listOf(rootProject.file("src/test/java22")))
    resources.setSrcDirs(emptyList<File>())
}

// Tests with BucketBase, on JDK 25+. They run with the JUnit tests of the packaged jar, FFM and JNI.
val bucketbaseTest: SourceSet = sourceSets.create("bucketbaseTest") {
    java.setSrcDirs(listOf(rootProject.file("src/test/java25")))
    resources.setSrcDirs(emptyList<File>())
}

dependencies {
    compileOnly(libs.jetbrains.annotations)
    testImplementation(libs.scala.library)
    testImplementation(libs.scalatest)
    testImplementation(libs.scalacheck)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // Not in the test source set: that is for Java 8, and nothing of this may reach the published jars or POM.
    "bucketbaseTestImplementation"(libs.bucketbase)
    "bucketbaseTestImplementation"(libs.junit.jupiter)
    "bucketbaseTestImplementation"(files(tasks.compileJava, tasks.compileTestJava))
}

// ---------------------------------------------------------------- Java

tasks.compileJava {
    options.release = 8
    options.compilerArgs.add("-Xlint:all,-options") // without the warning that Java 8 is old
}

tasks.compileTestJava {
    options.release = 8
}

// Multi-Release: on JDK 22+ these classes win over their same-named copies at the jar root.
val compileFfm = tasks.register<JavaCompile>("compileFfm") {
    description = "Compiles the FFM implementation for META-INF/versions/$ffmRelease"
    source(rootProject.file("src/main/java22"))
    classpath = files(tasks.compileJava) + sourceSets.main.get().compileClasspath
    destinationDirectory = layout.buildDirectory.dir("classes/java/ffm")
    options.release = ffmRelease
    options.compilerArgs.add("-Xlint:all,-restricted") // calling native code, which is restricted, is what these classes are for
    onlyIf("JDK $ffmRelease+") { hasFfm }
}

tasks.named<JavaCompile>("compileFfmTestJava") {
    options.release = ffmRelease
    // The FFM classes come before the ones that they replace.
    classpath = files(compileFfm, tasks.compileJava, sourceSets.test.get().output.classesDirs) +
        sourceSets.test.get().compileClasspath
    onlyIf("JDK $ffmRelease+") { hasFfm }
}

tasks.named<JavaCompile>("compileBucketbaseTestJava") {
    options.release = bucketbaseRelease
    onlyIf("JDK $bucketbaseRelease+") { JavaVersion.current().majorVersion.toInt() >= bucketbaseRelease }
}

val compileModuleInfo = tasks.register<JavaCompile>("compileModuleInfo") {
    source(layout.projectDirectory.dir("module-info"))
    val classes = tasks.compileJava.flatMap { it.destinationDirectory }
    inputs.files(classes)
    classpath = files()
    destinationDirectory = layout.buildDirectory.dir("classes/java/moduleInfo")
    options.release = 9
    options.javaModuleVersion = project.version.toString()
    options.compilerArgumentProviders.add(CommandLineArgumentProvider {
        listOf("--patch-module", "com.esamtrade.zstd=${classes.get().asFile}")
    })
}

// ---------------------------------------------------------------- native library

val hostOs = System.getProperty("os.name").lowercase().let {
    when {
        it.startsWith("win") -> "win"
        it.startsWith("mac") || it.startsWith("darwin") -> "darwin"
        else -> it.replace(' ', '_')
    }
}
// -PtargetOs / -PtargetArch / CC select a cross build; -PskipNative packages prebuilt libraries only.
val nativeOs = providers.gradleProperty("targetOs").getOrElse(hostOs)
val nativeArch = providers.gradleProperty("targetArch").getOrElse(System.getProperty("os.arch"))
val suffixes = mapOf("win" to "dll", "darwin" to "dylib")
fun libraryPath(os: String, arch: String) = "$os/$arch/libzstd-java-$version.${suffixes[os] ?: "so"}"

// Libraries built elsewhere (CI) are dropped into this tree, as <os>/<arch>/<library>.
val nativeRoot = layout.buildDirectory.dir("native")
val buildsNative = !providers.gradleProperty("skipNative").isPresent

val compileNative = tasks.register<NativeBuild>("compileNative") {
    sourceDir = rootProject.file("src/main/native")
    zstdDir = rootProject.file("third_party/zstd")
    windowsIncludeDir = rootProject.file("src/windows/include")
    versionScript = rootProject.file("src/main/native/jni-exports.map")
    exportedSymbols = rootProject.file("src/main/native/jni-exports.list")
    targetOs = nativeOs
    targetArch = nativeArch
    compiler = providers.environmentVariable("CC").orElse("gcc")
    // The JDK with the JNI headers
    jdkHome = providers.gradleProperty("jniHome").filter { it.isNotBlank() }.orElse(System.getProperty("java.home"))
    library = nativeRoot.map { it.file(libraryPath(nativeOs, nativeArch)) }
}

// A library of another version would be packaged and then never found at run time.
val checkNativeVersions = tasks.register("checkNativeVersions") {
    val root = nativeRoot.get().asFile
    val expected = project.version.toString()
    mustRunAfter(compileNative)
    doLast {
        val stale = root.walkTopDown()
            .filter { it.isFile && it.nameWithoutExtension != "libzstd-java-$expected" }
            .map { it.relativeTo(root).path }.toList()
        if (stale.isNotEmpty()) throw GradleException(
            "$root has libraries that are not of version $expected (rebuild or delete them): ${stale.joinToString()}")
    }
}
tasks.withType<Jar>().configureEach { dependsOn(checkNativeVersions) }

sourceSets.main {
    output.dir(
        mapOf("builtBy" to if (buildsNative) listOf(compileNative) else emptyList<Any>()),
        nativeRoot,
    )
}

// ---------------------------------------------------------------- jars

/** Classifier of every per-platform jar, and the library it carries. */
val platforms = listOf(
    "linux" to "amd64", "linux" to "i386", "linux" to "aarch64", "linux" to "arm",
    "linux" to "ppc64le", "linux" to "ppc64", "linux" to "loongarch64", "linux" to "s390x",
    "linux" to "riscv64", "aix" to "ppc64", "darwin" to "x86_64", "darwin" to "aarch64",
    "freebsd" to "amd64", "freebsd" to "i386", "win" to "x86", "win" to "amd64", "win" to "aarch64",
).associate { (os, arch) -> "${os}_$arch" to listOf(libraryPath(os, arch)) } +
    ("cloud" to listOf(
        libraryPath("linux", "amd64"), libraryPath("linux", "aarch64"), libraryPath("darwin", "aarch64"),
    ))

// Nothing we have can build for AIX, so a release does not require it.
val optionalPlatforms = providers.gradleProperty("optionalPlatforms").getOrElse("aix_ppc64")
    .split(',').filter { it.isNotBlank() }.toSet()

val osgiVersion = version.toString().replace("-", ".")
val nativeCode = listOf(
    Triple("darwin", "x86_64", "osname=MacOS;osname=MacOSX"),
    Triple("darwin", "aarch64", "osname=MacOS;osname=MacOSX"),
    Triple("freebsd", "amd64", "osname=FreeBSD"), Triple("freebsd", "i386", "osname=FreeBSD"),
    Triple("linux", "aarch64", "osname=Linux"), Triple("linux", "amd64", "osname=Linux"),
    Triple("linux", "arm", "osname=Linux"), Triple("linux", "i386", "osname=Linux"),
    Triple("linux", "loongarch64", "osname=Linux"), Triple("linux", "ppc64", "osname=Linux"),
    Triple("linux", "ppc64le", "osname=Linux"), Triple("linux", "riscv64", "osname=Linux"),
    Triple("linux", "s390x", "osname=Linux"), Triple("win", "amd64", "osname=Win32"),
    Triple("win", "aarch64", "osname=Win32"), Triple("win", "x86", "osname=Win32"),
    Triple("aix", "ppc64", "osname=AIX"),
)

val bundleManifest = mapOf(
    "Bnd-LastModified" to System.currentTimeMillis().toString(),
    "Bundle-Name" to "zstd-java",
    "Bundle-SymbolicName" to "com.esamtrade.zstd",
    "Bundle-Description" to projectSummary,
    "Bundle-Vendor" to "eSAMTrade",
    "Bundle-License" to "https://opensource.org/licenses/BSD-2-Clause;description=BSD 2-Clause License",
    "Bundle-Version" to osgiVersion,
    "Bundle-ManifestVersion" to "2",
    "Bundle-NativeCode" to nativeCode.joinToString(",") { (os, arch, names) ->
        "${libraryPath(os, arch)};$names;processor=$arch"
    },
    "Export-Package" to "com.esamtrade.zstd;version=\"$osgiVersion\"," +
        "com.esamtrade.zstd.util;version=\"$osgiVersion\"",
    "Import-Package" to "org.osgi.framework;resolution:=optional",
    "Private-Package" to nativeCode.joinToString(",") { (os, arch, _) -> "$os.$arch" },
    "Require-Capability" to "osgi.ee;filter:=\"(&(osgi.ee=JavaSE)(version>=1.8))\"",
)

/** What every binary jar has besides the base classes and the native libraries. */
fun Jar.multiReleaseContent() {
    manifest.attributes(
        "Specification-Title" to "zstd-java",
        "Specification-Version" to project.version,
        "Specification-Vendor" to "eSAMTrade",
        "Implementation-Title" to "zstd-java",
        "Implementation-Version" to project.version,
        "Implementation-Vendor" to "eSAMTrade",
        "Implementation-Vendor-Id" to project.group,
        "Multi-Release" to "true",
    )
    // The directories only: the tasks' other outputs are compiler bookkeeping.
    from(compileFfm.flatMap { it.destinationDirectory }) { into("META-INF/versions/$ffmRelease") }
    from(compileModuleInfo.flatMap { it.destinationDirectory })
    from(rootProject.tasks.named("licenseFiles"))
    doLast {
        val jar = archiveFile.get().asFile
        verifyMultiRelease(jar, ffmRelease, logger)
        verifyModuleDescriptor(jar, logger)
    }
}

tasks.jar {
    multiReleaseContent()
    manifest.attributes(bundleManifest)
}

val platformJars = platforms.map { (classifier, libraries) ->
    tasks.register<Jar>("jar_$classifier") {
        archiveClassifier = classifier
        multiReleaseContent()
        from(sourceSets.main.get().output) {
            include { it.isDirectory || it.name.endsWith(".class") || it.relativePath.pathString in libraries }
        }
        includeEmptyDirs = false
        val expected = libraries.map { nativeRoot.get().file(it).asFile }
        // A jar without its library is useless, so it is not produced at all.
        onlyIf("native libraries present") { expected.all { it.isFile } }
        doFirst { check(expected.all { it.isFile }) }
    }
}

tasks.register("platformJars") {
    description = "Builds the per-platform jars whose native libraries are present"
    dependsOn(platformJars)
    val all = platforms.mapValues { (_, libs) -> libs.map { nativeRoot.get().file(it).asFile } }
    val strict = providers.gradleProperty("requireAllNatives").isPresent
    val optional = optionalPlatforms
    doLast {
        val missing = all.filterValues { files -> !files.all { it.isFile } }.keys
        if (missing.isEmpty()) return@doLast
        val message = "No jar for ${missing.size} platform(s), native library missing: ${missing.joinToString()}"
        if (strict && (missing - optional).isNotEmpty()) throw GradleException(message) else logger.warn(message)
    }
}

// ---------------------------------------------------------------- sources, javadoc, SBOM

// The sources and javadoc jars are created by the publishing plugin.
tasks.withType<Jar>().matching { it.name == "sourcesJar" }.configureEach {
    from(rootProject.tasks.named("licenseFiles"))
    from(rootProject.file("src/main/java22")) { into("META-INF/versions/$ffmRelease") }
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).apply {
        addStringOption("-release", "8")
        addBooleanOption("Xdoclint:all,-missing", true)
    }
}

val cyclonedxBom = tasks.register<CycloneDxBom>("cyclonedxBom") {
    group_ = project.group.toString()
    artifact = "zstd"
    artifactVersion = project.version.toString()
    summary = projectSummary
    vcsUrl = projectUrl
    zstdHeader = rootProject.file("third_party/zstd/lib/zstd.h")
    output = layout.buildDirectory.file("sbom/zstd-${project.version}-cyclonedx.json")
}

tasks.assemble {
    dependsOn("platformJars", cyclonedxBom)
}

// ---------------------------------------------------------------- tests

val testJavaHome = providers.gradleProperty("testJavaHome").orNull
val testRelease = testJavaHome?.let { home ->
    val line = file("$home/release").readLines().first { it.startsWith("JAVA_VERSION=") }
    line.substringAfter('"').removePrefix("1.").substringBefore('.').substringBefore('"').toInt()
} ?: JavaVersion.current().majorVersion.toInt()
// Gradle wants the file to exist, and on Windows that is java.exe.
val testJava = testJavaHome?.let { "$it/bin/java" + if (hostOs == "win") ".exe" else "" }

/** Runs the ScalaTest suite in its own JVM; -PtestJavaHome picks which one. */
fun registerSuite(name: String, what: String, mainClasses: Any, vararg jvmOptions: String) =
    tasks.register<JavaExec>(name) {
        group = "verification"
        description = what
        val testClasses = sourceSets.test.get().output.classesDirs
        // Nothing but the given main classes may provide com.esamtrade.zstd, or the jar
        // runs would silently test the loose classes instead.
        classpath = files(mainClasses, testClasses, configurations.testRuntimeClasspath)
        mainClass = "org.scalatest.tools.Runner"
        workingDir = rootDir
        if (testJava != null) executable(testJava)
        if (testRelease >= ffmRelease) jvmArgs("--enable-native-access=ALL-UNNAMED")
        jvmArgs(*jvmOptions)
        // ScalaTest takes a space separated runpath, and succeeds when it finds nothing to run:
        // hence the JUnit XML report, checked below.
        val report = layout.buildDirectory.dir("test-results/$name")
        argumentProviders.add(CommandLineArgumentProvider {
            listOf("-R", testClasses.files.joinToString(" "), "-o", "-u", report.get().asFile.path)
        })
        doFirst { report.get().asFile.deleteRecursively() }
        doLast {
            val suites = report.get().asFile.listFiles { f -> f.extension == "xml" }.orEmpty()
            val tests = suites.sumOf { f ->
                Regex("<testsuite[^>]*\\stests=\"(\\d+)\"").find(f.readText())!!.groupValues[1].toInt()
            }
            if (tests == 0) throw GradleException("$path ran no tests")
            logger.lifecycle("$path: $tests tests in ${suites.size} suites")
        }
    }

val scalaTest = registerSuite(
    "scalaTest", "Tests the JNI implementation, from the class directories",
    sourceSets.main.get().output,
)
val packagedTest = registerSuite("packagedTest", "Tests the packaged jar (FFM on JDK 22+)", tasks.jar)
val packagedTestJni = registerSuite(
    "packagedTestJni", "Tests the packaged jar with Multi-Release off (JNI)", tasks.jar,
    "-Djdk.util.jar.enableMultiRelease=false",
)
packagedTestJni { mustRunAfter(packagedTest) }
packagedTest { mustRunAfter(scalaTest) }

/** Adds the tests with BucketBase, which is only on the class path of these runs. */
fun Test.withBucketbase() {
    if (testRelease >= bucketbaseRelease) {
        testClassesDirs += bucketbaseTest.output.classesDirs
        classpath += bucketbaseTest.output.classesDirs + configurations["bucketbaseTestRuntimeClasspath"]
            .incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.files
    }
}

/** Makes a task run the JUnit tests against the given main classes, on -PtestJavaHome if set. */
fun Test.junitSuite(mainClasses: Any) {
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = files(mainClasses, testClassesDirs, configurations.testRuntimeClasspath)
    if (testJava != null) executable = testJava
    if (testRelease >= ffmRelease) jvmArgs("--enable-native-access=ALL-UNNAMED")
    testLogging { events("failed") }
}

// The built-in test task runs the JUnit tests from the class directories, after the ScalaTest ones.
tasks.test {
    junitSuite(sourceSets.main.get().output)
    dependsOn(scalaTest)
}
val packagedJUnit = tasks.register<Test>("packagedJUnit") {
    description = "JUnit tests of the packaged jar (FFM on JDK 22+)"
    junitSuite(tasks.jar)
    if (testRelease >= ffmRelease) {
        testClassesDirs += ffmTest.output.classesDirs
        classpath += ffmTest.output.classesDirs
    }
    withBucketbase()
}
val packagedJUnitJni = tasks.register<Test>("packagedJUnitJni") {
    description = "JUnit tests of the packaged jar with Multi-Release off (JNI)"
    junitSuite(tasks.jar)
    withBucketbase()
    jvmArgs("-Djdk.util.jar.enableMultiRelease=false")
}
packagedTest { dependsOn(packagedJUnit) }
packagedTestJni { dependsOn(packagedJUnitJni) }

tasks.check {
    dependsOn(tasks.test, packagedTest, packagedTestJni)
}

jacoco {
    toolVersion = "0.8.14"
    applyTo(scalaTest.get())
    applyTo(packagedTest.get())
}
listOf(scalaTest, tasks.test, packagedTest, packagedJUnit).forEach {
    it.configure { extensions.configure<JacocoTaskExtension> { isEnabled = testJavaHome == null } }
}

/** The Java code of one of the two implementations, all of which the tests have to run. */
fun registerCoverage(name: String, classes: Any, sources: Any, vararg tests: TaskProvider<*>) {
    // Without data JaCoCo's tasks are skipped, or use that of an older run: neither may pass.
    val data = tasks.register("${name}Data") {
        dependsOn(*tests)
        doLast {
            if (testJavaHome != null) throw GradleException(
                "Coverage is not measured with -PtestJavaHome: run $name without it")
            val missing = tests.map { it.get() }
                .filterNot { it.extensions.getByType<JacocoTaskExtension>().destinationFile!!.isFile }
            if (missing.isNotEmpty()) throw GradleException(
                "No coverage data from ${missing.joinToString { it.path }}")
        }
    }
    val verify = tasks.register<JacocoCoverageVerification>("${name}Verification") {
        tests.forEach { executionData(it.get()) }
        classDirectories.from(classes)
        violationRules.rule {
            listOf("LINE", "BRANCH").forEach { what ->
                limit {
                    counter = what
                    minimum = BigDecimal.ONE
                }
            }
        }
        dependsOn(data)
    }
    tasks.register<JacocoReport>(name) {
        group = "verification"
        description = "Reports the coverage by tests, and fails if a line or a branch has none"
        tests.forEach { executionData(it.get()) }
        classDirectories.from(classes)
        sourceDirectories.from(sources)
        reports {
            xml.required = true
            html.required = true
        }
        dependsOn(data)
    }
    verify { mustRunAfter(name) }
    tasks.named(name) { finalizedBy(verify) }
}

registerCoverage("coverage", tasks.compileJava, sourceSets.main.get().java.srcDirs, scalaTest, tasks.test)
if (hasFfm) {
    registerCoverage("coverageFfm", compileFfm.map { it.destinationDirectory }, rootProject.file("src/main/java22"),
        packagedTest, packagedJUnit)
}

// ---------------------------------------------------------------- publishing (see PUBLISHING.md)

val androidModule = findProject(":android")
val hasSigningKey = providers.gradleProperty("signingInMemoryKey").isPresent

mavenPublishing {
    coordinates("com.esamtrade", "zstd", version.toString())
    publishToMavenCentral(true, DeploymentValidation.PUBLISHED)
    // Without a key, publishToMavenLocal stays usable; Central uploads are refused below.
    if (hasSigningKey) signAllPublications()

    pom {
        name = "zstd-java"
        packaging = "jar"
        description = projectSummary
        url = projectUrl
        organization {
            name = "eSAMTrade"
            url = "https://github.com/eSAMTrade"
        }
        licenses {
            license {
                name = "BSD 2-Clause License"
                url = "https://opensource.org/licenses/BSD-2-Clause"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "esamtrade"
                name = "eSAMTrade"
                email = "contact@esamtrade.com"
            }
        }
        scm {
            connection = "scm:git:git://github.com/eSAMTrade/zstd-java.git"
            developerConnection = "scm:git:ssh://git@github.com/eSAMTrade/zstd-java.git"
            url = projectUrl
        }
    }
}

// The plugin publishes the Java component (main, sources and javadoc jars); the rest is added here.
publishing.publications.withType<MavenPublication>().configureEach {
    platforms.forEach { (classifier, libraries) ->
        if (libraries.all { nativeRoot.get().file(it).asFile.isFile || (buildsNative && it == libraryPath(nativeOs, nativeArch)) }) {
            artifact(tasks.named("jar_$classifier"))
        }
    }
    if (androidModule != null) {
        artifact(rootProject.file("android/build/outputs/aar/zstd-release.aar")) {
            builtBy(androidModule.tasks.matching { it.name == "assembleRelease" })
        }
    }
    artifact(cyclonedxBom.flatMap { it.output }) {
        classifier = "cyclonedx"
        extension = "json"
        builtBy(cyclonedxBom)
    }
    // compileOnly dependencies are absent from a generated POM
    pom.withXml {
        val dependency = asNode().appendNode("dependencies").appendNode("dependency")
        val annotations = libs.jetbrains.annotations.get()
        dependency.appendNode("groupId", annotations.module.group)
        dependency.appendNode("artifactId", annotations.module.name)
        dependency.appendNode("version", annotations.versionConstraint.requiredVersion)
        dependency.appendNode("scope", "provided")
    }
}

// A Central release is immutable: never upload an incomplete, untested or unsigned one.
tasks.withType<PublishToMavenRepository>().configureEach {
    if (name.endsWith("ToMavenCentralRepository")) {
        dependsOn(tasks.check, "platformJars")
        val releaseVersion = project.version.toString()
        val signed = hasSigningKey
        val android = androidModule != null
        val missing = platforms.filterKeys { it !in optionalPlatforms }
            .filterValues { libs -> !libs.all { nativeRoot.get().file(it).asFile.isFile } }.keys
        doFirst {
            val problems = listOfNotNull(
                "the version is a -SNAPSHOT".takeIf { releaseVersion.endsWith("-SNAPSHOT") },
                "no signing key".takeIf { !signed },
                "no Android SDK, so no AAR".takeIf { !android },
                "native libraries missing for: ${missing.joinToString()}".takeIf { missing.isNotEmpty() },
            )
            if (problems.isNotEmpty()) throw GradleException("Not publishing: ${problems.joinToString("; ")}")
        }
    }
}
