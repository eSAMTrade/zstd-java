package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Finds frames in a source, and where they end, by their headers and those of their blocks, without decompressing. The format is that of RFC 8878. */
final class FrameScanner {

    static final int MAX_BLOCK_SIZE = 128 * 1024;
    static final int MAGIC_SIZE = 4;
    static final int CHECKSUM_SIZE = 4;
    /** Of the descriptor, which is the byte after the magic. */
    static final int CHECKSUM_FLAG = 1 << 2;
    static final int BLOCK_HEADER_SIZE = 3;
    /** Instead of the position of a frame, or of its end, if there is none. */
    static final long NO_FRAME = -1;
    /** Instead of the end of a frame, if the source ends before it. */
    static final long OUTSIDE = Long.MAX_VALUE;

    private static final int MAGIC = 0xFD2FB528;
    /** The first of 16. */
    private static final int SKIPPABLE_MAGIC = 0x184D2A50;
    private static final int SKIPPABLE_MAGIC_MASK = 0xFFFFFFF0;
    /** Magic and size. */
    private static final int SKIPPABLE_HEADER_SIZE = 8;
    /** Descriptor and size of the window: all that the header of a frame of unknown size has after the magic, without a dictionary. */
    private static final int STREAM_HEADER_SIZE = 2;
    private static final int SINGLE_SEGMENT_FLAG = 1 << 5;
    private static final int RESERVED_FLAG = 1 << 3;
    /** A dictionary, a single segment, or the size of the data. */
    private static final int NO_STREAM_FLAGS = 0xE3;
    private static final int LAST_BLOCK_FLAG = 1;
    /** One byte, which the block repeats. */
    private static final int REPEATED_BLOCK = 1;
    private static final int RESERVED_BLOCK = 3;

    private final @NotNull SourceWindow window;
    private final long dataEnd;

    /** @param dataEnd what {@link SourceWindow#findZeroTail} gave */
    FrameScanner(@NotNull SourceWindow window, long dataEnd) {
        this.window = window;
        this.dataEnd = dataEnd;
    }

    long getSourceSize() {
        return window.getSourceSize();
    }

    /** After a power loss, a file can have zeros at its end in place of data that did not get to the disk. This is where they start. */
    long getDataEnd() {
        return dataEnd;
    }

    boolean isFrameStart(long position) throws IOException {
        if (!window.moveTo(position, MAGIC_SIZE)) {
            return false;
        }
        int magic = window.readInt();
        return isMagic(magic);
    }

    private static boolean isMagic(int magic) {
        return magic == MAGIC || isSkippableMagic(magic);
    }

    private static boolean isSkippableMagic(int magic) {
        return (magic & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC;
    }

    boolean isSeekTableStart(long position) throws IOException {
        return window.moveTo(position, MAGIC_SIZE) && window.readInt() == SeekTable.MAGIC;
    }

    /** Whether the position can be right as the end of a frame: another one starts there, perhaps with one wrong bit in its magic, or no data follows. */
    boolean isFrameEnd(long position) throws IOException {
        if (position >= dataEnd) {
            return position <= dataEnd + CHECKSUM_SIZE; // more zeros than that are not a part of the frame
        }
        if (!window.moveTo(position, MAGIC_SIZE)) {
            return isCutMagic(position);
        }
        int magic = window.readInt();
        return isSkippableMagic(magic) || Integer.bitCount(magic ^ MAGIC) <= 1;
    }

    /** Whether the few bytes from there to the end of the source are the start of the magic of a frame. */
    private boolean isCutMagic(long position) throws IOException {
        int size = (int) (getSourceSize() - position);
        window.moveTo(position, size);
        for (int i = 0; i < size; i++) {
            if (window.read() != (byte) (MAGIC >> 8 * i)) {
                return false;
            }
        }
        return true;
    }

    /** Returns the first position from there on where a frame can start, or {@link #NO_FRAME}. */
    long findFrameStart(long from) throws IOException {
        long position = from;
        while (window.moveTo(position, MAGIC_SIZE)) {
            int magic = window.readInt();
            if (isMagic(magic)) {
                return position;
            }
            position++;
        }
        return NO_FRAME;
    }

    /** Returns the end of the frame that starts there. It is {@link #NO_FRAME} also if one of the blocks is not valid. */
    long findFrameEnd(long start) throws IOException {
        if (!window.moveTo(start, MAGIC_SIZE)) {
            return OUTSIDE;
        }
        int magic = window.readInt();
        if (isSkippableMagic(magic)) {
            return findSkippableFrameEnd(start);
        }
        return magic == MAGIC ? findDataFrameEnd(start) : NO_FRAME;
    }

    /** Only one that ends inside the source: too many other bytes look like the start of one that does not. */
    private long findSkippableFrameEnd(long start) throws IOException {
        if (!window.moveTo(start + MAGIC_SIZE, MAGIC_SIZE)) {
            return NO_FRAME;
        }
        long size = window.readInt() & 0xFFFFFFFFL;
        long end = start + SKIPPABLE_HEADER_SIZE + size;
        return end <= getSourceSize() ? end : NO_FRAME;
    }

    /** Does the same as {@link #findFrameEnd} for a frame that is not skippable, without a look at its magic. */
    long findDataFrameEnd(long start) throws IOException {
        long firstBlock = findFirstBlock(start);
        if (firstBlock < 0) {
            return NO_FRAME;
        }
        LastBlockHeaders headers = new LastBlockHeaders(); // not used here
        long blocksEnd = findBlocksEnd(firstBlock, headers);
        if (blocksEnd == NO_FRAME || blocksEnd == OUTSIDE) {
            return blocksEnd;
        }
        long end = hasChecksum(start) ? blocksEnd + CHECKSUM_SIZE : blocksEnd;
        return end <= getSourceSize() ? end : OUTSIDE;
    }

    boolean hasChecksum(long start) throws IOException {
        return window.moveTo(start + MAGIC_SIZE, 1) && (window.read() & CHECKSUM_FLAG) != 0;
    }

    /** Whether two frames have the same header, apart from one bit, and it is that of a stream, without the size of the data. This is so if one stream wrote both. */
    boolean haveSameStreamHeader(long start, long otherStart) throws IOException {
        int header = readStreamHeader(start);
        int otherHeader = readStreamHeader(otherStart);
        return (otherHeader & NO_STREAM_FLAGS) == 0 && Integer.bitCount(header ^ otherHeader) <= 1;
    }

    private int readStreamHeader(long start) throws IOException {
        return window.moveTo(start + MAGIC_SIZE, STREAM_HEADER_SIZE) ? window.read() & 0xFF | (window.read() & 0xFF) << 8 : -1;
    }

    /** Returns where the first block header is, which can be after the end of the source, or {@link #NO_FRAME}. */
    private long findFirstBlock(long start) throws IOException {
        long position = start + MAGIC_SIZE;
        if (!window.moveTo(position, 1)) {
            return position;
        }
        int descriptor = window.read();
        return (descriptor & RESERVED_FLAG) == 0 ? position + getHeaderSize(descriptor) : NO_FRAME;
    }

    /** Size of a frame header without the magic: the descriptor, the size of the window, the ID of the dictionary and the size of the data. */
    private static int getHeaderSize(int descriptor) {
        boolean isSingleSegment = (descriptor & SINGLE_SEGMENT_FLAG) != 0;
        int dictIdSize = (1 << (descriptor & 3)) >> 1;
        int dataSizeCode = descriptor >> 6 & 3;
        int dataSizeSize = dataSizeCode == 0 ? 0 : 1 << dataSizeCode;
        // The size of the window has one byte. Without it the size of the data always has at least one.
        return 1 + dictIdSize + (isSingleSegment ? Math.max(dataSizeSize, 1) : 1 + dataSizeSize);
    }

    /** Goes from one block header to the next until after the last block. Adds the position of each to the headers, also of the one that is not valid. */
    private long findBlocksEnd(long firstBlock, @NotNull LastBlockHeaders headers) throws IOException {
        long position = firstBlock;
        boolean isLast = false;
        while (!isLast) {
            if (!window.moveTo(position, BLOCK_HEADER_SIZE)) {
                return OUTSIDE;
            }
            headers.add(position);
            int header = window.readInt24();
            if (!isBlockHeader(header)) {
                return NO_FRAME;
            }
            isLast = (header & LAST_BLOCK_FLAG) != 0;
            position += BLOCK_HEADER_SIZE + getContentSize(header);
        }
        return position;
    }

    private static boolean isBlockHeader(int header) {
        return (header >> 1 & 3) != RESERVED_BLOCK && header >> 3 <= MAX_BLOCK_SIZE;
    }

    static boolean isLastBlockHeader(int header) {
        return isBlockHeader(header) && (header & LAST_BLOCK_FLAG) != 0;
    }

    private static int getContentSize(int header) {
        return (header >> 1 & 3) == REPEATED_BLOCK ? 1 : header >> 3;
    }

    /** Returns the header of the last block of a frame, which has its data as it is, or compressed. */
    static int createLastBlockHeader(int size, boolean compressed) {
        return LAST_BLOCK_FLAG | (compressed ? 2 << 1 : 0) | size << 3;
    }

    /**
     * Returns the last positions at which {@link #findDataFrameEnd} looks for a block header. If it does not find the end, one of these headers is damaged: from a wrong position
     * it does not get far, because one of 20 values is a valid header.
     */
    @NotNull List<Long> findLastBlockHeaders(long start) throws IOException {
        long firstBlock = findFirstBlock(start);
        LastBlockHeaders headers = new LastBlockHeaders();
        if (firstBlock >= 0) {
            findBlocksEnd(firstBlock, headers);
        }
        return new ArrayList<>(headers.positions);
    }

    /**
     * Whether the last block of another frame, whose header is before the limit, can end where a frame starts: some bytes there are the header of a block of that size. By chance
     * this is so for one of 60 positions.
     */
    boolean isPrecededByLastBlock(long start, long headerLimit) throws IOException {
        boolean isData = window.moveTo(start, MAGIC_SIZE) && window.readInt() == MAGIC;
        boolean hasChecksum = isData && hasChecksum(start); // then those before it have one too
        boolean canHaveChecksum = hasChecksum || !isData;
        long position = Math.max(start - CHECKSUM_SIZE - BLOCK_HEADER_SIZE - MAX_BLOCK_SIZE, 0);
        while (position < headerLimit && window.moveTo(position, BLOCK_HEADER_SIZE)) {
            int header = window.readInt24();
            long checksumSize = start - position - BLOCK_HEADER_SIZE - getContentSize(header);
            boolean isPossibleSize = checksumSize == CHECKSUM_SIZE && canHaveChecksum || checksumSize == 0 && !hasChecksum;
            if (isPossibleSize && isLastBlockHeader(header)) {
                return true;
            }
            position++;
        }
        return false;
    }

    private static final class LastBlockHeaders {
        private static final int MAX_COUNT = 4;

        private final @NotNull Deque<Long> positions = new ArrayDeque<>();
        private long previous = NO_FRAME;

        void add(long position) {
            // Zeros in place of data look like many empty blocks. Only the first of them counts.
            if (position != previous + BLOCK_HEADER_SIZE) {
                positions.addLast(position);
            }
            if (positions.size() > MAX_COUNT) {
                positions.removeFirst();
            }
            previous = position;
        }
    }
}
