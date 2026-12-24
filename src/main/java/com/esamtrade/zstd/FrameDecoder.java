package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;

/** Decompresses single frames of a source, in steps, and tells how far it got. An error in the data is a state, not an exception. */
final class FrameDecoder {

    static final int BUFFER_SIZE = 128 * 1024;
    private static final int DESCRIPTOR_OFFSET = FrameScanner.MAGIC_SIZE;
    /** So far before the frame, a block header that replaces another one is in none of its bytes. */
    private static final int NO_HEADER_OFFSET = -FrameScanner.BLOCK_HEADER_SIZE;

    private final @NotNull SeekableByteChannel source;
    private final @NotNull ZstdDecompressCtx ctx;
    private final @NotNull ByteBuffer in = ByteBuffer.allocateDirect(BUFFER_SIZE);
    private final @NotNull ByteBuffer data = ByteBuffer.allocateDirect(BUFFER_SIZE);
    /** How much of the source is read at most, from the start of the frame. */
    private long maxSize;
    private long loadedSize;
    private long replacedHeaderOffset;
    private int replacingHeader;
    private boolean hasChecksum;
    private boolean complete;
    private long compressedSize;
    private long dataSize;
    private boolean hasMoreData; // maybe, because the data buffer was full
    private @Nullable ZstdException error;

    FrameDecoder(@NotNull SeekableByteChannel source, @NotNull ZstdDecompressCtx ctx) {
        this.source = source;
        this.ctx = ctx;
    }

    /** Goes to the frame at that position. Reads at most that much of the source. */
    void start(long position, long size) throws IOException {
        startWithBlockHeader(position, size, NO_HEADER_OFFSET, 0);
    }

    /** Goes to the frame at that position, and decompresses it as if it had that size, and that header for the block whose header is at that offset. */
    void startWithBlockHeader(long position, long size, long headerOffset, int header) throws IOException {
        ctx.reset();
        source.position(position);
        in.limit(0);
        maxSize = size;
        loadedSize = 0;
        replacedHeaderOffset = headerOffset;
        replacingHeader = header;
        hasChecksum = false;
        complete = false;
        compressedSize = 0;
        dataSize = 0;
        hasMoreData = false;
        error = null;
    }

    /**
     * Decompresses the next part of the frame. Returns false if there is none: at the end of the frame or of the source, or because of an error, after which it must be started
     * again.
     */
    boolean decodeNext(long maxInputSize) throws IOException {
        if (complete || !hasMoreData && !in.hasRemaining() && !fillInput()) {
            return false;
        }
        int from = in.position();
        int end = in.limit();
        in.limit((int) Math.min(end, from + maxInputSize));
        data.clear();
        try {
            complete = ctx.decompressDirectByteBufferStream(data, in);
        } catch (ZstdException e) {
            error = e;
            return false;
        }
        compressedSize += in.position() - from;
        in.limit(end);
        hasMoreData = !data.hasRemaining();
        data.flip();
        dataSize += data.remaining();
        return true;
    }

    /** Decompresses the rest of the frame without giving its data. Returns {@link #isComplete}. */
    boolean decodeToEnd() throws IOException {
        while (decodeNext(BUFFER_SIZE)) {
            // Only whether it gets to the end counts.
        }
        return complete;
    }

    /** Returns false at the end of the source, or of the size that the frame was said to have. */
    private boolean fillInput() throws IOException {
        long left = maxSize - loadedSize;
        in.clear();
        in.limit((int) Math.min(left, BUFFER_SIZE));
        int count = source.read(in);
        in.flip();
        if (count <= 0) {
            return false;
        }
        if (loadedSize <= DESCRIPTOR_OFFSET && DESCRIPTOR_OFFSET < loadedSize + count) {
            hasChecksum = (in.get((int) (DESCRIPTOR_OFFSET - loadedSize)) & FrameScanner.CHECKSUM_FLAG) != 0;
        }
        for (int i = 0; i < FrameScanner.BLOCK_HEADER_SIZE; i++) {
            long index = replacedHeaderOffset + i - loadedSize;
            if (index >= 0 && index < count) {
                in.put((int) index, (byte) (replacingHeader >> 8 * i));
            }
        }
        loadedSize += count;
        return true;
    }

    /** What the last step gave. */
    @NotNull ByteBuffer getData() {
        return data;
    }

    /** Whether the frame was read to its end, where its checksum is verified if it has one. */
    boolean isComplete() {
        return complete;
    }

    boolean hasChecksum() {
        return hasChecksum;
    }

    /** How much of the source was read, also by a step that failed. */
    long getLoadedSize() {
        return loadedSize;
    }

    /** How much of the source was taken in, except by a step that failed. */
    long getCompressedSize() {
        return compressedSize;
    }

    /** The size of the data of all the steps. */
    long getDataSize() {
        return dataSize;
    }

    @Nullable ZstdException getError() {
        return error;
    }
}
