package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With three frames of one block each, of data that does not compress. What is found in unusual sources is tested with SeekableRepair. */
class NextFrameFinderTest {

    private static final int FRAME_SIZE = 1000;

    private final ZstdDecompressCtx ctx = new ZstdDecompressCtx();
    private final byte[] file;
    private final int second;

    NextFrameFinderTest() throws IOException {
        file = compress(random(3 * FRAME_SIZE, 1), FRAME_SIZE, 3, FRAME_SIZE, 0, true);
        second = parse(file).get(0).compressed.length;
    }

    @AfterEach
    void closeContext() {
        ctx.close();
    }

    private long findAfterFirst(byte[] source) throws IOException {
        return createFinder(source).findNextFrame(0, 0);
    }

    private NextFrameFinder createFinder(byte[] source) throws IOException {
        MemorySource channel = new MemorySource(source);
        SourceWindow window = new SourceWindow(channel, source.length);
        FrameScanner scanner = new FrameScanner(window, window.findZeroTail());
        return new NextFrameFinder(window, scanner, new FrameDecoder(channel, ctx));
    }

    @Test
    void goodHeadersLeadToTheNextFrame() throws IOException {
        file[20] ^= 1;

        assertEquals(second, findAfterFirst(file));
    }

    @Test
    void theNextFrameIsSearchedForIfABlockHeaderIsDamaged() throws IOException {
        Arrays.fill(file, 6, 9, (byte) 0xFF);

        assertEquals(second, findAfterFirst(file));
    }

    /** Scenario: the size of the second frame leads out of the source, and the data of the first ends like the header of an empty block. Expected: the next frame is found. */
    @Test
    void theChecksumProvesTheEndAlsoAfterDataThatEndsLikeABlockHeader() throws IOException {
        byte[] data = random(3 * FRAME_SIZE, 1);
        System.arraycopy(new byte[] {1, 0, 0}, 0, data, FRAME_SIZE - 3, 3);
        byte[] source = compress(data, FRAME_SIZE, 3, FRAME_SIZE, 0, true);
        source[second + 8] = 1; // a block of 9192 bytes

        assertEquals(2L * second, createFinder(Arrays.copyOf(source, 3 * second)).findProvenNextFrame(1, second));
    }

    @Test
    void thereIsNoneAfterAFrameInWhichTheSourceEnds() throws IOException {
        assertEquals(FrameScanner.NO_FRAME, findAfterFirst(Arrays.copyOf(file, second - 10)));
    }
}
