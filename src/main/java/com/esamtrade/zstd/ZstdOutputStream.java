package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** OutputStream filter that compresses the data. If it is not closed, its finalizer does that. */
public class ZstdOutputStream extends FilterOutputStream {

    private final @NotNull ZstdOutputStreamNoFinalizer inner;

    /** Without an inner stream there is no object yet, so also nothing to finalize if creating it fails. */
    private ZstdOutputStream(@NotNull ZstdOutputStreamNoFinalizer inner, @NotNull OutputStream outStream) {
        super(outStream);
        this.inner = inner;
    }

    public ZstdOutputStream(@NotNull OutputStream outStream) throws IOException {
        this(new ZstdOutputStreamNoFinalizer(outStream), outStream);
    }

    public ZstdOutputStream(@NotNull OutputStream outStream, int level) throws IOException {
        this(new ZstdOutputStreamNoFinalizer(outStream, level), outStream);
    }

    public ZstdOutputStream(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool) throws IOException {
        this(new ZstdOutputStreamNoFinalizer(outStream, bufferPool), outStream);
    }

    public ZstdOutputStream(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool, int level) throws IOException {
        this(new ZstdOutputStreamNoFinalizer(outStream, bufferPool, level), outStream);
    }

    /** @deprecated Use {@link #ZstdOutputStream(OutputStream, ZstdCompressOptions, boolean)} */
    @Deprecated
    public ZstdOutputStream(@NotNull OutputStream outStream, int level, boolean closeFrameOnFlush) throws IOException {
        this(outStream, level, closeFrameOnFlush, true);
    }

    /** @deprecated Use {@link #ZstdOutputStream(OutputStream, ZstdCompressOptions, boolean)} */
    @Deprecated
    public ZstdOutputStream(@NotNull OutputStream outStream, int level, boolean closeFrameOnFlush, boolean useChecksums) throws IOException {
        this(outStream, ZstdCompressOptions.builder().level(level).checksum(useChecksums).build(), closeFrameOnFlush);
    }

    /** The frame goes on after a flush, and buffers are not recycled. */
    public ZstdOutputStream(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options) throws IOException {
        this(outStream, options, false);
    }

    /** Buffers are not recycled. See the constructor with all the arguments. */
    public ZstdOutputStream(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options, boolean closeFrameOnFlush) throws IOException {
        this(outStream, options, closeFrameOnFlush, NoPool.INSTANCE);
    }

    /**
     * @param outStream the stream to wrap
     * @param options the settings of the compression
     * @param closeFrameOnFlush whether {@link #flush} ends the frame. What was written until then can be read in full even if the process crashes before it closes the stream, but
     *                          it compresses less.
     * @param bufferPool where the stream takes its buffer from, and returns it when it is closed
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if the prepared dictionary is closed
     */
    public ZstdOutputStream(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options, boolean closeFrameOnFlush, @NotNull BufferPool bufferPool) throws IOException {
        this(new ZstdOutputStreamNoFinalizer(outStream, options, closeFrameOnFlush, bufferPool), outStream);
    }

    @Override
    protected void finalize() throws Throwable {
        close();
    }

    public static long recommendedCOutSize() {
        return ZstdOutputStreamNoFinalizer.recommendedCOutSize();
    }

    @Override
    public void write(byte @NotNull [] src, int offset, int len) throws IOException {
        inner.write(src, offset, len);
    }

    @Override
    public void write(int i) throws IOException {
        inner.write(i);
    }

    /** See {@link ZstdOutputStreamNoFinalizer#flush}. */
    @Override
    public void flush() throws IOException {
        inner.flush();
    }

    @Override
    public void close() throws IOException {
        inner.close();
    }
}
