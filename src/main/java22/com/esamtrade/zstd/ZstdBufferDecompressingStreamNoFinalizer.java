package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

public class ZstdBufferDecompressingStreamNoFinalizer extends BaseZstdBufferDecompressingStreamNoFinalizer {
    static {
        Native.load();
    }

    private final @NotNull ZstdBinding.SizeTRef dstPos = ZstdBinding.SizeTRef.onHeap();
    private final @NotNull ZstdBinding.SizeTRef srcPos = ZstdBinding.SizeTRef.onHeap();

    public ZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source) {
        super(source);
        if (source.isDirect()) {
            throw new IllegalArgumentException("Source buffer should be a non-direct buffer");
        }
        stream = Objects.requireCreated(createDStream(), "ZSTD_createDStream");
        initDStream(stream);
    }

    @Override
    public int read(@NotNull ByteBuffer target) throws IOException {
        if (target.isDirect()) {
            throw new IllegalArgumentException("Target buffer should be a non-direct buffer");
        }
        return readInternal(target, false);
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
    long decompressStream(long stream, @NotNull ByteBuffer dst, int dstBufPos, int dstSize, @NotNull ByteBuffer src, int srcBufPos, int srcSize) {
        if (!src.hasArray()) {
            throw new IllegalArgumentException("provided source ByteBuffer lacks array");
        }
        byte[] targetArr = dst.array(); // neither direct nor read-only, so it has one
        byte[] sourceArr = src.array();

        // We are interested in array data corresponding to the pos represented by the ByteBuffer view.
        // A ByteBuffer may share an underlying array with other ByteBuffers. In such scenario, we need to adjust the
        // index of the array by adding an offset using arrayOffset().
        if (ZstdBinding.isShort(dstSize, srcSize)) {
            return decompressShort(stream, targetArr, dstBufPos + dst.arrayOffset(), dstSize, sourceArr, srcBufPos + src.arrayOffset(), srcSize);
        }
        return decompressStreamNative(stream, targetArr, dstBufPos + dst.arrayOffset(), dstSize, sourceArr, srcBufPos + src.arrayOffset(), srcSize);
    }

    public static int recommendedTargetBufferSize() {
        return (int) recommendedDOutSizeNative();
    }

    private long createDStreamNative() {
        return ZstdBinding.createDStream().address();
    }

    private long freeDStreamNative(long stream) {
        return ZstdBinding.freeDCtx(MemorySegment.ofAddress(stream));
    }

    private native long initDStreamNative(long stream);

    private native long decompressStreamNative(long stream, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize);

    private long decompressShort(long stream, byte @NotNull [] dst, int dstOffset, int dstSize, byte @NotNull [] src, int srcOffset, int srcSize) {
        dstPos.set(dstOffset);
        srcPos.set(srcOffset);
        long result = ZstdBinding.decompressStreamCritical(MemorySegment.ofAddress(stream), MemorySegment.ofArray(dst), dstOffset + dstSize, dstPos,
                MemorySegment.ofArray(src), srcOffset + srcSize, srcPos);
        produced = (int) dstPos.get() - dstOffset;
        consumed = (int) srcPos.get() - srcOffset;
        return result;
    }

    private static long recommendedDOutSizeNative() {
        return ZstdBinding.dStreamOutSize();
    }
}
