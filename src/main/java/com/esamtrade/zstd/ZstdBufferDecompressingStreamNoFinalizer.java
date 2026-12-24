package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Decompresses between buffers with an array. It has no finalizer: if it is not closed, it leaks native memory. {@link ZstdBufferDecompressingStream} has one. */
public class ZstdBufferDecompressingStreamNoFinalizer extends BaseZstdBufferDecompressingStreamNoFinalizer {

    public ZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source) {
        super(source, false);
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options) throws IOException {
        super(source, options, false);
    }

    public static int recommendedTargetBufferSize() {
        return ZstdConstants.DSTREAM_OUT_SIZE;
    }
}
