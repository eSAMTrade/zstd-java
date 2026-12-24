package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/** What the streams between buffers that have no finalizer share. If they are not closed, they leak native memory. */
public abstract class BaseZstdBufferDecompressingStreamNoFinalizer implements Closeable {

    /** libzstd gives up after as many calls without progress, but not before it has read a whole frame header. */
    private static final int MAX_READS_WITHOUT_PROGRESS = 16;

    protected @Nullable ByteBuffer source;
    protected boolean closed;
    private final @NotNull ZstdDecompressCtx ctx;
    /** Whether the source and the target have to be direct buffers. If not, neither can be one. */
    private final boolean direct;
    private boolean finishedFrame;
    private boolean streamEnd;
    private boolean inFrame;
    private int readsWithoutProgress;
    /** What every read has to give from then on. */
    private @Nullable ZstdIOException error;

    BaseZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source, boolean direct) {
        this(requireKind(source, "Source", direct), new ZstdDecompressCtx(), direct);
    }

    BaseZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source, @NotNull ZstdDecompressOptions options, boolean direct) throws IOException {
        this(requireKind(source, "Source", direct), ZstdIOException.convertFailure(() -> new ZstdDecompressCtx(options)), direct);
    }

    private BaseZstdBufferDecompressingStreamNoFinalizer(@NotNull ByteBuffer source, @NotNull ZstdDecompressCtx ctx, boolean direct) {
        this.source = source;
        this.ctx = ctx;
        this.direct = direct;
    }

    private static @NotNull ByteBuffer requireKind(@NotNull ByteBuffer buffer, @NotNull String name, boolean direct) {
        if (buffer.isDirect() != direct) {
            throw new IllegalArgumentException(name + " buffer should be a " + (direct ? "direct" : "non-direct") + " buffer");
        }
        return buffer;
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

    /** Whether {@link #read} can give more: false after the last frame of the {@link #source} has ended, and after this is closed. */
    public synchronized boolean hasRemaining() {
        return source != null && !streamEnd && (source.hasRemaining() || !finishedFrame);
    }

    /**
     * Decompresses from the source into what remains in the target, and moves the positions of both. One call decompresses at most one frame, and can also give less than what the
     * target has room for, so call it while {@link #hasRemaining()} is true. If the source is empty after that, {@link #refill} is called for the next one.
     *
     * @return the number of bytes put into the target
     * @throws ZstdIOException if the data is not valid
     * @throws IllegalArgumentException if the source or the target is not of the kind of buffer that this stream takes, or if the target is read-only
     * @throws IOException if the stream is closed
     */
    public synchronized int read(@NotNull ByteBuffer target) throws IOException {
        requireUsable(target);
        if (streamEnd) {
            return 0;
        }
        if (error != null) {
            throw error;
        }
        long result = decompress(target);
        if (!source.hasRemaining()) {
            refillSource();
        }
        if (!closed) { // by refill
            updateState(result, target);
        }
        return StreamResult.getProduced(result);
    }

    private void requireUsable(@NotNull ByteBuffer target) throws IOException {
        requireKind(target, "Target", direct);
        if (closed) {
            throw new IOException("Stream closed");
        }
        if (target.isReadOnly()) {
            throw new IllegalArgumentException("Target buffer should be writable");
        }
        if (!direct && !source.hasArray()) {
            throw new IllegalArgumentException("provided source ByteBuffer lacks array");
        }
    }

    /** One call of zstd, which also moves the positions of the buffers. */
    private long decompress(@NotNull ByteBuffer target) throws ZstdIOException {
        long result = ctx.decompressStream(target, source);
        if (StreamResult.isError(result)) {
            ZstdIOException e = new ZstdIOException(StreamResult.getError(result));
            long code = e.getErrorCode();
            if (code != ZstdConstants.ERROR_NO_FORWARD_PROGRESS_DEST_FULL && code != ZstdConstants.ERROR_NO_FORWARD_PROGRESS_INPUT_EMPTY) {
                error = e;
            }
            throw e;
        }
        StreamResult.movePositions(result, target, source);
        return result;
    }

    private void refillSource() {
        ByteBuffer next = refill(source);
        if (!closed) {
            Objects.requireNonNull(next, "refill returned null");
            source = next;
            requireKind(next, "Source", direct);
        }
    }

    private void updateState(long result, @NotNull ByteBuffer target) throws ZstdIOException {
        finishedFrame = StreamResult.isComplete(result);
        boolean hasConsumed = StreamResult.getConsumed(result) > 0;
        inFrame = !finishedFrame && (inFrame || hasConsumed);
        streamEnd = finishedFrame && !source.hasRemaining();
        boolean hasProgress = hasConsumed || StreamResult.getProduced(result) > 0 || source.hasRemaining() || !target.hasRemaining();
        checkProgress(hasProgress);
    }

    private void checkProgress(boolean hasProgress) throws ZstdIOException {
        if (hasProgress) {
            readsWithoutProgress = 0;
        } else if (++readsWithoutProgress == MAX_READS_WITHOUT_PROGRESS) {
            if (inFrame) {
                throw new ZstdIOException(ZstdConstants.ERROR_CORRUPTION_DETECTED, "Truncated source");
            }
            streamEnd = true;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        source = null; // help GC with realizing the buffer can be released
        ctx.close();
    }
}
