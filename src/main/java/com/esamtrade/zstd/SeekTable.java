package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.Optional;

/** The seek table at the end of a source, which tells where each frame of it starts. */
final class SeekTable {

    static final int MAGIC = 0x184D2A5E;
    private static final int FOOTER_MAGIC = 0x8F92EAB1;
    /** Magic and size, as for every skippable frame. */
    private static final int HEADER_SIZE = 8;
    /** The number of frames, a descriptor and a magic. */
    private static final int FOOTER_SIZE = 9;
    private static final int CHECKSUM_FLAG = 1 << 7;
    private static final int RESERVED_FLAGS = 0x7C;
    /** The compressed size of a frame, and the size of its data. */
    private static final int ENTRY_SIZE = 8;

    private final @NotNull SourceWindow window;
    private final int entrySize;
    private final long start;
    private long nextEntry;
    /** The start of the frame of the next entry. */
    private long frameStart;

    private SeekTable(@NotNull SourceWindow window, int entrySize, long start) {
        this.window = window;
        this.entrySize = entrySize;
        this.start = start;
        nextEntry = start + HEADER_SIZE;
    }

    /**
     * Reads the seek table that ends there. The data of a frame can also end with a file that has one, so only that counts in which the compressed sizes of the frames add up to
     * its own position, counted from the start of the source.
     */
    static @NotNull Optional<SeekTable> find(@NotNull SourceWindow window, long end) throws IOException {
        if (end < HEADER_SIZE + FOOTER_SIZE) {
            return Optional.empty();
        }
        window.moveTo(end - FOOTER_SIZE, FOOTER_SIZE);
        long count = window.readInt() & 0xFFFFFFFFL;
        int descriptor = window.read();
        if (window.readInt() != FOOTER_MAGIC || (descriptor & RESERVED_FLAGS) != 0) {
            return Optional.empty();
        }
        int entrySize = (descriptor & CHECKSUM_FLAG) == 0 ? ENTRY_SIZE : ENTRY_SIZE + FrameScanner.CHECKSUM_SIZE;
        long start = end - FOOTER_SIZE - count * entrySize - HEADER_SIZE;
        SeekTable table = new SeekTable(window, entrySize, start);
        return start >= 0 && table.addsUp(count) ? Optional.of(table) : Optional.empty();
    }

    private boolean addsUp(long count) throws IOException {
        window.moveTo(start, HEADER_SIZE);
        if (window.readInt() != MAGIC) {
            return false;
        }
        long position = 0;
        for (long i = 0; i < count; i++) {
            position += readCompressedSize(nextEntry + i * entrySize);
        }
        return position == start;
    }

    private long readCompressedSize(long entry) throws IOException {
        window.moveTo(entry, ENTRY_SIZE);
        return window.readInt() & 0xFFFFFFFFL;
    }

    /**
     * Returns where the first frame after that position starts, or the table after the last one. The table itself goes on to the end of the source, also if its header is damaged.
     * The positions given must not become smaller.
     */
    long findFrameAfter(long position) throws IOException {
        if (position >= start) {
            return window.getSourceSize();
        }
        while (frameStart <= position) {
            frameStart += readCompressedSize(nextEntry);
            nextEntry += entrySize;
        }
        return frameStart;
    }
}
