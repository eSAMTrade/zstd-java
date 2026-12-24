package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/** Checks of the arguments of public methods, and of what native code returns. */
final class Checks {

    private Checks() {
    }

    /** Returns a pointer that native code created, unless it could not. */
    static long requireCreated(long nativePtr, @NotNull String function) {
        if (nativePtr == 0) {
            throw new IllegalStateException(function + " failed");
        }
        return nativePtr;
    }

    /**
     * Whether a function of zstd failed, for one that returns a setting or a size of something in an array or a buffer: these have 31 bits, and an error has more, also where a
     * {@code size_t} has only 32. {@link Zstd#isError} is a native call.
     */
    static boolean isError(long result) {
        return result >>> 31 != 0;
    }

    /** Requires that an array or a buffer of that length has {@code size} bytes from {@code offset} on. */
    static void requireRange(int offset, int size, int length) {
        if ((length | offset | size) < 0 || size > length - offset) {
            throw new IndexOutOfBoundsException(String.format("Range [%s, %<s + %s) out of bounds for length %s", offset, size, length));
        }
    }

    /** Requires that the range is before the limit of the buffer. */
    static void requireRange(@NotNull ByteBuffer buffer, int offset, int size) {
        int limit = buffer.limit();
        requireRange(offset, size, limit);
    }

    static void requireDirect(@NotNull ByteBuffer buffer, @NotNull String name) {
        if (!buffer.isDirect()) {
            throw new IllegalArgumentException(name + " must be a direct buffer");
        }
    }

    static void requireWritable(@NotNull ByteBuffer buffer, @NotNull String name) {
        if (buffer.isReadOnly()) {
            throw new IllegalArgumentException(name + " must be writable");
        }
    }

    /** For the methods that convert a range of a direct buffer into a range of another. */
    static void requireDirectRanges(@NotNull ByteBuffer dstBuff, int dstOffset, int dstSize, @NotNull ByteBuffer srcBuff, int srcOffset, int srcSize) {
        requireDirect(srcBuff, "srcBuff");
        requireDirect(dstBuff, "dstBuff");
        requireWritable(dstBuff, "dstBuff");
        requireRange(srcBuff, srcOffset, srcSize);
        requireRange(dstBuff, dstOffset, dstSize);
    }

    /** For the streaming methods of the contexts that take any buffers. */
    static void requireStreamBuffers(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        requireWritable(dst, "dst");
        if (!src.isDirect() && !src.hasArray()) {
            throw new IllegalArgumentException("src must be a direct or array-backed buffer");
        }
    }

    /** For the streaming methods of the contexts that take only direct buffers. These report another kind as an error of zstd. */
    static void requireDirectStreamBuffers(@NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        requireWritable(dst, "dst");
        if (!dst.isDirect()) {
            throw new ZstdException(-ZstdConstants.ERROR_DST_SIZE_TOO_SMALL);
        }
        if (!src.isDirect()) {
            throw new ZstdException(-ZstdConstants.ERROR_SRC_SIZE_WRONG);
        }
    }
}
