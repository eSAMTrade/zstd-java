package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Decompresses between buffers with an array. If it is not closed, its finalizer does that. */
public class ZstdBufferDecompressingStream extends FinalizableBufferDecompressingStream {

    public ZstdBufferDecompressingStream(@NotNull ByteBuffer source) {
        super(source, false);
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdBufferDecompressingStream(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options) throws IOException {
        super(source, options, false);
    }

    public static int recommendedTargetBufferSize() {
        return ZstdBufferDecompressingStreamNoFinalizer.recommendedTargetBufferSize();
    }
}
