package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;

/**
 * The native functions that take arrays. All versions of Java call them through JNI, as FFM can pass an array only to a call during which the JVM cannot stop the thread: on Java
 * 22+ {@link DecompressionNative} makes such calls, but only short ones.
 * <p>
 * The {@code producer} of the methods that compress is the sequence producer of the context. It can be Java code, which must not run while JNI holds an array: if there is one, the
 * native code works on copies of the arrays.
 */
final class JniArrays {

    static {
        Native.load();
    }

    private JniArrays() {
    }

    static native long compress(long cctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize, @Nullable SequenceProducer producer);

    /**
     * @param src null if there is nothing more to compress
     * @return a {@link StreamResult}
     */
    static native long compressStream(long cctx, byte @NotNull [] dst, int dstOffset, int dstSize,
                                      byte @Nullable [] src, int srcOffset, int srcSize, int endOp, @Nullable SequenceProducer producer);

    private static native long compressArrayToDirectStream(long cctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize,
                                                           byte @NotNull [] src, int srcOffset, int srcSize, int endOp, @Nullable SequenceProducer producer);

    private static native long compressDirectToArrayStream(long cctx, byte @NotNull [] dst, int dstOffset, int dstSize,
                                                           @NotNull ByteBuffer src, int srcOffset, int srcSize, int endOp, @Nullable SequenceProducer producer);

    /**
     * Compresses what remains in a buffer into another. At least one of the two is not direct.
     *
     * @return a {@link StreamResult}
     */
    static long compressStream(long cctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src, int endOp, @Nullable SequenceProducer producer) {
        int dstOffset = getOffset(dst);
        int dstSize = dst.remaining();
        int srcOffset = getOffset(src);
        int srcSize = src.remaining();
        if (src.isDirect()) {
            byte[] dstArray = dst.array();
            return compressDirectToArrayStream(cctx, dstArray, dstOffset, dstSize, src, srcOffset, srcSize, endOp, producer);
        }
        byte[] srcArray = src.array();
        if (dst.isDirect()) {
            return compressArrayToDirectStream(cctx, dst, dstOffset, dstSize, srcArray, srcOffset, srcSize, endOp, producer);
        }
        byte[] dstArray = dst.array();
        return compressStream(cctx, dstArray, dstOffset, dstSize, srcArray, srcOffset, srcSize, endOp, producer);
    }

    /** Where what remains in a buffer starts: in its array, if it has one. */
    private static int getOffset(@NotNull ByteBuffer buffer) {
        return buffer.isDirect() ? buffer.position() : buffer.arrayOffset() + buffer.position();
    }

    static native long decompress(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    static native long decompressArrayToDirect(long dctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    static native long decompressDirectToArray(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize);

    /** @return a {@link StreamResult} */
    static native long decompressStream(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    private static native long decompressArrayToDirectStream(long dctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    private static native long decompressDirectToArrayStream(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize);

    /**
     * Decompresses what remains in a buffer into another. At least one of the two is not direct.
     *
     * @return a {@link StreamResult}
     */
    static long decompressStream(long dctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        int dstOffset = getOffset(dst);
        int dstSize = dst.remaining();
        int srcOffset = getOffset(src);
        int srcSize = src.remaining();
        if (src.isDirect()) {
            byte[] dstArray = dst.array();
            return decompressDirectToArrayStream(dctx, dstArray, dstOffset, dstSize, src, srcOffset, srcSize);
        }
        byte[] srcArray = src.array();
        if (dst.isDirect()) {
            return decompressArrayToDirectStream(dctx, dst, dstOffset, dstSize, srcArray, srcOffset, srcSize);
        }
        byte[] dstArray = dst.array();
        return decompressStream(dctx, dstArray, dstOffset, dstSize, srcArray, srcOffset, srcSize);
    }

    /** Copies a dictionary into a {@code ZSTD_CCtx}. */
    static native long loadCDict(long cctx, byte @NotNull [] dict, int contentType);

    /** Copies a dictionary into a {@code ZSTD_DCtx}. */
    static native long loadDDict(long dctx, byte @NotNull [] dict, int contentType);

    /** @return a {@code ZSTD_CDict*} with a copy of the dictionary, or 0 */
    static native long createCDict(byte @NotNull [] dict, int offset, int size, int level, int contentType);

    /** @return a {@code ZSTD_DDict*} with a copy of the dictionary, or 0 */
    static native long createDDict(byte @NotNull [] dict, int offset, int size, int contentType);

    /** Works on copies in native memory, as training takes long. */
    static native long trainFromBuffer(byte @NotNull [][] samples, byte @NotNull [] dict, boolean legacy, int level);

    static native long findFrameCompressedSize(byte @NotNull [] src, int offset, int size);
}
