package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * InputStream filter that decompresses the data. It does not support mark and reset.
 * <p>
 * It has no finalizer: if it is not closed, it leaks native memory. {@link ZstdInputStream} has one.
 */
public class ZstdInputStreamNoFinalizer extends FilterInputStream {

    private final @NotNull ZstdDecompressCtx ctx;
    private final boolean isContinuous;
    private final @NotNull BufferPool bufferPool;
    /** The compressed data that was read from the wrapped stream. */
    private final @NotNull PooledArray src;
    private int srcPos;
    private int srcSize;
    /** Whether zstd has given all that it can without more of the wrapped stream. */
    private boolean needRead = true;
    private boolean frameFinished = true;
    private boolean isClosed;
    /** A byte that {@link #available} had to decompress, or -1. */
    private int nextByte = -1;
    /** What every read has to give from now on. */
    private @Nullable ZstdIOException nextError;

    public static long recommendedDInSize() {
        return ZstdConstants.DSTREAM_IN_SIZE;
    }

    public static long recommendedDOutSize() {
        return ZstdConstants.DSTREAM_OUT_SIZE;
    }

    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream) throws IOException {
        this(inStream, NoPool.INSTANCE);
    }

    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream, @NotNull BufferPool bufferPool) throws IOException {
        this(inStream, ZstdDecompressOptions.getDefaults(), false, bufferPool);
    }

    /** Data that ends inside a frame is an error, and buffers are not recycled. */
    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options) throws IOException {
        this(inStream, options, false);
    }

    /** Buffers are not recycled. See the constructor with all the arguments. */
    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options, boolean continuous) throws IOException {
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
    public ZstdInputStreamNoFinalizer(@NotNull InputStream inStream, @NotNull ZstdDecompressOptions options, boolean continuous, @NotNull BufferPool bufferPool)
            throws IOException {
        super(inStream);
        this.isContinuous = continuous;
        this.bufferPool = bufferPool;
        this.src = PooledArray.take(bufferPool, ZstdConstants.DSTREAM_IN_SIZE);
        try {
            this.ctx = ZstdIOException.convertFailure(() -> new ZstdDecompressCtx(options));
        } catch (Throwable e) {
            src.release();
            throw e;
        }
    }

    public boolean getContinuous() {
        return isContinuous;
    }

    private void ensureOpen() throws IOException {
        if (isClosed) {
            throw new IOException("Stream closed");
        }
    }

    @Override
    public synchronized int read(byte @NotNull [] dst, int offset, int len) throws IOException {
        Checks.requireRange(offset, len, dst.length);
        if (len == 0) {
            return 0;
        }
        ensureOpen();
        if (nextError != null) {
            throw nextError;
        }
        return nextByte < 0 ? readFrame(dst, offset, len) : readAfterAvailable(dst, offset, len);
    }

    /** Gives the byte that available() took, and what else the frame has that needs no read of the wrapped stream. No read goes on into the next frame. */
    private int readAfterAvailable(byte @NotNull [] dst, int offset, int len) throws IOException {
        dst[offset] = (byte) nextByte;
        nextByte = -1;
        return len == 1 || needRead || frameFinished ? 1 : 1 + decompress(dst, offset + 1, len - 1);
    }

    /** Waits for the wrapped stream only until there is some data, which is of one frame. Returns -1 at the end. */
    private int readFrame(byte @NotNull [] dst, int offset, int len) throws IOException {
        int read = 0;
        while (read < len) {
            if (needRead) {
                if (read > 0 && in.available() <= 0) {
                    break;
                }
                if (!fillSource()) {
                    return read > 0 ? read : -1;
                }
            }
            int count = decompress(dst, offset + read, len - read);
            read += count;
            if (read > 0 && (frameFinished || count == 0)) { // to go on for nothing would only risk an error, and then what was read is lost
                break;
            }
        }
        return read;
    }

    /** Reads until there is some compressed data. Returns false at the end of the wrapped stream. */
    private boolean fillSource() throws IOException {
        int count = 0;
        while (count == 0) {
            count = in.read(src.array, src.offset, src.size);
        }
        // The count is handed to native code as the source length: a wrapped stream that breaks the InputStream contract must not widen it past the buffer.
        if (count > src.size) {
            throw new IOException("Underlying stream returned " + count + " bytes, more than the " + src.size + " requested");
        }
        srcPos = 0;
        srcSize = Math.max(count, 0);
        if (count < 0 && !frameFinished && !isContinuous) {
            throw new ZstdIOException(ZstdConstants.ERROR_CORRUPTION_DETECTED, "Truncated source");
        }
        ensureOpen(); // reading from the wrapped stream can close this one
        return count > 0;
    }

    /** One call of zstd, with what the source buffer has. After it the frame is finished, the destination is full or {@link #needRead} is true. */
    private int decompress(byte @NotNull [] dst, int offset, int len) throws ZstdIOException {
        long result = ctx.decompressArrayStream(dst, offset, len, src.array, src.offset + srcPos, srcSize - srcPos);
        if (StreamResult.isError(result)) {
            // For good: the positions are those from before the call, but what zstd did since then is lost.
            nextError = new ZstdIOException(StreamResult.getError(result));
            throw nextError;
        }
        int produced = StreamResult.getProduced(result);
        srcPos += StreamResult.getConsumed(result);
        frameFinished = StreamResult.isComplete(result);
        needRead = frameFinished ? srcPos == srcSize : produced < len;
        return produced;
    }

    @Override
    public int read() throws IOException {
        byte[] oneByte = new byte[1];
        return read(oneByte, 0, 1) == 1 ? oneByte[0] & 0xff : -1;
    }

    @Override
    public synchronized int available() throws IOException {
        ensureOpen();
        // There can be data in the decompressor or in the source buffer, or only input that gives none: the only way to know is to try. A wrong 1 would make a caller wait in read
        // for the wrapped stream.
        byte[] oneByte = new byte[1];
        while (!needRead && nextByte < 0 && nextError == null) {
            try {
                if (decompress(oneByte, 0, 1) == 1) {
                    nextByte = oneByte[0] & 0xff;
                }
            } catch (ZstdIOException e) {
                // It is in nextError.
            }
        }
        return nextByte >= 0 || nextError != null ? 1 : in.available();
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    /** Does nothing: {@link #reset()} is not supported. */
    @Override
    public void mark(int readLimit) {
    }

    /** Always fails. It must not reach the wrapped stream, which would silently go back in the compressed data. */
    @Override
    public void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    @Override
    public synchronized long skip(long numBytes) throws IOException {
        ensureOpen();
        if (numBytes <= 0) {
            return 0;
        }
        int size = (int) Math.min(ZstdConstants.DSTREAM_OUT_SIZE, numBytes);
        PooledArray skipped = PooledArray.take(bufferPool, size);
        try {
            long left = numBytes;
            int read = 0;
            while (left > 0 && read >= 0) {
                left -= read;
                int count = (int) Math.min(skipped.size, left);
                read = read(skipped.array, skipped.offset, count);
            }
            return numBytes - left;
        } finally {
            skipped.release();
        }
    }

    /**
     * Reads another compressed stream from now on, without closing the previous one. The settings and the dictionaries stay.
     * <p>
     * This is for pools of streams: it reuses the native memory, of which the largest part is the window.
     *
     * @return the previous wrapped stream
     * @throws IOException if this stream is closed
     */
    public synchronized @NotNull InputStream resetSession(@NotNull InputStream newInput) throws IOException {
        ensureOpen();
        ctx.reset();
        InputStream oldInput = in;
        in = newInput;
        srcPos = 0;
        srcSize = 0;
        needRead = true;
        frameFinished = true;
        nextByte = -1;
        nextError = null;
        return oldInput;
    }

    @Override
    public synchronized void close() throws IOException {
        if (isClosed) {
            return;
        }
        isClosed = true;
        Closeables.closeBoth(this::free, in);
    }

    private void free() throws IOException {
        Closeables.closeBoth(ctx, src::release);
    }
}
