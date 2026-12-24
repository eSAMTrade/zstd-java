package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/** The variant of this class for Java 22+: the base one, in {@code src/main/java}, documents the methods. */
final class ZstdNative {

    private ZstdNative() {
    }

    static long compressUnsafe(long dst, long dstSize, long src, long srcSize, int level, boolean checksum) {
        MemorySegment dstPointer = MemorySegment.ofAddress(dst);
        MemorySegment srcPointer = MemorySegment.ofAddress(src);
        return ZstdBinding.compress(dstPointer, dstSize, srcPointer, srcSize, level, checksum);
    }

    static long decompressUnsafe(long dst, long dstSize, long src, long srcSize) {
        MemorySegment dstPointer = MemorySegment.ofAddress(dst);
        MemorySegment srcPointer = MemorySegment.ofAddress(src);
        return ZstdBinding.decompress(dstPointer, dstSize, srcPointer, srcSize);
    }

    static long compressBound(long size) {
        return ZstdBinding.compressBound(size);
    }

    static boolean isError(long code) {
        return ZstdBinding.isErrorCode(code);
    }

    static @NotNull String getErrorName(long code) {
        return ZstdBinding.getErrorName(code);
    }

    static long getErrorCode(long code) {
        return ZstdBinding.getErrorCode(code);
    }

    static long findFrameCompressedSize(byte @NotNull [] src, int offset, int size) {
        return size <= ZstdBinding.MAX_CRITICAL_DECOMPRESS
            ? ZstdBinding.findFrameCompressedSizeCritical(ZstdBinding.getPart(src, offset, size)) : JniArrays.findFrameCompressedSize(src, offset, size);
    }

    static long findFrameCompressedSizeDirect(@NotNull ByteBuffer src, int offset, int size) {
        return ZstdBinding.findFrameCompressedSize(ZstdBinding.getPart(src, offset, size));
    }

    static long getFrameContentSize(byte @NotNull [] src, int offset, int size, boolean magicless) {
        MemorySegment part = ZstdBinding.getPart(src, offset, size);
        return ZstdBinding.getFrameContentSize(part, magicless);
    }

    static long getFrameContentSizeDirect(@NotNull ByteBuffer src, int offset, int size, boolean magicless) {
        MemorySegment part = ZstdBinding.getPart(src, offset, size);
        return ZstdBinding.getFrameContentSize(part, magicless);
    }

    static long getDictIdFromFrame(byte @NotNull [] src, int size) {
        return ZstdBinding.getDictIDFromFrame(ZstdBinding.getPart(src, 0, size));
    }

    static long getDictIdFromFrameDirect(@NotNull ByteBuffer src, int size) {
        return ZstdBinding.getDictIDFromFrame(ZstdBinding.getPart(src, 0, size));
    }

    static long getDictIdFromDict(byte @NotNull [] dict, int offset, int size) {
        return ZstdBinding.getDictIDFromDict(ZstdBinding.getPart(dict, offset, size));
    }

    static long getDictIdFromDictDirect(@NotNull ByteBuffer dict, int offset, int size) {
        return ZstdBinding.getDictIDFromDict(ZstdBinding.getPart(dict, offset, size));
    }

    static long trainFromBufferDirect(@NotNull ByteBuffer samples, int @NotNull [] sampleSizes, @NotNull ByteBuffer dict, boolean legacy, int level) {
        MemorySegment dictPart = ZstdBinding.getWhole(dict);
        MemorySegment samplesPart = ZstdBinding.getWhole(samples);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sizes = ZstdBinding.allocateSampleSizes(arena, sampleSizes.length);
            for (int i = 0; i < sampleSizes.length; i++) {
                ZstdBinding.setSampleSize(sizes, i, sampleSizes[i]);
            }
            return ZstdBinding.trainDictionary(dictPart, samplesPart, sizes, sampleSizes.length, legacy, level);
        }
    }
}
