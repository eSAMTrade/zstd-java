pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "zstd-java"

include("jvm")

// The Android Gradle Plugin fails without an SDK, so build hosts that only need the JVM
// artifacts (and have no SDK) simply do not get the module.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").isFile
if (hasAndroidSdk) {
    include("android")
} else {
    logger.lifecycle("No Android SDK (ANDROID_HOME or local.properties): skipping the android module")
}
