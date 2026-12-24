package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.Flushable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Compresses from direct buffers into direct buffers. If it is not closed, its finalizer does that.
 * <p>
 * The methods lock this object for the whole call, and not only the inner stream: {@link #flushBuffer} runs inside them, and in a subclass it can need the lock of this object.
 * Another thread can have that lock already, in a synchronized method of the subclass that calls compress, and then wait for the inner one forever.
 */
public class ZstdDirectBufferCompressingStream implements Closeable, Flushable {

    /** Null only in the finalizer, after the constructor failed. */
    private final @Nullable Inner inner;

    public ZstdDirectBufferCompressingStream(@NotNull ByteBuffer target, int level) throws IOException {
        this(target, ZstdCompressOptions.builder().level(level).build());
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if the prepared dictionary is closed
     */
    public ZstdDirectBufferCompressingStream(@NotNull ByteBuffer target, @NotNull ZstdCompressOptions options) throws IOException {
        inner = new Inner(target, options);
    }

    /**
     * Takes away the compressed data, and returns the buffer for what follows. Override it unless the target has room for everything.
     *
     * @param toFlush the current target. In most cases you want to call {@link ByteBuffer#flip()} first.
     * @return the next target: in most cases the same buffer, after a call to {@link ByteBuffer#clear()}
     */
    protected @NotNull ByteBuffer flushBuffer(@NotNull ByteBuffer toFlush) throws IOException {
        return toFlush;
    }

    public static int recommendedOutputBufferSize() {
        return ZstdDirectBufferCompressingStreamNoFinalizer.recommendedOutputBufferSize();
    }

    public synchronized void compress(@NotNull ByteBuffer source) throws IOException {
        inner.compress(source);
    }

    /** See {@link ZstdDirectBufferCompressingStreamNoFinalizer#flush}. */
    @Override
    public synchronized void flush() throws IOException {
        inner.flush();
    }

    /** See {@link ZstdDirectBufferCompressingStreamNoFinalizer#close}. */
    @Override
    public synchronized void close() throws IOException {
        inner.close();
    }

    @Override
    protected void finalize() throws Throwable {
        if (inner != null) {
            close();
        }
    }

    private final class Inner extends ZstdDirectBufferCompressingStreamNoFinalizer {

        Inner(@NotNull ByteBuffer target, @NotNull ZstdCompressOptions options) throws IOException {
            super(target, options);
        }

        @Override
        protected @NotNull ByteBuffer flushBuffer(@NotNull ByteBuffer toFlush) throws IOException {
            return ZstdDirectBufferCompressingStream.this.flushBuffer(toFlush);
        }
    }
}
