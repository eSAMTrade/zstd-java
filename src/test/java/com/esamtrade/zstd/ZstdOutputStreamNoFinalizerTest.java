package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static com.esamtrade.zstd.SeekableFiles.random;
import static com.esamtrade.zstd.SeekableFiles.readAll;
import static com.esamtrade.zstd.SettingsFixtures.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdOutputStreamNoFinalizerTest {

    @Test
    void theParentCanStayOpen() throws IOException {
        boolean[] closed = new boolean[1];
        ByteArrayOutputStream bytes = new ByteArrayOutputStream() {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(bytes);
        out.closeWithoutClosingParentStream();
        out.close();
        assertFalse(closed[0]);
        assertEquals(0, readAll(new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))).length);
    }

    /** Scenario: the parent closes the stream when it gets data, at a write, a flush, or the end of a frame. Expected: it stops there. */
    @ParameterizedTest
    @ValueSource(strings = {"write", "flush", "flush with frames", "close"})
    void aParentCanCloseTheStream(String when) throws IOException {
        ZstdOutputStreamNoFinalizer[] zstd = new ZstdOutputStreamNoFinalizer[1];
        int[] writes = new int[1];
        BufferPool small = new BufferPool() { // so that there is always more to write
            @Override
            public ByteBuffer get(int capacity) {
                return ByteBuffer.allocate(1000);
            }

            @Override
            public void release(ByteBuffer buffer) {
            }
        };
        zstd[0] = new ZstdOutputStreamNoFinalizer(new OutputStream() {
            @Override
            public void write(int b) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void write(byte[] b, int offset, int length) throws IOException {
                if (writes[0]++ == 0) {
                    zstd[0].closeWithoutClosingParentStream();
                }
            }
        }, ZstdCompressOptions.builder().build(), when.endsWith("frames"), small);
        if (when.equals("write")) {
            zstd[0].write(random(1_000_000, 1));
        } else {
            zstd[0].write(random(100_000, 1));
            if (when.equals("close")) {
                zstd[0].close();
            } else {
                zstd[0].flush();
            }
        }
        assertThrows(IOException.class, () -> zstd[0].write(1));
        zstd[0].close();
    }

    /** The native code looked for its fields in the class of the object, so a subclass with a field of the same name got the numbers instead. */
    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try (OutputStream out = new ZstdOutputStreamNoFinalizer(bytes) {
            long srcPos;
            long dstPos;
        }) {
            out.write(SHORT_JSON);
        }

        assertArrayEquals(SHORT_JSON, Zstd.decompress(bytes.toByteArray(), 5000));
    }

    @Test
    void closingAgainWithoutTheParentStreamDoesNothing() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(bytes);
        out.closeWithoutClosingParentStream();
        int size = bytes.size();
        out.closeWithoutClosingParentStream();
        assertEquals(size, bytes.size());
    }
}
