package com.esamtrade.zstd;

import com.esamtrade.zstd.SeekableFiles.MemorySource;

import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceWindowTest {

    private static final byte[] BYTES = {1, 2, 3, (byte) 0x84, (byte) 0x85, (byte) 0x86, 7, 8, 9, 10, 11, 12};

    private final MemorySource source = new MemorySource(BYTES);
    private final SourceWindow window = new SourceWindow(source, BYTES.length);

    @Test
    void numbersAreLittleEndianAndThatOf3BytesIsUnsigned() throws IOException {
        window.moveTo(0, 7);

        assertEquals(0x84030201, window.readInt());
        assertEquals(0x078685, window.readInt24());
    }

    @Test
    void aNumberOf3BytesWithItsTopBitSetIsNotNegative() throws IOException {
        window.moveTo(3, 3);

        assertEquals(0x868584, window.readInt24());
    }

    @Test
    void bytesThatAreNotAllInsideTheSourceAreNotMovedTo() throws IOException {
        assertTrue(window.moveTo(BYTES.length - 4, 4));
        assertFalse(window.moveTo(BYTES.length - 3, 4));
    }

    @Test
    void theBytesAroundAreNotReadAgain() throws IOException {
        window.moveTo(0, 4);
        window.moveTo(8, 4);
        window.moveTo(2, 4);

        assertEquals(BYTES.length, source.bytesRead);
    }

    @Test
    void aSourceThatShrinksIsAnError() {
        MemorySource shrinking = new MemorySource(BYTES) {
            @Override
            public int read(ByteBuffer dst) throws IOException {
                return position() > 3 ? -1 : super.read(dst);
            }
        };
        shrinking.maxRead = 4;

        assertThrows(EOFException.class, () -> new SourceWindow(shrinking, BYTES.length).moveTo(0, 4));
    }
}
