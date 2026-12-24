package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.ArrayList;
import java.util.List;

/** One run of {@link ZstdSeekableOutputStream#repair}. */
final class SeekableRepair {

    private final @NotNull SeekableByteChannel source;
    private final @NotNull ZstdSeekableOutputStream destination;
    private final @NotNull ZstdRepairMode mode;
    private final @NotNull FrameDecoder decoder;
    /** Null until a frame cannot be read to its end: most sources have at most one. */
    private @Nullable FrameScanner scanner;
    private @Nullable NextFrameFinder finder;

    private long position;
    private long previousPosition;
    /** The last three bytes of the data of the good frames until now, in the order of {@link SourceWindow#readInt24}. */
    private int lastData;
    private long recoveredSize;
    private long verifiedSize;
    private final @NotNull List<ZstdRepairResult.DamagedRange> damagedRanges = new ArrayList<>();
    private boolean lastFrameCut;
    private boolean hasFoundFrame;

    SeekableRepair(@NotNull SeekableByteChannel source, @NotNull ZstdSeekableOutputStream destination, @NotNull ZstdDecompressCtx decompressor, @NotNull ZstdRepairMode mode) {
        this.source = source;
        this.destination = destination;
        this.mode = mode;
        decoder = new FrameDecoder(source, decompressor);
    }

    @NotNull ZstdRepairResult run() throws IOException {
        long end = source.size();
        boolean goesOn = true;
        while (goesOn && position < end) {
            measureFrame();
            if (decoder.isComplete()) {
                recoverCompleteFrame();
            } else {
                goesOn = recoverIncompleteFrame(end);
            }
        }
        destination.ensureNotFreed();
        return new ZstdRepairResult(recoveredSize, verifiedSize, damagedRanges, lastFrameCut);
    }

    /** The first pass over a frame. */
    private void measureFrame() throws IOException {
        startFrame();
        destination.resetFrameHash();
        int last = lastData;
        while (decoder.decodeNext(FrameDecoder.BUFFER_SIZE)) {
            ByteBuffer data = decoder.getData();
            last = appendTo(last, data);
            destination.hashFrameData(data);
        }
        if (decoder.isComplete()) {
            lastData = last;
        }
    }

    private void startFrame() throws IOException {
        long limit = finder == null ? Long.MAX_VALUE : finder.findReadLimit(position);
        decoder.start(position, limit - position);
    }

    private static int appendTo(int last, @NotNull ByteBuffer data) {
        int result = last;
        int size = data.limit();
        for (int i = Math.max(size - 3, 0); i < size; i++) {
            result = result >>> 8 | (data.get(i) & 0xFF) << 16;
        }
        return result;
    }

    private void recoverCompleteFrame() throws IOException {
        long compressedSize = decoder.getCompressedSize();
        long dataSize = decoder.getDataSize();
        boolean isVerified = decoder.hasChecksum();
        if (dataSize > ZstdSeekableOutputStream.MAX_FRAME_SIZE) { // of another program: it has to be split
            rewriteFrame(compressedSize);
        } else if (dataSize > 0) { // without data it is the seek table of the source, or an empty frame
            destination.copyFrame(source, position, compressedSize, (int) dataSize);
        }
        recoveredSize += dataSize;
        verifiedSize += isVerified ? dataSize : 0;
        goTo(position + compressedSize);
        hasFoundFrame = true;
    }

    /** Returns whether to go on with what follows it. */
    private boolean recoverIncompleteFrame(long sourceEnd) throws IOException {
        ZstdException error = decoder.getError();
        long readableSize = decoder.getCompressedSize();
        prepareSearch(sourceEnd);
        hasFoundFrame = hasFoundFrame || error == null || scanner.isFrameStart(position);
        if (position >= scanner.getDataEnd()) {
            requireFrame(error);
            return false; // only zeros, which were never a frame
        }
        boolean isCut = error == null || isTornByZeros(readableSize);
        long next = isCut ? finder.findProvenNextFrame(lastData, position) : finder.findNextFrame(previousPosition, position);
        hasFoundFrame = hasFoundFrame || next != FrameScanner.NO_FRAME && scanner.isFrameStart(next);
        if (next == FrameScanner.NO_FRAME) {
            requireFrame(error);
            lastFrameCut = isCut;
        }
        if (lastFrameCut) {
            recoveredSize += rewriteFrame(readableSize);
            return false;
        }
        long end = next == FrameScanner.NO_FRAME ? sourceEnd : next;
        recoverDamagedFrame(end, readableSize);
        return mode != ZstdRepairMode.STOP_AT_DAMAGED;
    }

    private void prepareSearch(long sourceEnd) throws IOException {
        if (scanner == null) {
            SourceWindow window = new SourceWindow(source, sourceEnd);
            long dataEnd = window.findZeroTail();
            scanner = new FrameScanner(window, dataEnd);
            finder = new NextFrameFinder(window, scanner, decoder);
        }
    }

    /** @param error null only if there is a frame */
    private void requireFrame(@Nullable ZstdException error) throws ZstdIOException {
        if (!hasFoundFrame) {
            throw new ZstdIOException("Nothing to recover: ", error);
        }
    }

    /** Whether the frame has no error before the zeros at the end of the source: then it was cut there, and not damaged. */
    private boolean isTornByZeros(long readableSize) throws IOException {
        if (scanner.getDataEnd() == scanner.getSourceSize() || !scanner.isFrameStart(position)) {
            return false;
        }
        startFrame();
        while (decodePrecisely(readableSize)) {
            // Only how far it gets counts.
        }
        return position + decoder.getCompressedSize() >= scanner.getDataEnd();
    }

    private void recoverDamagedFrame(long end, long readableSize) throws IOException {
        destination.ensureNotFreed();
        long dataPosition = destination.position();
        long keptSize = mode == ZstdRepairMode.KEEP_DAMAGED ? rewriteFrame(readableSize) : 0;
        ZstdRepairResult.DamagedRange range = new ZstdRepairResult.DamagedRange(position, end - position, dataPosition, keptSize);
        damagedRanges.add(range);
        recoveredSize += keptSize;
        goTo(end);
    }

    private void goTo(long nextPosition) {
        previousPosition = position;
        position = nextPosition;
    }

    /**
     * Compresses again what can be decompressed of a frame.
     *
     * @param readableSize how much of the frame is known to give no error
     * @return the size of the data
     */
    private long rewriteFrame(long readableSize) throws IOException {
        startFrame();
        destination.resetFrameHash();
        while (decodePrecisely(readableSize)) {
            destination.ensureNotFreed();
            destination.write(decoder.getData());
        }
        destination.ensureNotFreed();
        destination.endFrame();
        return decoder.getDataSize();
    }

    /** After what is known to give no error, takes in single bytes, because zstd does not tell what it decompressed in a call that fails. */
    private boolean decodePrecisely(long readableSize) throws IOException {
        long left = readableSize - decoder.getCompressedSize();
        return decoder.decodeNext(Math.max(left, 1));
    }
}
