package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;

/**
 * Reads data in the zstd seekable format from any position, with Meta's seekable decompressor.
 * It is both a stream and a read-only channel, with one position. Positions and sizes are of the
 * decompressed data, unless said otherwise.
 * <p>
 * A read after a seek decompresses from the start of the frame it lands in; reading on from there
 * repeats no work. Closing it closes its source, and is required to free native memory.
 * <p>
 * A file without a seek table, such as one left by a crash, is refused: see
 * {@link ZstdSeekableOutputStream#repair}.
 */
public final class ZstdSeekableInputStream extends InputStream implements SeekableByteChannel {

    static {
        Native.load();
    }

    private static final int BUFFER_SIZE = 128 * 1024;
    /** Header and footer of an empty table. */
    private static final int TABLE_MIN_SIZE = 17;

    private final @NotNull SeekableByteChannel source;
    private final long sourceSize;
    private final byte @NotNull [] sourceBuffer = new byte[BUFFER_SIZE];
    private final @NotNull ByteBuffer sourceView = ByteBuffer.wrap(sourceBuffer);

    /** Decompressed data, up to its limit, from bufferStart on. */
    private final @NotNull ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_SIZE);
    private long bufferStart;

    private long nativePtr;
    private final int frameCount;
    private final long size;
    private long position;

    /**
     * Reads the seek table. If that fails, the source stays open.
     *
     * @param source the compressed data: a file, or any other blocking channel. It is read from its
     *               position 0, wherever it is now, and must not be used elsewhere until this is closed.
     */
    public ZstdSeekableInputStream(@NotNull SeekableByteChannel source) throws IOException {
        this.source = source;
        this.sourceSize = source.size();
        buffer.limit(0);
        nativePtr = create();
        if (nativePtr == 0) {
            throw new OutOfMemoryError("Cannot create the seekable decompressor");
        }
        boolean loaded = false;
        try {
            // A source too short to have a table fails in seekSource, as an I/O error.
            long result = sourceSize < TABLE_MIN_SIZE ? Zstd.errPrefixUnknown() : 0;
            if (result == 0) {
                result = loadTable(nativePtr, sourceBuffer);
                if (Zstd.isError(result)) {
                    result = Zstd.getErrorCode(result);
                }
            }
            if (result == Zstd.errPrefixUnknown()) {
                throw new ZstdIOException(result, "No zstd seek table at the end of the data: "
                    + "it is incomplete, or not in the seekable format");
            } else if (result != 0) {
                throw new ZstdIOException(result, "Invalid zstd seek table");
            }
            frameCount = frameCount(nativePtr);
            size = frameCount == 0 ? 0
                : frameStart(nativePtr, frameCount - 1) + frameDataSize(nativePtr, frameCount - 1);
            loaded = true;
        } finally {
            if (!loaded) {
                free(nativePtr);
                nativePtr = 0;
            }
        }
    }

    /** Size of all the data. */
    @Override
    public long size() {
        return size;
    }

    /** Position of the next read. */
    @Override
    public synchronized long position() throws IOException {
        ensureOpen();
        return position;
    }

    /** Moves the next read. Decompresses nothing yet. A position after the end is allowed: reads there return -1. */
    public synchronized void seek(long position) throws IOException {
        ensureOpen();
        if (position < 0) {
            throw new IllegalArgumentException("Negative position: " + position);
        }
        this.position = position;
    }

    /** Same as {@link #seek}. */
    @Override
    public @NotNull ZstdSeekableInputStream position(long position) throws IOException {
        seek(position);
        return this;
    }

    public int getFrameCount() {
        return frameCount;
    }

    /** Position where the data of a frame starts; frames are counted from 0. */
    public synchronized long getFrameStart(int frame) throws IOException {
        checkFrame(frame);
        return frameStart(nativePtr, frame);
    }

    /** Size of the data of a frame; frames are counted from 0. */
    public synchronized long getFrameSize(int frame) throws IOException {
        checkFrame(frame);
        return frameDataSize(nativePtr, frame);
    }

    /** The frame that has the byte at the given position. */
    public synchronized int getFrameAt(long position) throws IOException {
        ensureOpen();
        if (position < 0 || position >= size) {
            throw new IllegalArgumentException("No data at position " + position + ", the size is " + size);
        }
        return frameAt(nativePtr, position);
    }

    private void checkFrame(int frame) throws IOException {
        ensureOpen();
        if (frame < 0 || frame >= frameCount) {
            throw new IndexOutOfBoundsException("Frame " + frame + " of " + frameCount);
        }
    }

    @Override
    public synchronized int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public synchronized int read(byte @NotNull [] dst, int offset, int length) throws IOException {
        return read(ByteBuffer.wrap(dst, offset, length));
    }

    @Override
    public synchronized int read(@NotNull ByteBuffer dst) throws IOException {
        ensureOpen();
        if (!dst.hasRemaining()) {
            return 0;
        }
        if (position >= size) {
            return -1;
        }
        if (position < bufferStart || position >= bufferStart + buffer.limit()) {
            fillBuffer();
        }
        buffer.position((int) (position - bufferStart));
        int limit = buffer.limit();
        int count = Math.min(dst.remaining(), buffer.remaining());
        buffer.limit(buffer.position() + count);
        dst.put(buffer);
        buffer.limit(limit);
        position += count;
        return count;
    }

    private void fillBuffer() throws IOException {
        int wanted = (int) Math.min(BUFFER_SIZE, size - position);
        buffer.clear();
        buffer.limit(0); // stays empty if this fails
        long result = decompress(nativePtr, sourceBuffer, buffer, wanted, position);
        if (Zstd.isError(result)) {
            throw new ZstdIOException(result);
        }
        bufferStart = position;
        buffer.limit((int) result);
    }

    @Override
    public synchronized long skip(long count) throws IOException {
        ensureOpen();
        long skipped = Math.max(0, Math.min(count, size - position));
        position += skipped;
        return skipped;
    }

    /** The data already decompressed after the current position. */
    @Override
    public synchronized int available() throws IOException {
        ensureOpen();
        long end = bufferStart + buffer.limit();
        return position < bufferStart || position > end ? 0 : (int) (end - position);
    }

    /** Always fails: this is a read-only channel. */
    @Override
    public int write(@NotNull ByteBuffer src) {
        throw new NonWritableChannelException();
    }

    /** Always fails: this is a read-only channel. */
    @Override
    public @NotNull ZstdSeekableInputStream truncate(long size) {
        throw new NonWritableChannelException();
    }

    @Override
    public synchronized boolean isOpen() {
        return nativePtr != 0;
    }

    @Override
    public synchronized void close() throws IOException {
        if (nativePtr != 0) {
            free(nativePtr);
            nativePtr = 0;
            source.close();
        }
    }

    private void ensureOpen() throws IOException {
        if (nativePtr == 0) {
            throw new ClosedChannelException();
        }
    }

    /** Called from native code: puts the next bytes of the source in sourceBuffer. */
    private void readSource(int count) throws IOException {
        sourceView.clear();
        sourceView.limit(count);
        while (sourceView.hasRemaining()) {
            if (source.read(sourceView) <= 0) {
                throw new EOFException("The compressed data ends too early");
            }
        }
    }

    /** Called from native code. */
    private boolean seekSource(long offset, boolean fromEnd) throws IOException {
        long target = fromEnd ? sourceSize + offset : offset;
        if (target < 0 || target > sourceSize) {
            return false;
        }
        source.position(target);
        return true;
    }

    private static native long create();
    private static native void free(long ptr);
    private native long loadTable(long ptr, byte @NotNull [] sourceBuffer);
    private native long decompress(long ptr, byte @NotNull [] sourceBuffer, @NotNull ByteBuffer dst, int size, long offset);
    private static native int frameCount(long ptr);
    private static native long frameStart(long ptr, int frame);
    private static native long frameDataSize(long ptr, int frame);
    private static native int frameAt(long ptr, long offset);
}
