package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/**
 * What the native functions for streams return, packed into an unsigned long. Bit 63 is set if zstd has nothing left to write or, in decompression, if it is at the end of a frame.
 * Bits 32 to 62 are how many bytes it produced. Bit 31 is set if there was an error, and then bits 0 to 30 are its code. Without an error these are how many bytes it consumed.
 */
final class StreamResult {

    private StreamResult() {
    }

    static boolean isError(long result) {
        return (result & 0x80000000L) != 0;
    }

    static boolean isComplete(long result) {
        return result < 0;
    }

    static int getProduced(long result) {
        return (int) (result >>> 32) & 0x7FFFFFFF;
    }

    static int getConsumed(long result) {
        return (int) result;
    }

    /** The error in the form in which the other functions of zstd return one, its negative code, or 0 if there is none. */
    static long getError(long result) {
        return isError(result) ? -(result & 0x7FFFFFFF) : 0;
    }

    /** Returns the result, unless it is an error. For the streams. */
    static long check(long result) throws ZstdIOException {
        ZstdIOException.check(getError(result));
        return result;
    }

    /** Returns the result, unless it is an error. For the contexts. */
    static long checkForContext(long result) {
        ZstdException.check(getError(result));
        return result;
    }

    /** Moves the positions of the buffers past what was produced and consumed. The result must not be an error. */
    static void movePositions(long result, @NotNull ByteBuffer dst, @NotNull ByteBuffer src) {
        int srcPosition = src.position() + getConsumed(result);
        src.position(srcPosition);
        int dstPosition = dst.position() + getProduced(result);
        dst.position(dstPosition);
    }
}
