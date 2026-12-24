package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** InputStream filter that decompresses the data. It does not support mark and reset. If it is not closed, its finalizer does that. */
public class ZstdInputStream extends FilterInputStream {

    private final @NotNull ZstdInputStreamNoFinalizer inner;

    /** Without an inner stream there is no object yet, so also nothing to finalize if creating it fails. */
    private ZstdInputStream(@NotNull ZstdInputStreamNoFinalizer inner, @NotNull InputStream inStream) {
        super(inStream);
        this.inner = inner;
    }

    public ZstdInputStream(@NotNull InputStream inStream) throws IOException {
        this(new ZstdInputStreamNoFinalizer(inStream), inStream);
    }

    public ZstdInputStream(@NotNull InputStream inStream, @NotNull BufferPool bufferPool) throws IOException {
        this(new ZstdInputStreamNoFinalizer(inStream, bufferPool), inStream);
    }

    /** Data that ends inside a frame is an error, and buffers are not recycled. */
    public ZstdInputStream(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options) throws IOException {
        this(inStream, options, false);
    }

    /** Buffers are not recycled. See the constructor with all the arguments. */
    public ZstdInputStream(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options, boolean continuous) throws IOException {
        this(inStream, options, continuous, NoPool.INSTANCE);
    }

    /**
     * @param inStream the stream to wrap
     * @param options the settings of the decompression
     * @param continuous whether data that ends inside a frame is the end of the stream and not an error, for a file that is still being written
     * @param bufferPool where the stream takes its buffer from, and returns it when it is closed
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if a prepared dictionary is closed
     */
    public ZstdInputStream(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options, boolean continuous, @NotNull BufferPool bufferPool) throws IOException {
        this(new ZstdInputStreamNoFinalizer(inStream, options, continuous, bufferPool), inStream);
    }

    @Override
    protected void finalize() throws Throwable {
        close();
    }

    public static long recommendedDInSize() {
        return ZstdInputStreamNoFinalizer.recommendedDInSize();
    }

    public static long recommendedDOutSize() {
        return ZstdInputStreamNoFinalizer.recommendedDOutSize();
    }

    public boolean getContinuous() {
        return inner.getContinuous();
    }

    @Override
    public int read(byte @NotNull [] dst, int offset, int len) throws IOException {
        return inner.read(dst, offset, len);
    }

    @Override
    public int read() throws IOException {
        return inner.read();
    }

    @Override
    public int available() throws IOException {
        return inner.available();
    }

    @Override
    public long skip(long numBytes) throws IOException {
        return inner.skip(numBytes);
    }

    @Override
    public boolean markSupported() {
        return inner.markSupported();
    }

    /** Does nothing: {@link #reset()} is not supported. */
    @Override
    public void mark(int readLimit) {
        inner.mark(readLimit);
    }

    /** Always fails. */
    @Override
    public void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    /** See {@link ZstdInputStreamNoFinalizer#resetSession}. */
    public @NotNull InputStream resetSession(@NotNull InputStream newInput) throws IOException {
        return inner.resetSession(newInput);
    }

    @Override
    public void close() throws IOException {
        inner.close();
    }
}
