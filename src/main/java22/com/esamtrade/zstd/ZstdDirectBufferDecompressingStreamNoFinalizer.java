package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

public class ZstdDirectBufferDecompressingStreamNoFinalizer extends BaseZstdBufferDecompressingStreamNoFinalizer {
    static {
        Native.load();
    }

    private final @NotNull ZstdBinding.SizeTRef dstPos = ZstdBinding.SizeTRef.offHeap();
    private final @NotNull ZstdBinding.SizeTRef srcPos = ZstdBinding.SizeTRef.offHeap();

    public ZstdDirectBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source) {
        super(source);
        if (!source.isDirect()) {
            throw new IllegalArgumentException("Source buffer should be a direct buffer");
        }
        stream = Objects.requireCreated(createDStream(), "ZSTD_createDStream");
        initDStream(stream);
    }

    @Override
    public int read(@NotNull ByteBuffer target) throws IOException {
        if (!target.isDirect()) {
            throw new IllegalArgumentException("Target buffer should be a direct buffer");
        }
        return readInternal(target, true);
    }

    @Override
    long createDStream() {
        return createDStreamNative();
    }

    @Override
    long freeDStream(long stream) {
        return freeDStreamNative(stream);
    }

    @Override
    long initDStream(long stream) {
        return initDStreamNative(stream);
    }

    @Override
    long decompressStream(long stream, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        return decompressStreamNative(stream, dst, dstOffset, dstSize, src, srcOffset, srcSize);
    }

    public static int recommendedTargetBufferSize() {
        return (int) recommendedDOutSizeNative();
    }

    private static long createDStreamNative() {
        return ZstdBinding.createDStream().address();
    }

    private static long freeDStreamNative(long stream) {
        return ZstdBinding.freeDCtx(MemorySegment.ofAddress(stream));
    }

    private long initDStreamNative(long stream) {
        return ZstdBinding.initDStream(MemorySegment.ofAddress(stream));
    }

    private long decompressStreamNative(long stream, @NotNull ByteBuffer dst, int dstOffset, int dstSize, @NotNull ByteBuffer src, int srcOffset, int srcSize) {
        dstPos.set(dstOffset);
        srcPos.set(srcOffset);
        long result = ZstdBinding.decompressStream(MemorySegment.ofAddress(stream), ZstdBinding.whole(dst), dstOffset + dstSize, dstPos,
                ZstdBinding.whole(src), srcOffset + srcSize, srcPos);
        produced = (int) dstPos.get() - dstOffset;
        consumed = (int) srcPos.get() - srcOffset;
        return result;
    }

    private static long recommendedDOutSizeNative() {
        return ZstdBinding.dStreamOutSize();
    }
}
