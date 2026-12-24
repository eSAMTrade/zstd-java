package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Decompresses between direct buffers. If it is not closed, its finalizer does that. */
public class ZstdDirectBufferDecompressingStream extends FinalizableBufferDecompressingStream {

    public ZstdDirectBufferDecompressingStream(@NotNull ByteBuffer source) {
        super(source, true);
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdDirectBufferDecompressingStream(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options) throws IOException {
        super(source, options, true);
    }

    public static int recommendedTargetBufferSize() {
        return ZstdDirectBufferDecompressingStreamNoFinalizer.recommendedTargetBufferSize();
    }
}
