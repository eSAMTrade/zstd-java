package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.Flushable;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Compresses from direct buffers into direct buffers. It has no finalizer: if it is not closed, it leaks native memory. {@link ZstdDirectBufferCompressingStream} has one. */
public class ZstdDirectBufferCompressingStreamNoFinalizer implements Closeable, Flushable {

    private static final @NotNull ByteBuffer NO_INPUT = ByteBuffer.allocateDirect(0);

    private @Nullable ByteBuffer target;
    private final @NotNull ZstdCompressCtx ctx;
    private boolean closed;
    /** Without any call of {@link #compress} nothing is written, not even an empty frame. */
    private boolean started;

    public ZstdDirectBufferCompressingStreamNoFinalizer(@NotNull ByteBuffer target, int level) throws IOException {
        this(target, ZstdCompressOptions.builder().level(level).build());
    }

    /**
     * @throws ZstdIOException if zstd does not accept one of the settings
     * @throws IllegalStateException if the prepared dictionary is closed
     */
    public ZstdDirectBufferCompressingStreamNoFinalizer(@NotNull ByteBuffer target, @NotNull ZstdCompressOptions options) throws IOException {
        this.target = requireUsable(target);
        this.ctx = ZstdIOException.convertFailure(() -> new ZstdCompressCtx(options));
    }

    private static @NotNull ByteBuffer requireUsable(@NotNull ByteBuffer target) {
        if (!target.isDirect()) {
            throw new IllegalArgumentException("Target buffer should be a direct buffer");
        }
        if (target.isReadOnly()) {
            throw new IllegalArgumentException("Target buffer should be writable");
        }
        return target;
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
        return ZstdConstants.CSTREAM_OUT_SIZE;
    }

    public synchronized void compress(@NotNull ByteBuffer source) throws IOException {
        if (!source.isDirect()) {
            throw new IllegalArgumentException("Source buffer should be a direct buffer");
        }
        ensureOpen();
        started = true;
        while (source.hasRemaining()) {
            if (!target.hasRemaining()) {
                flushTargetForMore();
            }
            compress(source, EndDirective.CONTINUE);
        }
    }

    private void ensureOpen() throws IOException {
        ctx.ensureNotBusy();
        if (closed) {
            throw new IOException("Stream closed");
        }
    }

    /** Returns {@link StreamResult#isComplete}. */
    private boolean compress(@NotNull ByteBuffer source, @NotNull EndDirective endOp) throws IOException {
        long result = StreamResult.check(ctx.compressDirectStream(target, source, endOp));
        StreamResult.movePositions(result, target, source);
        return StreamResult.isComplete(result);
    }

    private void drain(@NotNull EndDirective endOp) throws IOException {
        while (!compress(NO_INPUT, endOp)) {
            flushTargetForMore();
        }
        flushTarget();
    }

    /** Hands the target over to flushBuffer, which can also close this stream, and takes the next one. */
    private void flushTarget() throws IOException {
        ByteBuffer next = flushBuffer(target);
        if (!closed) {
            target = requireUsable(next);
        }
    }

    private void flushTargetForMore() throws IOException {
        flushTarget();
        if (closed) {
            throw new IOException("Stream closed");
        }
        if (!target.hasRemaining()) {
            throw new IOException("The target buffer has no more space, even after flushing, and there are still bytes to compress");
        }
    }

    /** Puts everything received so far into the target, and calls {@link #flushBuffer}. */
    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        if (started) {
            drain(EndDirective.FLUSH);
        }
    }

    /** Also ends the frame, unless {@link #compress} was never called. */
    @Override
    public synchronized void close() throws IOException {
        ctx.ensureNotBusy();
        if (closed) {
            return;
        }
        try {
            if (started) {
                drain(EndDirective.END);
            }
        } finally {
            closed = true;
            target = null; // help GC with realizing the buffer can be released
            ctx.close();
        }
    }
}
