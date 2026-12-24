package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Finds the frame after one that cannot be decompressed to its end.
 * <p>
 * If the source has its seek table, that tells where it starts. If not, the headers of the damaged frame lead there if they are good. Otherwise this searches for the start of a
 * frame. Data that does not compress is in the source as it is, in blocks of up to {@link FrameScanner#MAX_BLOCK_SIZE}, and can itself have whole frames. So a frame that is found
 * counts only if there is a reason why it cannot be a part of that data.
 */
final class NextFrameFinder {

    /**
     * How much all the searches in a source can read, and how much they can decompress: a multiple of the size of the source, and at least something for small ones. Frames of 100
     * bytes with thousands of damaged places take up to 190 times the size.
     */
    private static final int MAX_PASSES = 256;
    private static final int MIN_MAX_WORK = 4 * 1024 * 1024;

    private final @NotNull SourceWindow window;
    private final @NotNull FrameScanner scanner;
    private final @NotNull FrameDecoder decoder;
    private final @Nullable SeekTable table;
    private final long maxWork;
    private long decodedSize;
    /** Up to this position the headers of every frame lead to the next one. */
    private long trustedEnd;
    /** The same for a chain that can be short: a damaged header can lead from one of its frames to a later one, over others that are good. */
    private long foundEnd;

    NextFrameFinder(@NotNull SourceWindow window, @NotNull FrameScanner scanner, @NotNull FrameDecoder decoder) throws IOException {
        this.window = window;
        this.scanner = scanner;
        this.decoder = decoder;
        long dataEnd = scanner.getDataEnd();
        table = SeekTable.find(window, dataEnd).orElse(null);
        maxWork = MAX_PASSES * window.getSourceSize() + MIN_MAX_WORK;
    }

    /** Returns up to where the frame at that position can be read: to its end if that is known from the seek table. The positions must be given in their order. */
    long findReadLimit(long position) throws IOException {
        return table == null ? window.getSourceSize() : table.findFrameAfter(position);
    }

    /**
     * For a frame with an error. The frames of a source must be given in their order. Uses the decoder too.
     *
     * @param previous the frame before the damaged one, or the damaged one if it is the first
     * @return where the frame at that position ends, or {@link FrameScanner#NO_FRAME} if that was not found, also because the searches in this source did too much
     */
    long findNextFrame(long previous, long damaged) throws IOException {
        if (table != null) {
            return table.findFrameAfter(damaged);
        }
        long end = scanner.findDataFrameEnd(damaged);
        if (end != FrameScanner.NO_FRAME && end != FrameScanner.OUTSIDE && isEndByHeaders(damaged, end)) {
            return end;
        }
        List<Long> blockHeaders = scanner.findLastBlockHeaders(damaged);
        long position = findFirstCandidate(damaged, blockHeaders);
        while (position != FrameScanner.NO_FRAME && !isExhausted()) {
            Chain chain = followFrames(position);
            long next = findNextInChain(chain, previous, damaged, blockHeaders);
            if (next != FrameScanner.NO_FRAME) {
                foundEnd = chain.lastStart;
                return next;
            }
            position = scanner.findFrameStart(chain.lastStart + 1);
        }
        return FrameScanner.NO_FRAME;
    }

    /**
     * For a frame without an error in which the source ends, as a crash leaves it. That it is damaged takes a proof: the seek table of the source, or a right checksum if one of
     * its block headers is replaced. Otherwise as {@link #findNextFrame}.
     *
     * @param dataBefore the last three bytes of the data before that frame
     */
    long findProvenNextFrame(int dataBefore, long cut) throws IOException {
        if (table != null) {
            return table.findFrameAfter(cut);
        }
        List<Long> blockHeaders = scanner.findLastBlockHeaders(cut);
        long position = findFirstCandidate(cut, blockHeaders);
        while (position != FrameScanner.NO_FRAME && !isExhausted()) {
            if (isVerifiedEnd(cut, blockHeaders, position) && !isEndOfFileInData(dataBefore, blockHeaders, position)) {
                return position;
            }
            position = scanner.findFrameStart(position + 1);
        }
        return FrameScanner.NO_FRAME;
    }

    /**
     * Whether the right checksum is that of a zstd file in the data, whose last block is the first data of the cut frame. Then the data before that frame ends with the header
     * of that block.
     */
    private static boolean isEndOfFileInData(int dataBefore, @NotNull List<Long> blockHeaders, long end) {
        long blockHeader = end - FrameScanner.CHECKSUM_SIZE - (dataBefore >> 3) - FrameScanner.BLOCK_HEADER_SIZE;
        return FrameScanner.isLastBlockHeader(dataBefore) && blockHeaders.contains(blockHeader);
    }

    private long findFirstCandidate(long damaged, @NotNull List<Long> blockHeaders) throws IOException {
        long searched = blockHeaders.isEmpty() ? damaged : blockHeaders.get(0);
        return scanner.findFrameStart(searched + 1);
    }

    private boolean isExhausted() {
        return window.getWork() > maxWork;
    }

    /**
     * Whether the position to which the headers of the damaged frame lead is its end. If one of them is wrong, they can lead to a frame in the data, but not to a chain that goes
     * on.
     */
    private boolean isEndByHeaders(long damaged, long end) throws IOException {
        if (end <= trustedEnd || end <= foundEnd && scanner.findFrameStart(damaged + 1) == end) {
            return true;
        }
        if (!scanner.isFrameStart(end)) {
            return scanner.isFrameEnd(end);
        }
        Chain chain = followFrames(end);
        if (!isLong(chain) && !isUnbrokenToEnd(chain)) {
            return false;
        }
        trustedEnd = chain.lastStart;
        return true;
    }

    /** Returns the first frame of the chain that is not in the data of the damaged one, or {@link FrameScanner#NO_FRAME}. */
    private long findNextInChain(@NotNull Chain chain, long previous, long damaged, @NotNull List<Long> blockHeaders) throws IOException {
        if (isLong(chain)) {
            return findFirstOutsideOfData(chain, previous, damaged, blockHeaders);
        }
        // A seek table that is not that of the source is in the data, and so are the frames before it.
        boolean canBeOfSource = isUnbrokenToEnd(chain) && !scanner.isSeekTableStart(chain.lastStart);
        long position = chain.start;
        while (position <= chain.lastStart && !isExhausted()) {
            if (canBeOfSource && isOfSameStream(previous, damaged, chain, position) || isVerifiedEnd(damaged, blockHeaders, position)) {
                return position;
            }
            position = position < chain.lastStart ? scanner.findFrameEnd(position) : position + 1;
        }
        return FrameScanner.NO_FRAME;
    }

    /** Goes from frame to frame by their headers, until there is none or the chain is longer than a block. */
    private @NotNull Chain followFrames(long start) throws IOException {
        long lastStart = start;
        long end = scanner.findFrameEnd(start);
        while (lastStart - start <= FrameScanner.MAX_BLOCK_SIZE && end != FrameScanner.NO_FRAME && scanner.isFrameStart(end)) {
            lastStart = end;
            end = scanner.findFrameEnd(end);
        }
        return new Chain(start, lastStart, end);
    }

    /** Whether the frames cannot be in the data of the damaged one: the header of its next block would come between them. */
    private static boolean isLong(@NotNull Chain chain) {
        return chain.lastStart - chain.start > FrameScanner.MAX_BLOCK_SIZE;
    }

    /** Whether the chain leads to the end of the source, or to a frame that has only its magic damaged. */
    private boolean isUnbrokenToEnd(@NotNull Chain chain) throws IOException {
        return chain.end == FrameScanner.OUTSIDE || chain.end != FrameScanner.NO_FRAME && scanner.isFrameEnd(chain.end);
    }

    /**
     * Whether a frame of a chain has the header of the frames before the chain, and comes after the last block of one of these. This is for frames that go on to the end of a
     * source without a seek table, as those in the data of a cut frame can do too. It takes one of 60 of these, if the same kind of stream wrote them, for a frame of the source.
     */
    private boolean isOfSameStream(long previous, long damaged, @NotNull Chain chain, long start) throws IOException {
        return hasHeaderOf(previous, damaged, start) && scanner.isPrecededByLastBlock(start, chain.start);
    }

    /** Whether it has the header of one of the first two frames. The one that is damaged can have lost it. */
    private boolean hasHeaderOf(long previous, long damaged, long start) throws IOException {
        return scanner.haveSameStreamHeader(damaged, start) || scanner.haveSameStreamHeader(previous, start);
    }

    /**
     * By chance, a frame in the data can seem to end where the next frame of the source starts, and so start the chain. But that frame is not whole. And the next one shows itself
     * by a header like that of the frames before, or by a block that ends there and started before the chain.
     */
    private long findFirstOutsideOfData(@NotNull Chain chain, long previous, long damaged, @NotNull List<Long> blockHeaders) throws IOException {
        if (isOfSameStream(previous, damaged, chain, chain.start) || isVerifiedEnd(damaged, blockHeaders, chain.start)) {
            return chain.start;
        }
        boolean isLikeOthers = hasHeaderOf(previous, damaged, chain.start);
        long position = chain.start;
        while (position < chain.lastStart) {
            long next = scanner.findFrameEnd(position);
            if (isLikeOthers ? !isWhole(position, next) && scanner.isPrecededByLastBlock(next, chain.start) : hasHeaderOf(previous, damaged, next)) {
                return next;
            }
            position = next;
        }
        return chain.start;
    }

    private boolean isWhole(long start, long end) throws IOException {
        decoder.start(start, end - start);
        return decodeToEnd();
    }

    /** Whether the damaged frame is whole, with a right checksum, if one of its block headers is replaced by that of a last block which ends at that position. */
    private boolean isVerifiedEnd(long damaged, @NotNull List<Long> blockHeaders, long end) throws IOException {
        if (!scanner.hasChecksum(damaged)) {
            return false;
        }
        for (long header : blockHeaders) {
            long size = end - FrameScanner.CHECKSUM_SIZE - FrameScanner.BLOCK_HEADER_SIZE - header;
            boolean isPossible = size >= 0 && size <= FrameScanner.MAX_BLOCK_SIZE;
            if (isPossible && (isWholeWith(damaged, header, (int) size, false) || isWholeWith(damaged, header, (int) size, true))) {
                return true;
            }
        }
        return false;
    }

    private boolean isWholeWith(long damaged, long blockHeader, int blockSize, boolean compressed) throws IOException {
        if (decodedSize > maxWork) { // the search goes on, as other reasons can be enough
            return false;
        }
        long offset = blockHeader - damaged;
        long size = offset + FrameScanner.BLOCK_HEADER_SIZE + blockSize + FrameScanner.CHECKSUM_SIZE;
        int header = FrameScanner.createLastBlockHeader(blockSize, compressed);
        decoder.startWithBlockHeader(damaged, size, offset, header);
        return decodeToEnd();
    }

    private boolean decodeToEnd() throws IOException {
        boolean isWhole = decoder.decodeToEnd();
        decodedSize += decoder.getLoadedSize() + decoder.getDataSize();
        return isWhole;
    }

    private static final class Chain {
        final long start;
        final long lastStart;
        /** Of the last frame. */
        final long end;

        Chain(long start, long lastStart, long end) {
            this.start = start;
            this.lastStart = lastStart;
            this.end = end;
        }
    }
}
