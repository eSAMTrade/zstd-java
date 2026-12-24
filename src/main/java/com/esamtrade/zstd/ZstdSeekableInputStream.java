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
 * Reads data in the zstd seekable format from any position, with Meta's seekable decompressor. It is both a stream and a read-only channel, with one position. Positions and sizes
 * are of the decompressed data, unless said otherwise.
 * <p>
 * A read after a seek decompresses from the start of the frame it lands in; reading on from there repeats no work. Closing it closes its source, and is required to free native
 * memory.
 * <p>
 * Damaged data is an {@link IOException}. zstd's checks, and the checksums of the seek table if it has them, are of whole frames: a frame is verified when it is read to its end.
 * Reading everything in sequence also verifies the sizes in the seek table; a seek trusts them.
 * <p>
 * A file without a seek table, such as one left by a crash, is refused: see {@link ZstdSeekableOutputStream#repair}.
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
    private long tableStart;
    /** True while zstd runs: it calls the source, which must not free or reuse the state of zstd. */
    private boolean busy;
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
     * @param source the compressed data: a file, or any other blocking channel. It is read from its position 0, wherever it is now, and must not be used elsewhere until this is
     *               closed.
     */
    public ZstdSeekableInputStream(@NotNull SeekableByteChannel source) throws IOException {
        this.source = source;
        this.sourceSize = source.size();
        buffer.limit(0);
        nativePtr = create();
        try {
            loadSeekTable();
            frameCount = readFrameCount(nativePtr);
            size = computeSize(nativePtr, frameCount);
        } catch (Throwable e) {
            free(nativePtr);
            throw e;
        }
    }

    private void loadSeekTable() throws IOException {
        // In a source that is too short to have a table, looking for it would fail in seekSource, as an I/O error.
        long result = sourceSize < TABLE_MIN_SIZE ? -ZstdConstants.ERROR_PREFIX_UNKNOWN : loadTable(nativePtr, sourceBuffer);
        long error = Zstd.getErrorCode(result);
        if (error == ZstdConstants.ERROR_PREFIX_UNKNOWN) {
            throw new ZstdIOException(error, "No zstd seek table at the end of the data: it is incomplete, or not in the seekable format");
        }
        if (error != ZstdConstants.ERROR_NO_ERROR) {
            throw new ZstdIOException(error, "Invalid zstd seek table");
        }
        long compressedSize = readCompressedSize(nativePtr);
        if (compressedSize != tableStart) { // several files put together, or a file written over a longer one: the table is about other data
            String message = "The zstd seek table is for " + compressedSize + " bytes, but has " + tableStart + " bytes before it";
            throw new ZstdIOException(ZstdConstants.ERROR_CORRUPTION_DETECTED, message);
        }
    }

    private static long computeSize(long ptr, int frameCount) {
        if (frameCount == 0) {
            return 0;
        }
        int lastFrame = frameCount - 1;
        return readFrameStart(ptr, lastFrame) + readFrameDataSize(ptr, lastFrame);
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

    /** The same as {@link #seek}. */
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
        return readFrameStart(nativePtr, frame);
    }

    /** Size of the data of a frame; frames are counted from 0. */
    public synchronized long getFrameSize(int frame) throws IOException {
        checkFrame(frame);
        return readFrameDataSize(nativePtr, frame);
    }

    /** The frame that has the byte at the given position. */
    public synchronized int getFrameAt(long position) throws IOException {
        ensureOpen();
        if (position < 0 || position >= size) {
            throw new IllegalArgumentException("No data at position " + position + ", the size is " + size);
        }
        return findFrameAt(nativePtr, position);
    }

    private void checkFrame(int frame) throws IOException {
        ensureOpen();
        if (frame < 0 || frame >= frameCount) {
            throw new IndexOutOfBoundsException("Frame " + frame + " of " + frameCount);
        }
    }

    @Override
    public int read() throws IOException {
        byte[] oneByte = new byte[1];
        return read(oneByte, 0, 1) < 0 ? -1 : oneByte[0] & 0xFF;
    }

    @Override
    public int read(byte @NotNull [] dst, int offset, int length) throws IOException {
        return read(ByteBuffer.wrap(dst, offset, length));
    }

    @Override
    public synchronized int read(@NotNull ByteBuffer dst) throws IOException {
        ensureOpen();
        if (!dst.hasRemaining()) {
            return 0;
        }
        if (position >= size) {
            if (position == size) {
                decompress(); // no data, but frames without data at the end are checked
            }
            return -1;
        }
        if (position < bufferStart || position >= bufferStart + buffer.limit()) {
            fillBuffer();
        }
        buffer.position((int) (position - bufferStart));
        int count = moveTo(dst);
        position += count;
        return count;
    }

    /** Copies from the position of the buffer as much as the destination has room for. */
    private int moveTo(@NotNull ByteBuffer dst) {
        int end = buffer.limit();
        int available = buffer.remaining();
        int room = dst.remaining();
        int count = Math.min(room, available);
        buffer.limit(buffer.position() + count);
        dst.put(buffer);
        buffer.limit(end);
        return count;
    }

    private void fillBuffer() throws IOException {
        buffer.clear();
        buffer.limit(0); // stays empty if this fails
        int count = decompress();
        bufferStart = position;
        buffer.limit(count);
    }

    /** Puts the data at the position in the buffer, up to the end of its frame at most. */
    private int decompress() throws IOException {
        busy = true;
        try {
            long result = decompress(nativePtr, sourceBuffer, buffer, BUFFER_SIZE, position);
            return (int) ZstdIOException.check(result);
        } finally {
            busy = false;
        }
    }

    @Override
    public synchronized long skip(long count) throws IOException {
        ensureOpen();
        long left = Math.max(size - position, 0); // the position can be after the end
        long wanted = Math.max(count, 0);
        long skipped = Math.min(wanted, left);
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
            ensureOpen();
            free(nativePtr);
            nativePtr = 0;
            source.close();
        }
    }

    private void ensureOpen() throws IOException {
        if (nativePtr == 0) {
            throw new ClosedChannelException();
        }
        if (busy) {
            throw new IllegalStateException("Used by its own source, while reading from it");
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
        long target = offset;
        if (fromEnd) {
            target += sourceSize;
            if (target < 0) {
                return false;
            }
            tableStart = target; // the last one is
        }
        source.position(target);
        return true;
    }

    private static native long create();
    private static native void free(long ptr);
    private native long loadTable(long ptr, byte @NotNull [] sourceBuffer);
    private native long decompress(long ptr, byte @NotNull [] sourceBuffer, @NotNull ByteBuffer dst, int size, long offset);
    private static native long readCompressedSize(long ptr);
    private static native int readFrameCount(long ptr);
    private static native long readFrameStart(long ptr, int frame);
    private static native long readFrameDataSize(long ptr, int frame);
    private static native int findFrameAt(long ptr, long offset);
}
