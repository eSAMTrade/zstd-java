package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * What the streams between buffers that have a finalizer share.
 * <p>
 * The methods lock this object for the whole call, and not only the inner stream: {@link #refill} runs inside them, and in a subclass it can need the lock of this object. Another
 * thread can have that lock already, in a synchronized method of the subclass that calls read, and then wait for the inner one forever.
 */
abstract class FinalizableBufferDecompressingStream implements Closeable {

    /** Null only in the finalizer, after the constructor failed. */
    private final @Nullable Inner inner;

    FinalizableBufferDecompressingStream(@NotNull ByteBuffer source, boolean direct) {
        inner = new Inner(source, direct);
    }

    FinalizableBufferDecompressingStream(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options, boolean direct) throws IOException {
        inner = new Inner(source, options, direct);
    }

    /**
     * Override this method in case the byte buffer passed to the constructor might not contain the full compressed stream.
     *
     * @param toRefill the current source, which is empty
     * @return either the same buffer, refilled and flipped if there was new content, or another one
     */
    protected @NotNull ByteBuffer refill(@NotNull ByteBuffer toRefill) {
        return toRefill;
    }

    /** See {@link BaseZstdBufferDecompressingStreamNoFinalizer#hasRemaining}. */
    public synchronized boolean hasRemaining() {
        return inner.hasRemaining();
    }

    /** See {@link BaseZstdBufferDecompressingStreamNoFinalizer#read}. */
    public synchronized int read(@NotNull ByteBuffer target) throws IOException {
        return inner.read(target);
    }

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

    private final class Inner extends BaseZstdBufferDecompressingStreamNoFinalizer {

        Inner(@NotNull ByteBuffer source, boolean direct) {
            super(source, direct);
        }

        Inner(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options, boolean direct) throws IOException {
            super(source, options, direct);
        }

        @Override
        protected @NotNull ByteBuffer refill(@NotNull ByteBuffer toRefill) {
            return FinalizableBufferDecompressingStream.this.refill(toRefill);
        }
    }
}
