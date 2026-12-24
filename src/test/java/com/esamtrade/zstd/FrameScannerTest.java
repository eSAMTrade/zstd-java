package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static com.esamtrade.zstd.SeekableFiles.join;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With frames written by hand. Of the content only the size matters.
 */
class FrameScannerTest {

    private static final byte[] MAGIC = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD};
    private static final byte[] STREAM_HEADER = join(MAGIC, new byte[]{4, 0x50});
    private static final byte[] STREAM_HEADER_WITHOUT_CHECKSUM = join(MAGIC, new byte[]{0, 0x50});
    private static final byte[] SKIPPABLE = {0x53, 0x2A, 0x4D, 0x18, 2, 0, 0, 0, 7, 7};
    private static final byte[] SEEK_TABLE = {0x5E, 0x2A, 0x4D, 0x18, 2, 0, 0, 0, 7, 7};

    private static byte[] block(int type, int size, boolean last) {
        int header = (last ? 1 : 0) | type << 1 | size << 3;
        byte[] block = new byte[3 + (type == 1 ? 1 : size)];
        Arrays.fill(block, (byte) 9);
        block[0] = (byte) header;
        block[1] = (byte) (header >> 8);
        block[2] = (byte) (header >> 16);
        return block;
    }

    private static byte[] bytes(byte[]... parts) {
        return Arrays.stream(parts).reduce(new byte[0], SeekableFiles::join);
    }

    private static final byte[] CHECKSUM = {1, 2, 3, 4};
    private static final byte[] FRAME = bytes(STREAM_HEADER, block(0, 20, false), block(1, 5000, false), block(2, 10, true), CHECKSUM);

    private static FrameScanner scanner(byte[]... parts) throws IOException {
        byte[] all = bytes(parts);
        SourceWindow window = new SourceWindow(new MemorySource(all), all.length);
        return new FrameScanner(window, window.findZeroTail());
    }

    @Test
    void theEndOfAFrameIsAfterItsChecksum() throws IOException {
        assertEquals(FRAME.length, scanner(FRAME, FRAME).findFrameEnd(0));
        assertEquals(20, scanner(STREAM_HEADER_WITHOUT_CHECKSUM, block(2, 11, true), FRAME).findFrameEnd(0));
        assertEquals(SKIPPABLE.length, scanner(SKIPPABLE, FRAME).findFrameEnd(0));
    }

    /**
     * Descriptor, then the bytes that the rest of the header has after it.
     */
    @Test
    void theHeaderHasTheSizeThatItsDescriptorSays() throws IOException {
        int[][] headers = {{0x00, 1}, {0x01, 2}, {0x02, 3}, {0x03, 5}, {0x20, 1}, {0x40, 3}, {0x60, 2}, {0x80, 5}, {0xC0, 9}, {0xE3, 12}};
        for (int[] header : headers) {
            byte[] rest = new byte[1 + header[1]];
            Arrays.fill(rest, (byte) 0x55);
            rest[0] = (byte) header[0];

            assertEquals(4 + rest.length + 8, scanner(MAGIC, rest, block(0, 5, true)).findFrameEnd(0), "descriptor " + header[0]);
        }
    }

    @Test
    void aFrameThatIsCutEndsOutside() throws IOException {
        for (int size = 0; size < FRAME.length; size++) {
            assertEquals(FrameScanner.OUTSIDE, scanner(Arrays.copyOf(FRAME, size)).findFrameEnd(0), "cut at " + size);
        }
    }

    @Test
    void whatIsNotValidIsNoFrame() throws IOException {
        assertEquals(FrameScanner.NO_FRAME, scanner(new byte[]{1, 2, 3, 4, 5}).findFrameEnd(0));
        assertEquals(FrameScanner.NO_FRAME, scanner(MAGIC, new byte[]{8, 0x50}, block(0, 5, true)).findFrameEnd(0), "reserved bit");
        assertEquals(FrameScanner.NO_FRAME, scanner(STREAM_HEADER, block(3, 5, true), CHECKSUM).findFrameEnd(0), "reserved type");
        assertEquals(FrameScanner.NO_FRAME, scanner(STREAM_HEADER, block(0, 128 * 1024 + 1, true), CHECKSUM).findFrameEnd(0), "size");
        assertEquals(FrameScanner.NO_FRAME, scanner(Arrays.copyOf(SKIPPABLE, 7)).findFrameEnd(0), "cut skippable header");
        assertEquals(FrameScanner.NO_FRAME, scanner(Arrays.copyOf(SKIPPABLE, 9)).findFrameEnd(0), "cut skippable frame");
    }

    @Test
    void theNextStartOfAFrameIsAtItsMagic() throws IOException {
        FrameScanner scanner = scanner(new byte[]{1, 2, 3}, FRAME, SEEK_TABLE);

        assertEquals(3, scanner.findFrameStart(0));
        assertEquals(3 + FRAME.length, scanner.findFrameStart(4));
        assertEquals(FrameScanner.NO_FRAME, scanner.findFrameStart(4 + FRAME.length));
    }

    @Test
    void aFrameStartsOnlyAtAMagic() throws IOException {
        FrameScanner scanner = scanner(new byte[]{1, 2, 3}, FRAME, SEEK_TABLE);

        assertTrue(scanner.isFrameStart(3));
        assertFalse(scanner.isFrameStart(2));
        assertFalse(scanner.isFrameStart(3 + FRAME.length + 8));
    }

    @Test
    void aSeekTableIsToldByItsMagic() throws IOException {
        FrameScanner scanner = scanner(new byte[]{1, 2, 3}, FRAME, SEEK_TABLE);

        assertTrue(scanner.isSeekTableStart(3 + FRAME.length));
        assertFalse(scanner.isSeekTableStart(3));
        assertFalse(scanner.isSeekTableStart(3 + FRAME.length + 8));
    }

    @Test
    void anEndIsWhereAFrameOrNothingFollows() throws IOException {
        byte[] oneBitWrong = FRAME.clone();
        oneBitWrong[2] ^= 4;
        byte[] twoBitsWrong = oneBitWrong.clone();
        twoBitsWrong[1] ^= 4;
        byte[] before = {1, 2, 3, 4, 5};

        assertTrue(scanner(before, FRAME).isFrameEnd(5));
        assertTrue(scanner(before, SKIPPABLE).isFrameEnd(5));
        assertTrue(scanner(before, oneBitWrong).isFrameEnd(5));
        assertFalse(scanner(before, twoBitsWrong).isFrameEnd(5));
        assertTrue(scanner(before).isFrameEnd(5));
        assertTrue(scanner(before, Arrays.copyOf(MAGIC, 3)).isFrameEnd(5), "a cut magic");
        assertFalse(scanner(before, new byte[]{0x28, 5}).isFrameEnd(5));
        assertTrue(scanner(before, new byte[100]).isFrameEnd(9), "zeros of a checksum");
        assertFalse(scanner(before, new byte[100]).isFrameEnd(10));
    }

    @Test
    void theZerosAtTheEndAreNotData() throws IOException {
        assertEquals(0, scanner(new byte[0]).getDataEnd());
        assertEquals(0, scanner(new byte[20_000]).getDataEnd());
        assertEquals(FRAME.length, scanner(FRAME).getDataEnd());
        assertEquals(FRAME.length, scanner(FRAME, new byte[20_000]).getDataEnd());
    }

    @Test
    void theLastBlockHeadersIncludeTheWrongOne() throws IOException {
        byte[] small = block(0, 1, false);
        byte[] zeros = new byte[300];

        assertEquals(Arrays.asList(6L, 29L, 33L), scanner(FRAME).findLastBlockHeaders(0));
        assertEquals(Arrays.asList(14L, 18L, 22L, 26L), scanner(STREAM_HEADER, small, small, small, small, small, block(3, 1, false)).findLastBlockHeaders(0));
        assertEquals(Arrays.asList(6L, 10L), scanner(STREAM_HEADER, small, zeros, CHECKSUM).findLastBlockHeaders(0).subList(0, 2), "of the zeros only the first");
        assertTrue(scanner(MAGIC, new byte[]{8, 0x50}).findLastBlockHeaders(0).isEmpty());
        assertTrue(scanner(MAGIC).findLastBlockHeaders(0).isEmpty());
    }

    @Test
    void onlyHeadersOfStreamsAreCompared() throws IOException {
        byte[] damaged = FRAME.clone();
        damaged[4] ^= 1;
        byte[] other = FRAME.clone();
        other[5] ^= 3;
        FrameScanner scanner = scanner(FRAME, FRAME, damaged, other);

        assertTrue(scanner.haveSameStreamHeader(0, FRAME.length));
        assertTrue(scanner.haveSameStreamHeader(2 * FRAME.length, 0));
        assertFalse(scanner.haveSameStreamHeader(0, 2 * FRAME.length), "with a dictionary");
        assertFalse(scanner.haveSameStreamHeader(0, 3 * FRAME.length));
        assertFalse(scanner(FRAME, MAGIC).haveSameStreamHeader(0, FRAME.length));
    }

    @Test
    void theTopBitOfTheWindowSizeIsOneBitToo() throws IOException {
        byte[] damaged = FRAME.clone();
        damaged[5] ^= (byte) 0x80;

        assertTrue(scanner(FRAME, damaged).haveSameStreamHeader(0, FRAME.length));
    }

    @Test
    void aLastBlockEndsBeforeTheNextFrame() throws IOException {
        byte[] last = block(0, 20, true);
        int start = last.length + 4;

        assertTrue(scanner(last, CHECKSUM, FRAME).isPrecededByLastBlock(start, start));
        assertFalse(scanner(last, CHECKSUM, FRAME).isPrecededByLastBlock(start, 0), "it is not before the limit");
        assertFalse(scanner(block(0, 20, false), CHECKSUM, FRAME).isPrecededByLastBlock(start, start), "not the last");
        assertFalse(scanner(block(3, 20, true), CHECKSUM, FRAME).isPrecededByLastBlock(start, start), "not a block");
        assertFalse(scanner(last, FRAME).isPrecededByLastBlock(last.length, last.length), "without the checksum");
        byte[] withoutChecksum = bytes(STREAM_HEADER_WITHOUT_CHECKSUM, last);
        assertTrue(scanner(last, withoutChecksum).isPrecededByLastBlock(last.length, last.length));
        assertFalse(scanner(last, CHECKSUM, withoutChecksum).isPrecededByLastBlock(start, start));
        assertTrue(scanner(last, SEEK_TABLE).isPrecededByLastBlock(last.length, last.length));
        assertTrue(scanner(last, CHECKSUM, SEEK_TABLE).isPrecededByLastBlock(start, start));
        assertFalse(scanner(last, CHECKSUM, MAGIC).isPrecededByLastBlock(start, start), "the header of the frame is cut, so it has no checksum");
        assertFalse(scanner(new byte[]{8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8}).isPrecededByLastBlock(12, 12), "up to the end of the source");
    }

}
