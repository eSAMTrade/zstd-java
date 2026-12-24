package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChecksTest {

    @Test
    void whatWasNotCreatedIsRefused() {
        assertThrows(IllegalStateException.class, () -> Checks.requireCreated(0, "malloc"));
    }

    @Test
    void whatWasCreatedIsReturned() {
        assertEquals(42L, Checks.requireCreated(42L, "malloc"));
    }

    /** A setting or a size in an array or a buffer has 31 bits; an error has more, also a size_t of 32 bits. */
    @Test
    void whatDoesNotFitIn31BitsIsAnError() {
        assertFalse(Checks.isError(0));
        assertFalse(Checks.isError(Integer.MAX_VALUE));
        assertTrue(Checks.isError(Integer.MAX_VALUE + 1L));
        assertTrue(Checks.isError(0xFFFFFFFFL));
        assertTrue(Checks.isError(-1));
    }

    @ParameterizedTest
    @CsvSource({"0, 10, 10", "10, 0, 10", "3, 7, 10"})
    void aRangeInsideTheLengthIsAccepted(int offset, int size, int length) {
        assertDoesNotThrow(() -> Checks.requireRange(offset, size, length));
    }

    /** The last one overflows if the offset and the size are added. */
    @ParameterizedTest
    @CsvSource({"-1, 1, 10", "0, -1, 10", "11, 0, 10", "3, 8, 10", "1, 2147483647, 10"})
    void aRangeOutsideOfTheLengthIsRefused(int offset, int size, int length) {
        assertThrows(IndexOutOfBoundsException.class, () -> Checks.requireRange(offset, size, length));
    }
}
