package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.io.Closeable;
import java.io.IOException;

final class Closeables {

    private Closeables() {
    }

    /** Closes both, in this order, also if the first one fails. If both fail, the exception of the second is suppressed by that of the first. */
    static void closeBoth(@NotNull Closeable first, @NotNull Closeable second) throws IOException {
        try {
            first.close();
        } catch (Throwable e) {
            closeAfter(e, second);
            throw e;
        }
        second.close();
    }

    private static void closeAfter(@NotNull Throwable failure, @NotNull Closeable second) {
        try {
            second.close();
        } catch (Throwable e) {
            failure.addSuppressed(e);
        }
    }
}
