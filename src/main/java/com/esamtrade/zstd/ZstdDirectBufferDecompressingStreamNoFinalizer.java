package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Decompresses between direct buffers. It has no finalizer: if it is not closed, it leaks native memory. {@link ZstdDirectBufferDecompressingStream} has one. */
public class ZstdDirectBufferDecompressingStreamNoFinalizer extends BaseZstdBufferDecompressingStreamNoFinalizer {

    public ZstdDirectBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source) {
        super(source, true);
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdDirectBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options) throws IOException {
        super(source, options, true);
    }

    public static int recommendedTargetBufferSize() {
        return ZstdConstants.DSTREAM_OUT_SIZE;
    }
}
