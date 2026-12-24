package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/** The variant of this class for Java 22+: the base one, in {@code src/main/java}, documents the methods. */
final class CompressionNative {

    private CompressionNative() {
    }

    static long createCCtx() {
        return ZstdBinding.createCCtx().address();
    }

    static void freeCCtx(long cctx) {
        ZstdBinding.freeCCtx(MemorySegment.ofAddress(cctx));
    }

    static long resetSession(long cctx) {
        return ZstdBinding.resetCCtxSession(MemorySegment.ofAddress(cctx));
    }

    static long setParameter(long cctx, int parameter, int value) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        return ZstdBinding.setCCtxParameter(context, parameter, value);
    }

    static long refCDict(long cctx, long cdict) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        MemorySegment dict = MemorySegment.ofAddress(cdict);
        return ZstdBinding.refCDict(context, dict);
    }

    static void registerSequenceProducer(long cctx, long state, long function) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        MemorySegment statePointer = MemorySegment.ofAddress(state);
        MemorySegment functionPointer = MemorySegment.ofAddress(function);
        ZstdBinding.registerSequenceProducer(context, statePointer, functionPointer);
    }

    static long setPledgedSrcSize(long cctx, long size) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        return ZstdBinding.setPledgedSrcSize(context, size);
    }

    static @NotNull ZstdFrameProgression getFrameProgression(long cctx) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        try (Arena arena = Arena.ofConfined()) {
            return ZstdBinding.readFrameProgression(context, arena);
        }
    }

    static long compressDirect(long cctx, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        MemorySegment dstPart = ZstdBinding.getPart(dst, dstOffset, dstSize);
        MemorySegment srcPart = ZstdBinding.getPart(src, srcOffset, srcSize);
        return ZstdBinding.compressCCtx(context, dstPart, srcPart);
    }

    static long compressDirectStream(long cctx, @NotNull ByteBuffer dst, @NotNull ByteBuffer src, int endOp) {
        MemorySegment context = MemorySegment.ofAddress(cctx);
        MemorySegment dstPart = MemorySegment.ofBuffer(dst);
        MemorySegment srcPart = MemorySegment.ofBuffer(src);
        return ZstdBinding.compressStream(context, dstPart, srcPart, endOp);
    }

    static long createCDictDirect(@NotNull ByteBuffer dict, int offset, int size, boolean byReference, int level, int contentType) {
        MemorySegment part = ZstdBinding.getPart(dict, offset, size);
        return ZstdBinding.createCDict(part, byReference, contentType, level).address();
    }

    static void freeCDict(long cdict) {
        ZstdBinding.freeCDict(MemorySegment.ofAddress(cdict));
    }
}
