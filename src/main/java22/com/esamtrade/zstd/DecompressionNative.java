package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/** The variant of this class for Java 22+: the base one, in {@code src/main/java}, documents the methods. */
final class DecompressionNative {

    private DecompressionNative() {
    }

    static long createDCtx() {
        return ZstdBinding.createDCtx().address();
    }

    static void freeDCtx(long dctx) {
        ZstdBinding.freeDCtx(MemorySegment.ofAddress(dctx));
    }

    static long resetSession(long dctx) {
        return ZstdBinding.resetDCtxSession(MemorySegment.ofAddress(dctx));
    }

    static long setParameter(long dctx, int parameter, int value) {
        MemorySegment context = MemorySegment.ofAddress(dctx);
        return ZstdBinding.setDCtxParameter(context, parameter, value);
    }

    static long refDDict(long dctx, long ddict) {
        MemorySegment context = MemorySegment.ofAddress(dctx);
        MemorySegment dict = MemorySegment.ofAddress(ddict);
        return ZstdBinding.refDDict(context, dict);
    }

    static long decompressDirect(long dctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        MemorySegment context = MemorySegment.ofAddress(dctx);
        MemorySegment dstPart = ZstdBinding.getPart(dst, dstOffset, dstSize);
        MemorySegment srcPart = ZstdBinding.getPart(src, srcOffset, srcSize);
        return ZstdBinding.decompressDCtx(context, dstPart, srcPart);
    }

    static long decompress(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        if (!ZstdBinding.isShort(dstSize, srcSize)) {
            return JniArrays.decompress(dctx, dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
        MemorySegment context = MemorySegment.ofAddress(dctx);
        MemorySegment dstPart = ZstdBinding.getPart(dst, dstOffset, dstSize);
        MemorySegment srcPart = ZstdBinding.getPart(src, srcOffset, srcSize);
        return ZstdBinding.decompressDCtxCritical(context, dstPart, srcPart);
    }

    static long decompressStream(long dctx, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        if (!ZstdBinding.isShort(dstSize, srcSize)) {
            return JniArrays.decompressStream(dctx, dst, dstOffset, dstSize, src, srcOffset, srcSize);
        }
        MemorySegment context = MemorySegment.ofAddress(dctx);
        MemorySegment dstPart = ZstdBinding.getPart(dst, dstOffset, dstSize);
        MemorySegment srcPart = ZstdBinding.getPart(src, srcOffset, srcSize);
        return ZstdBinding.decompressStreamCritical(context, dstPart, srcPart);
    }

    static long decompressStream(long dctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        MemorySegment context = MemorySegment.ofAddress(dctx);
        if (dst.isDirect() && src.isDirect()) {
            MemorySegment dstPart = MemorySegment.ofBuffer(dst);
            MemorySegment srcPart = MemorySegment.ofBuffer(src);
            return ZstdBinding.decompressStream(context, dstPart, srcPart);
        }
        int dstSize = dst.remaining();
        int srcSize = src.remaining();
        if (!ZstdBinding.isShort(dstSize, srcSize)) {
            return JniArrays.decompressStream(dctx, dst, src);
        }
        MemorySegment dstPart = ZstdBinding.getRemaining(dst);
        MemorySegment srcPart = ZstdBinding.getRemaining(src);
        return ZstdBinding.decompressStreamCritical(context, dstPart, srcPart);
    }

    static long createDDictDirect(@NotNull ByteBuffer dict, int offset, int size, boolean byReference, int contentType) {
        MemorySegment part = ZstdBinding.getPart(dict, offset, size);
        return ZstdBinding.createDDict(part, byReference, contentType).address();
    }

    static void freeDDict(long ddict) {
        ZstdBinding.freeDDict(MemorySegment.ofAddress(ddict));
    }
}
