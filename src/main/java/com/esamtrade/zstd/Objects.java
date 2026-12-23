package com.esamtrade.zstd;

final class Objects {

    private Objects() {
    }

    /** Returns a pointer that native code created, unless it could not. */
    static long requireCreated(long nativePtr, String function) {
        if (nativePtr == 0) {
            throw new IllegalStateException(function + " failed");
        }
        return nativePtr;
    }

    /**
     * Checks constraints, that the fromIndex, size, length is not negative, and fromIndex + size is not greater than the size. 
     */
    static void checkFromIndexSize(int fromIndex, int size, int length) {
        if ((length | fromIndex | size) < 0 || size > length - fromIndex) {
            throw new IndexOutOfBoundsException(String.format("Range [%s, %<s + %s) out of bounds for length %s", fromIndex, size, length));
        }
    }
}
