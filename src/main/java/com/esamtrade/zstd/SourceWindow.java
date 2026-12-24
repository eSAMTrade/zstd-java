package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;

/** Reads a few bytes at any position of a source, and keeps those around them for the next read. */
final class SourceWindow {

    private static final int SIZE = 8 * 1024;

    private final @NotNull SeekableByteChannel source;
    private final long sourceSize;
    private final @NotNull ByteBuffer buffer = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private long start;
    private long work;

    SourceWindow(@NotNull SeekableByteChannel source, long sourceSize) {
        this.source = source;
        this.sourceSize = sourceSize;
        buffer.limit(0);
    }

    long getSourceSize() {
        return sourceSize;
    }

    /** What was done until now, for a limit: the bytes that were read from the source, and one for each move. */
    long getWork() {
        return work;
    }

    /** Makes those bytes the next that are read. Returns false if they are not all inside the source. */
    boolean moveTo(long position, int size) throws IOException {
        if (position > sourceSize - size) {
            return false;
        }
        if (position < start || position + size > start + buffer.limit()) {
            fill(position);
        }
        buffer.position((int) (position - start));
        work++;
        return true;
    }

    private void fill(long position) throws IOException {
        long size = Math.min(sourceSize - position, SIZE);
        buffer.clear();
        buffer.limit((int) size);
        start = position;
        work += size;
        source.position(position);
        while (buffer.hasRemaining()) {
            if (source.read(buffer) <= 0) {
                throw new EOFException("The source became shorter while it was read");
            }
        }
    }

    byte read() {
        return buffer.get();
    }

    int readInt() {
        return buffer.getInt();
    }

    /** Reads an unsigned number of 3 bytes. */
    int readInt24() {
        return buffer.getShort() & 0xFFFF | (buffer.get() & 0xFF) << 16;
    }

    /** Returns where the zeros start that go on to the end of the source, or its end if there are none. */
    long findZeroTail() throws IOException {
        long end = sourceSize;
        while (end > 0) {
            long from = Math.max(end - SIZE, 0);
            int size = (int) (end - from);
            moveTo(from, size);
            while (size > 0 && buffer.get(size - 1) == 0) {
                size--;
            }
            if (size > 0) {
                return from + size;
            }
            end = from;
        }
        return 0;
    }
}
