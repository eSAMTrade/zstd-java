# Shrinker rules for apps that use zstd-java. The Android Gradle Plugin applies them
# to any app that depends on the AAR and minifies with R8 or ProGuard.
#
# The native code finds the members below by name, so they must keep their names,
# and R8 must not remove them: it cannot see that native code uses them.

# JNI binds native methods by class and method name, and by parameter types for
# overloaded ones.
-keepclasseswithmembernames,includedescriptorclasses class com.esamtrade.zstd.** {
    native <methods>;
}

# ZstdCompressCtx.getFrameProgression() creates this in native code, finding the
# class and its constructor by name.
-keep class com.esamtrade.zstd.ZstdFrameProgression {
    <init>(long, long, long, long, int, int);
}

# ZstdSeekableInputStream reads its source through these, called from native code.
-keepclassmembers class com.esamtrade.zstd.ZstdSeekableInputStream {
    void readSource(int);
    boolean seekSource(long, boolean);
}
