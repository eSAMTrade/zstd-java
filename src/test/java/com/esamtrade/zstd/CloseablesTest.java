package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloseablesTest {

    private final List<String> closed = new ArrayList<>();

    private Closeable closeable(String name, IOException failure) {
        return () -> {
            closed.add(name);
            if (failure != null) {
                throw failure;
            }
        };
    }

    @Test
    void bothAreClosedInOrder() throws IOException {
        Closeables.closeBoth(closeable("first", null), closeable("second", null));

        assertEquals(Arrays.asList("first", "second"), closed);
    }

    @Test
    void theSecondIsClosedAlsoIfTheFirstFails() {
        IOException failure = new IOException("first");

        IOException e = assertThrows(IOException.class, () -> Closeables.closeBoth(closeable("first", failure), closeable("second", null)));

        assertSame(failure, e);
        assertEquals(Arrays.asList("first", "second"), closed);
    }

    @Test
    void theFailureOfTheSecondIsThrown() {
        IOException failure = new IOException("second");

        IOException e = assertThrows(IOException.class, () -> Closeables.closeBoth(closeable("first", null), closeable("second", failure)));

        assertSame(failure, e);
    }

    @Test
    void theFailureOfTheSecondIsSuppressedByThatOfTheFirst() {
        IOException first = new IOException("first");
        IOException second = new IOException("second");

        IOException e = assertThrows(IOException.class, () -> Closeables.closeBoth(closeable("first", first), closeable("second", second)));

        assertSame(first, e);
        assertArrayEquals(new Throwable[] {second}, e.getSuppressed());
    }
}
