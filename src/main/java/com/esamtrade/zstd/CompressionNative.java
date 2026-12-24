package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/**
 * The native functions of a {@code ZSTD_CCtx} and a {@code ZSTD_CDict}, without those of {@link JniArrays}. On Java 22+ another variant of this class, in {@code src/main/java22},
 * calls them without JNI.
 */
final class CompressionNative {

    static {
        Native.load();
    }

    private CompressionNative() {
    }

    static native long createCCtx();

    /** Also waits for the worker threads, which can still use the dictionary. */
    static native void freeCCtx(long cctx);

    /** Forgets an unfinished frame. The parameters and the dictionary stay. */
    static native long resetSession(long cctx);

    /** @param parameter one of the C_* values of {@link ZstdConstants} */
    static native long setParameter(long cctx, int parameter, int value);

    static native long refCDict(long cctx, long cdict);

    static native void registerSequenceProducer(long cctx, long state, long function);

    static native long setPledgedSrcSize(long cctx, long size);

    static native @NotNull ZstdFrameProgression getFrameProgression(long cctx);

    static native long compressDirect(long cctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize);

    /**
     * Compresses what remains in a direct buffer into another.
     *
     * @return a {@link StreamResult}
     */
    static long compressDirectStream(long cctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src, int endOp) {
        int dstPosition = dst.position();
        int dstSize = dst.remaining();
        int srcPosition = src.position();
        int srcSize = src.remaining();
        return compressDirectStream(cctx, dst, dstPosition, dstSize, src, srcPosition, srcSize, endOp);
    }

    private static native long compressDirectStream(long cctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize, int endOp);

    /** @return a {@code ZSTD_CDict*}, or 0 */
    static native long createCDictDirect(@NotNull ByteBuffer dict, int offset, int size, boolean byReference, int level, int contentType);

    static native void freeCDict(long cdict);
}
