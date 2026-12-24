package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/**
 * The native functions that need no context. On Java 22+ another variant of this class, in {@code src/main/java22}, calls them without JNI.
 */
final class ZstdNative {

    static {
        Native.load();
    }

    private ZstdNative() {
    }

    static native long compressUnsafe(long dst, long dstSize, long src, long srcSize, int level, boolean checksum);

    static native long decompressUnsafe(long dst, long dstSize, long src, long srcSize);

    static native long compressBound(long size);

    static native boolean isError(long code);

    static native @NotNull String getErrorName(long code);

    static native long getErrorCode(long code);

    static long findFrameCompressedSize(byte @NotNull [] src, int offset, int size) {
        return JniArrays.findFrameCompressedSize(src, offset, size);
    }

    static native long findFrameCompressedSizeDirect(@NotNull ByteBuffer src, int offset, int size);

    static native long getFrameContentSize(byte @NotNull [] src, int offset, int size, boolean magicless);

    static native long getFrameContentSizeDirect(@NotNull ByteBuffer src, int offset, int size, boolean magicless);

    static native long getDictIdFromFrame(byte @NotNull [] src, int size);

    static native long getDictIdFromFrameDirect(@NotNull ByteBuffer src, int size);

    static native long getDictIdFromDict(byte @NotNull [] dict, int offset, int size);

    static native long getDictIdFromDictDirect(@NotNull ByteBuffer dict, int offset, int size);

    /** @param sampleSizes none is negative, and {@code samples} has at least as many bytes as they say */
    static native long trainFromBufferDirect(@NotNull ByteBuffer samples, int @NotNull [] sampleSizes, @NotNull ByteBuffer dict, boolean legacy, int level);
}
