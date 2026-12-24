package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With results packed as the native functions do. */
class StreamResultTest {

    private static final long COMPLETE = 1L << 63;
    private static final long ERROR = 1L << 31;
    private static final int ERROR_CODE = 20;

    private static long pack(long produced, long consumed) {
        return produced << 32 | consumed;
    }

    @Test
    void theSizesAreReadApartFromTheFlags() {
        long result = COMPLETE | pack(Integer.MAX_VALUE, 7);

        assertTrue(StreamResult.isComplete(result));
        assertFalse(StreamResult.isError(result));
        assertEquals(Integer.MAX_VALUE, StreamResult.getProduced(result));
        assertEquals(7, StreamResult.getConsumed(result));
        assertEquals(0, StreamResult.getError(result));
    }

    @Test
    void aResultWithoutTheTopBitIsNotComplete() {
        assertFalse(StreamResult.isComplete(pack(5, 7)));
    }

    @Test
    void anErrorIsTheNegativeCodeOfZstd() {
        long result = pack(5, ERROR | ERROR_CODE);

        assertTrue(StreamResult.isError(result));
        assertEquals(-ERROR_CODE, StreamResult.getError(result));
    }

    @Test
    void aStreamGetsAnErrorAsAnIOException() {
        ZstdIOException e = assertThrows(ZstdIOException.class, () -> StreamResult.check(ERROR | ERROR_CODE));

        assertEquals(ERROR_CODE, e.getErrorCode());
    }

    @Test
    void aContextGetsAnErrorAsAZstdException() {
        ZstdException e = assertThrows(ZstdException.class, () -> StreamResult.checkForContext(ERROR | ERROR_CODE));

        assertEquals(ERROR_CODE, e.getErrorCode());
    }

    @Test
    void aResultWithoutAnErrorIsReturned() throws ZstdIOException {
        long result = pack(5, 7);

        assertEquals(result, StreamResult.check(result));
        assertEquals(result, StreamResult.checkForContext(result));
    }

    @Test
    void thePositionsMoveByWhatWasProducedAndConsumed() {
        ByteBuffer dst = ByteBuffer.allocate(20);
        ByteBuffer src = ByteBuffer.allocate(20);
        dst.position(1);
        src.position(2);

        StreamResult.movePositions(pack(5, 7), dst, src);

        assertEquals(6, dst.position());
        assertEquals(9, src.position());
    }
}
