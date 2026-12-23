plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.esamtrade.zstd"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles(rootProject.file("consumer-rules.pro"))
        // The library name must match the one Native.java derives from the version.
        externalNativeBuild {
            cmake {
                arguments("-DNATIVE_VERSION=${rootProject.version}")
            }
        }
    }

    testOptions {
        targetSdk = 37
    }

    lint {
        targetSdk = 37
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = rootProject.file("CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile(rootProject.file("src/main/AndroidManifest.xml"))
            java.directories.clear()
            java.directories.add(rootProject.file("src/main/java").absolutePath)
            java.directories.add(rootProject.layout.buildDirectory.dir("generated/zstdVersion").get().asFile.absolutePath)
            resources.directories.add(rootProject.layout.buildDirectory.dir("generated/licenses").get().asFile.absolutePath)
        }
        getByName("androidTest") {
            java.directories.clear()
            java.directories.add(rootProject.file("src/androidTest/java").absolutePath)
        }
    }
}

base.archivesName = "zstd"

tasks.named("preBuild") {
    dependsOn(":generateZstdVersion", ":licenseFiles")
}

dependencies {
    compileOnly(libs.jetbrains.annotations)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
