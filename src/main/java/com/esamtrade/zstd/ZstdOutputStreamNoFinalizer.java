package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** OutputStream filter that compresses the data. It has no finalizer: if it is not closed, it leaks native memory. {@link ZstdOutputStream} has one. */
public class ZstdOutputStreamNoFinalizer extends FilterOutputStream {

    private final @NotNull ZstdCompressCtx ctx;
    private final boolean closeFrameOnFlush;
    /** What zstd has compressed, on its way to the wrapped stream. */
    private final @NotNull PooledArray compressed;
    private boolean isClosed;
    private boolean isFrameOpen;
    private boolean hasFrames;

    public static long recommendedCOutSize() {
        return ZstdConstants.CSTREAM_OUT_SIZE;
    }

    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream) throws IOException {
        this(outStream, NoPool.INSTANCE);
    }

    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, int level) throws IOException {
        this(outStream, NoPool.INSTANCE, level);
    }

    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool) throws IOException {
        this(outStream, ZstdCompressOptions.getDefaults(), false, bufferPool);
    }

    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull BufferPool bufferPool, int level) throws IOException {
        this(outStream, ZstdCompressOptions.builder().level(level).build(), false, bufferPool);
    }

    /** The frame goes on after a flush, and buffers are not recycled. */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options) throws IOException {
        this(outStream, options, false);
    }

    /** Buffers are not recycled. See the constructor with all the arguments. */
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options, boolean closeFrameOnFlush) throws IOException {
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
    public ZstdOutputStreamNoFinalizer(@NotNull OutputStream outStream, @NotNull ZstdCompressOptions options, boolean closeFrameOnFlush, @NotNull BufferPool bufferPool)
            throws IOException {
        super(outStream);
        this.closeFrameOnFlush = closeFrameOnFlush;
        this.compressed = PooledArray.take(bufferPool, ZstdConstants.CSTREAM_OUT_SIZE);
        try {
            this.ctx = ZstdIOException.convertFailure(() -> new ZstdCompressCtx(options));
        } catch (Throwable e) {
            compressed.release();
            throw e;
        }
    }

    @Override
    public synchronized void write(byte @NotNull [] src, int offset, int len) throws IOException {
        Checks.requireRange(offset, len, src.length);
        ensureOpen();
        isFrameOpen = true;
        hasFrames = true;
        int end = offset + len;
        int position = offset;
        while (position < end && !isClosed) { // writing to the wrapped stream can close this one
            position += compress(src, position, end - position);
        }
    }

    /** Returns how much of the source it took. */
    private int compress(byte @NotNull [] src, int offset, int size) throws IOException {
        long result = ctx.compressArrayStream(compressed.array, compressed.offset, compressed.size, src, offset, size, EndDirective.CONTINUE);
        StreamResult.check(result);
        int produced = StreamResult.getProduced(result);
        if (produced > 0) {
            out.write(compressed.array, compressed.offset, produced);
        }
        return StreamResult.getConsumed(result);
    }

    private void ensureOpen() throws IOException {
        ctx.ensureNotBusy();
        if (isClosed) {
            throw new IOException("StreamClosed");
        }
    }

    /** Writes all that zstd still has: with {@link EndDirective#END} up to the end of the frame. */
    private void drain(@NotNull EndDirective endOp) throws IOException {
        long result;
        do {
            result = ctx.compressArrayStream(compressed.array, compressed.offset, compressed.size, null, 0, 0, endOp);
            StreamResult.check(result);
            int produced = StreamResult.getProduced(result);
            out.write(compressed.array, compressed.offset, produced);
        } while (!StreamResult.isComplete(result) && !isClosed);
    }

    @Override
    public void write(int i) throws IOException {
        byte[] oneByte = {(byte) i};
        write(oneByte, 0, 1);
    }

    /** Writes everything received so far, so that it can be read from the output, and flushes the wrapped stream. */
    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        if (isFrameOpen) {
            drain(closeFrameOnFlush ? EndDirective.END : EndDirective.FLUSH);
            isFrameOpen = !closeFrameOnFlush;
        }
        out.flush(); // also when there is nothing to compress: it can have data of its own
    }

    /** Ends the frame and closes the wrapped stream too, also if writing to it fails. */
    @Override
    public synchronized void close() throws IOException {
        ctx.ensureNotBusy();
        if (!isClosed) {
            Closeables.closeBoth(this::finish, out);
        }
    }

    public synchronized void closeWithoutClosingParentStream() throws IOException {
        ctx.ensureNotBusy();
        if (!isClosed) {
            finish();
        }
    }

    private void finish() throws IOException {
        try {
            if (isFrameOpen || !hasFrames) { // without any data the output is still a valid frame
                drain(EndDirective.END);
            }
        } finally {
            if (!isClosed) { // by the wrapped stream
                isClosed = true;
                Closeables.closeBoth(ctx, compressed::release);
            }
        }
    }
}
