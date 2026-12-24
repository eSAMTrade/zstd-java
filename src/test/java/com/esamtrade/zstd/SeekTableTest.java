package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;

import static com.esamtrade.zstd.SeekableFiles.compress;
import static com.esamtrade.zstd.SeekableFiles.join;
import static com.esamtrade.zstd.SeekableFiles.parse;
import static com.esamtrade.zstd.SeekableFiles.random;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SeekTableTest {

    private static final int FRAME_SIZE = 1000;
    private static final int FOOTER_SIZE = 9;

    private static byte[] seekable(boolean checksum) throws IOException {
        return compress(random(3 * FRAME_SIZE, 1), FRAME_SIZE, 3, FRAME_SIZE, 0, checksum);
    }

    private static Optional<SeekTable> find(byte[] source) throws IOException {
        SourceWindow window = new SourceWindow(new MemorySource(source), source.length);
        return SeekTable.find(window, source.length);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void itTellsWhereTheFramesStart(boolean checksum) throws IOException {
        byte[] file = seekable(checksum);
        int frame = parse(file).get(0).compressed.length;

        SeekTable table = find(file).get();

        assertEquals(frame, table.findFrameAfter(0));
        assertEquals(frame, table.findFrameAfter(frame - 4));
        assertEquals(3 * frame, table.findFrameAfter(2 * frame), "the table itself is after the last one");
        assertEquals(file.length, table.findFrameAfter(3 * frame));
        assertEquals(file.length, table.findFrameAfter(3 * frame + 1));
    }

    @Test
    void theTableOfAFileInsideTheSourceIsNotFound() throws IOException {
        assertFalse(find(join(new byte[] {1}, seekable(true))).isPresent());
        assertFalse(find(join(seekable(true), seekable(true))).isPresent());
    }

    @Test
    void aTableWithAWrongSizeIsNotFound() throws IOException {
        byte[] file = seekable(true);
        int firstEntry = 3 * parse(file).get(0).compressed.length + 8;
        file[firstEntry] ^= 1;

        assertFalse(find(file).isPresent());
    }

    /** Each byte of the header and of the footer that matters. */
    @Test
    void aDamagedTableIsNotFound() throws IOException {
        byte[] file = seekable(true);
        int start = 3 * parse(file).get(0).compressed.length;
        int footer = file.length - FOOTER_SIZE;
        int[][] changes = {{start, 1}, {footer, 1}, {footer + 3, 0x7F}, {footer + 4, 4}, {footer + 4, 0x80}, {file.length - 1, 1}};
        for (int[] change : changes) {
            byte[] damaged = file.clone();
            damaged[change[0]] ^= (byte) change[1];

            assertFalse(find(damaged).isPresent(), Arrays.toString(change));
        }
    }

    @Test
    void aSourceThatIsTooShortHasNone() throws IOException {
        assertFalse(find(new byte[16]).isPresent());
        assertFalse(find(new byte[17]).isPresent());
    }
}
