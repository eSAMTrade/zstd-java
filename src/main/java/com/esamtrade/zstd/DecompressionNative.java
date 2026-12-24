package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/**
 * The native functions of a {@code ZSTD_DCtx} and a {@code ZSTD_DDict}, without those that are only in {@link JniArrays}. On Java 22+ another variant of this class, in
 * {@code src/main/java22}, calls them without JNI.
 */
final class DecompressionNative {

    static {
        Native.load();
    }

    private DecompressionNative() {
    }

    static native long createDCtx();

    static native void freeDCtx(long dctx);

    /** Forgets an unfinished frame. The parameters and the dictionary stay. */
    static native long resetSession(long dctx);

    /** @param parameter one of the D_* values of {@link ZstdConstants} */
    static native long setParameter(long dctx, int parameter, int value);

    static native long refDDict(long dctx, long ddict);

    static native long decompressDirect(long dctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize);

    static long decompress(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        return JniArrays.decompress(dctx, dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    /** @return a {@link StreamResult} */
    static long decompressStream(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        return JniArrays.decompressStream(dctx, dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    /**
     * Decompresses what remains in a buffer into another.
     *
     * @return a {@link StreamResult}
     */
    static long decompressStream(long dctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        if (!dst.isDirect() || !src.isDirect()) {
            return JniArrays.decompressStream(dctx, dst, src);
        }
        int dstPosition = dst.position();
        int dstSize = dst.remaining();
        int srcPosition = src.position();
        int srcSize = src.remaining();
        return decompressDirectStream(dctx, dst, dstPosition, dstSize, src, srcPosition, srcSize);
    }

    private static native long decompressDirectStream(long dctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize);

    /** @return a {@code ZSTD_DDict*}, or 0 */
    static native long createDDictDirect(@NotNull ByteBuffer dict, int offset, int size, boolean byReference, int contentType);

    static native void freeDDict(long ddict);
}
